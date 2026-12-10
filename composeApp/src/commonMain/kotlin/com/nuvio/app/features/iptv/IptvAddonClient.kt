package com.nuvio.app.features.iptv

import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.ManagedAddon
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One entry of the playlist dialog's add-on picker: a single Live TV channel list, or (with [allLists]) every
 * channel list of [addon] in one playlist. [catalog] is then the add-on's first list.
 */
data class IptvAddonCatalogChoice(
    val addon: ManagedAddon,
    val manifest: AddonManifest,
    val catalog: AddonCatalog,
    val allLists: Boolean = false,
) {
    val listName: String
        get() = if (allLists) addonName else IptvAddonClient.cleanName(catalog.name).ifBlank { catalog.id }
    val addonName: String get() = addon.displayTitle

    /** What the playlist dialog keys its choice on (the same triple an add-on playlist stores). */
    val key: String
        get() = if (allLists) {
            IptvAddonUrls.choiceKey(addon.manifestUrl, IptvAddonUrls.ALL_LISTS, IptvAddonUrls.ALL_LISTS)
        } else {
            IptvAddonUrls.choiceKey(addon.manifestUrl, catalog.type, catalog.id)
        }

    /** The playlist's stored `addonType` and `addonCatalog`. */
    val storedType: String get() = if (allLists) IptvAddonUrls.ALL_LISTS else catalog.type
    val storedCatalog: String get() = if (allLists) IptvAddonUrls.ALL_LISTS else catalog.id
}

/** Pure URL, reference and filtering helpers for add-on channel playlists. */
internal object IptvAddonUrls {
    const val REF_PREFIX = "addon-ref:"
    const val EPG_PREFIX = "addon-epg:"

    /** `addonType` and `addonCatalog` of a playlist that holds every channel list of its add-on. */
    const val ALL_LISTS = "*"

    private val json = Json { ignoreUnknownKeys = true }

    data class Ref(val base: String, val type: String, val id: String)

    /** One catalog the guide is read from; [limit] and [skip]: whether it declares those extras (only declared ones are sent). */
    data class EpgCatalog(val type: String, val id: String, val limit: Boolean = false, val skip: Boolean = false)
    data class EpgSpec(val base: String, val catalogs: List<EpgCatalog>)

    fun isRef(url: String?): Boolean = url?.startsWith(REF_PREFIX) == true
    fun isEpgUrl(url: String?): Boolean = url?.startsWith(EPG_PREFIX) == true
    fun isAllLists(playlist: IptvPlaylist): Boolean = playlist.addonCatalog?.trim() == ALL_LISTS

    fun choiceKey(manifestUrl: String?, type: String?, catalog: String?): String = "${manifestUrl.orEmpty()}|${type.orEmpty()}|${catalog.orEmpty()}"

    fun ref(base: String, type: String, id: String): String {
        val payload = """{"b":${JsonPrimitive(base)},"t":${JsonPrimitive(type)},"i":${JsonPrimitive(id)}}"""
        return REF_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    fun decodeRef(url: String?): Ref? {
        if (!isRef(url)) return null
        return runCatching {
            val raw = Base64.getUrlDecoder().decode(url!!.removePrefix(REF_PREFIX)).toString(Charsets.UTF_8)
            val obj = json.parseToJsonElement(raw).jsonObject
            Ref(
                base = obj["b"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null,
                type = obj["t"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null,
                id = obj["i"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null,
            )
        }.getOrNull()
    }

    fun epgUrl(base: String, catalogs: List<EpgCatalog>): String {
        val list = catalogs.joinToString(",") {
            """{"t":${JsonPrimitive(it.type)},"c":${JsonPrimitive(it.id)},"l":${it.limit},"s":${it.skip}}"""
        }
        val payload = """{"b":${JsonPrimitive(base)},"cs":[$list]}"""
        return EPG_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    fun decodeEpgUrl(url: String?): EpgSpec? {
        if (!isEpgUrl(url)) return null
        return runCatching {
            val raw = Base64.getUrlDecoder().decode(url!!.removePrefix(EPG_PREFIX)).toString(Charsets.UTF_8)
            val obj = json.parseToJsonElement(raw).jsonObject
            val base = obj["b"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            fun catalog(o: JsonObject): EpgCatalog? = EpgCatalog(
                type = o["t"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null,
                id = o["c"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null,
                limit = o["l"]?.jsonPrimitive?.booleanOrNull ?: false,
                skip = o["s"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
            // "cs" lists the catalogs; a single catalog's fields at the top level is the first form these took.
            val catalogs = (obj["cs"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::catalog) }
                ?: listOfNotNull(catalog(obj))
            catalogs.takeIf { it.isNotEmpty() }?.let { EpgSpec(base, it) }
        }.getOrNull()
    }

    /** Splits an add-on URL into its base path (without `/manifest.json`) and its `?query` suffix. */
    fun split(baseUrl: String): Pair<String, String> {
        val clean = baseUrl.trim().trimEnd('/')
        val q = clean.indexOf('?')
        var path = if (q >= 0) clean.substring(0, q).trimEnd('/') else clean
        if (path.endsWith("/manifest.json", ignoreCase = true)) {
            path = path.dropLast("/manifest.json".length)
        }
        return path to (if (q >= 0) clean.substring(q) else "")
    }

    fun manifestUrl(baseUrl: String): String = split(baseUrl).let { (p, q) -> "$p/manifest.json$q" }

    fun catalogUrl(baseUrl: String, type: String, id: String, extra: List<Pair<String, String>> = emptyList()): String {
        val (path, query) = split(baseUrl)
        val args = if (extra.isEmpty()) "" else "/" + extra.joinToString("&") { enc(it.first) + "=" + enc(it.second) }
        return "$path/catalog/${enc(type)}/${enc(id)}$args.json$query"
    }

    fun streamUrl(baseUrl: String, type: String, id: String): String {
        val (path, query) = split(baseUrl)
        return "$path/stream/${enc(type)}/${enc(id)}.json$query"
    }

    /** The add-on's host, for logs: its URL can carry a configuration token. */
    fun host(baseUrl: String): String = runCatching { URI(baseUrl.trim()).host }.getOrNull() ?: "add-on"

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

/**
 * Loads Live TV channel lists, on-demand stream links, and native Stremio EPG guides from installed
 * add-ons (such as Pengu Play or CNCVerse Bridge).
 */
internal object IptvAddonClient {
    private const val MAX_CHANNELS = 30_000
    private const val MAX_PAGES = 150
    private const val PAGE_LIMIT = 2000
    private const val GUIDE_PAGE_LIMIT = 1000
    private const val MAX_GUIDE_DAYS = 3
    private const val PARALLEL_GROUPS = 4
    /** Lists of one add-on read side by side; each reads up to [PARALLEL_GROUPS] genres at once as well. */
    private const val PARALLEL_LISTS = 3
    private const val LINKS_TTL_MS = 3 * 60_000L
    /**
     * How long a channel's link may take, retries included, before the click says the channel has no stream. It was
     * the 10 s a Stalker portal gets, but an add-on builds its answer on demand: PenguPlay's took 2-20 s on
     * 2026-12-06, and about one in four came back 502 after ~38 s, which a retry usually got past.
     */
    private const val LINK_TIMEOUT_MS = 60_000L
    /** One try at a link: past it, the request is given up and tried again. */
    private const val LINK_ATTEMPT_MS = 25_000L
    /**
     * One try at a manifest, list page or guide page. OkHttp's read timeout (90 s) only counts silence, so a server
     * that never answers held Live TV's test for the whole 90 s and then failed it.
     */
    private const val REQUEST_ATTEMPT_MS = 45_000L
    /** Tries per request, and the pauses between them. */
    private const val ATTEMPTS = 3
    private val RETRY_PAUSES_MS = longArrayOf(1_500L, 4_000L)
    /** How many of a channel's streams playback tries before it gives up (an event can list 300; see [rankStreams]). */
    internal const val MAX_STREAMS = 8

    /** fork:live-tv-stream-picker - how many of an event's streams the player's Sources panel offers. */
    internal const val MAX_LISTED = 50

    private val log = co.touchlab.kermit.Logger.withTag("IptvAddon")

    /** `sport` and `sports`: a sports add-on (Sports Streams) lists its channels and its matches under these. */
    private val TYPES = setOf("tv", "channel", "channels", "live") + IptvAddonEvents.SPORT_TYPES
    /** Catalog extras a channel list may require: the genre and date are filled in here, skip is paging. */
    private val FILLABLE_EXTRAS = setOf("genre", "skip", "date")
    /** Lists of recordings rather than channels. Movies and series are not here: "Live Movies" is a channel list. */
    private val NOT_CHANNELS = listOf("highlight", "replay", "recap", "catchup", "catch-up", "vod")
    private val NOT_A_STREAM = Regex("(?i)support us|donat|buy me a coffee|patreon|ko-fi")
    private val TRAILING_TYPE = Regex("\\s*\\((tv|channel|channels|live)\\)\\s*$", RegexOption.IGNORE_CASE)
    private val LEADING_SYMBOLS = Regex("^[^\\p{L}\\p{N}]+")
    private val UTC_DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US).withZone(ZoneOffset.UTC)

    private val json = Json { ignoreUnknownKeys = true }

    private class CachedLinks(val at: Long, val candidates: List<IptvStreamCandidate>)
    private val linkCache = ConcurrentHashMap<String, CachedLinks>()

    /** Which extras the catalog declares: only those are sent. */
    private data class Paging(val skip: Boolean, val limit: Int?)

    /**
     * Returns every Live TV channel catalog offered by active installed add-ons. The add-on must also give streams
     * for the catalog's type: a list add-on (SIMKL's "Binge-worthy shows" is `tv` too) only names shows, and none of
     * its entries could be played.
     */
    fun channelLists(addons: List<ManagedAddon>): List<IptvAddonCatalogChoice> = addons.flatMap { addon ->
        val manifest = addon.manifest?.takeIf { addon.isActive } ?: return@flatMap emptyList()
        manifest.catalogs
            .filter { isChannelList(it) && streamsFor(manifest, it.type) }
            .map { IptvAddonCatalogChoice(addon, manifest, it) }
    }

    /**
     * The playlist dialog's choices: per add-on, "All lists" first when it offers two or more channel lists (so
     * an add-on split into "Sports – UK", "Sports – US", "Drama – UK" is one playlist, not five), then each list.
     */
    fun pickerChoices(addons: List<ManagedAddon>): List<IptvAddonCatalogChoice> =
        channelLists(addons).groupBy { it.addon.manifestUrl }.values.flatMap { lists ->
            if (lists.size >= 2) listOf(lists.first().copy(allLists = true)) + lists else lists
        }

    private fun streamsFor(manifest: AddonManifest, type: String): Boolean =
        manifest.resources.any { resource ->
            resource.name.equals("stream", ignoreCase = true) && resource.types.any { it.equals(type, ignoreCase = true) }
        }

    fun isChannelList(catalog: AddonCatalog): Boolean {
        if (catalog.type.lowercase(Locale.ROOT) !in TYPES) return false
        if (catalog.extra.any { it.isRequired && it.name.lowercase(Locale.ROOT) !in FILLABLE_EXTRAS }) return false
        val combined = "${catalog.id} ${catalog.name}".lowercase(Locale.ROOT)
        return NOT_CHANNELS.none { combined.contains(it) }
    }

    fun cleanName(name: String): String = name
        .replace(TRAILING_TYPE, "")
        .replace(LEADING_SYMBOLS, "")
        .trim()

    /** What one catalog gave: its channels by group (genre option, or "" for the unfiltered list). */
    private class CatalogLoad(
        val catalog: JsonObject,
        val groups: List<Pair<String, List<MetaItem>>>,
        val error: Throwable?,
        val paging: Paging,
        val extras: Set<String>,
    )

    suspend fun load(playlist: IptvPlaylist): IptvPlaylistContent = withContext(Dispatchers.IO) {
        val baseUrl = playlist.url?.trim().orEmpty()
        val addonType = playlist.addonType?.trim().orEmpty()
        val addonCatalog = playlist.addonCatalog?.trim().orEmpty()
        if (baseUrl.isEmpty() || addonType.isEmpty() || addonCatalog.isEmpty()) {
            throw IptvSourceException(IptvSourceException.Kind.NoUrl, "Add-on playlist is incomplete")
        }
        val allLists = addonCatalog == IptvAddonUrls.ALL_LISTS

        val manifest = fetchJsonObject(IptvAddonUrls.manifestUrl(baseUrl))
        val manifestCatalogs = (manifest["catalogs"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val catalogs = if (allLists) {
            manifestCatalogs.filter { isChannelList(it, manifest) }.takeIf { it.isNotEmpty() }
                ?: throw IptvSourceException(IptvSourceException.Kind.BadResponse, "Add-on offers no Live TV channel lists")
        } else {
            listOf(
                manifestCatalogs.firstOrNull { it.str("id") == addonCatalog && it.str("type").equals(addonType, ignoreCase = true) }
                    ?: throw IptvSourceException(IptvSourceException.Kind.BadResponse, "Add-on catalog \"$addonCatalog\" not found"),
            )
        }

        // A few lists at a time; awaitAll keeps the add-on's order, which is what de-duplication and grouping follow.
        // The channel cap counts across them all, so with lists side by side the first to arrive fill it first.
        val seenTotal = ConcurrentHashMap.newKeySet<String>()
        val listGate = Semaphore(PARALLEL_LISTS)
        val loads = coroutineScope {
            catalogs.map { catalog -> async { listGate.withPermit { loadCatalog(baseUrl, catalog, seenTotal) } } }.awaitAll()
        }
        if (loads.all { load -> load.groups.all { it.second.isEmpty() } }) {
            loads.firstNotNullOfOrNull { it.error }?.let { throw it.asIptvError() }
            throw IptvSourceException(IptvSourceException.Kind.BadResponse, "No channels found in add-on catalog")
        }

        // A channel listed twice (under two genres, under a genre and in the whole list, or in two of the add-on's
        // lists) is kept once, where it is first listed: two channels with one key would be the same channel twice.
        val categoryIds = LinkedHashMap<String, String>()
        val channels = ArrayList<IptvChannel>()
        val kept = HashSet<String>()
        var uid = 0
        val now = System.currentTimeMillis()
        for (load in loads) {
            val catalogType = load.catalog.str("type")
            // A sports list mixes 24/7 channels with single matches. Matches are kept under their sport and only
            // from shortly before kick-off; the channels go under the playlist's name.
            val sport = IptvAddonEvents.isSportType(catalogType)
            val catalogName = cleanName(load.catalog.str("name")).ifBlank { load.catalog.str("id") }
            // Single list: by genre, else under the playlist's name. All lists: under the list's name, split by
            // genre only when that list itself mixes genres ("Pluto TV · News"); "Sports – UK" stays one category.
            val singleName = playlist.name.ifBlank { catalogName }
            val subgroups = load.groups.flatMap { (genre, metas) -> metas.map { genre.ifBlank { it.genre.orEmpty() } } }
                .filter { it.isNotBlank() }.toSet()
            for ((genre, metas) in load.groups) {
                for (meta in metas) {
                    val event = sport && IptvAddonEvents.isEvent(meta.name, meta.startMs)
                    if (event && !IptvAddonEvents.showNow(meta.live, meta.startMs, now)) continue
                    if (!kept.add(meta.id)) continue
                    val sub = genre.ifBlank { meta.genre.orEmpty() }
                    val groupName = when {
                        sport && event -> meta.genre?.takeIf { it.isNotBlank() } ?: catalogName
                        sport -> playlist.name.ifBlank { IptvAddonUrls.host(baseUrl) }
                        !allLists -> sub.ifBlank { singleName }
                        subgroups.size >= 2 && sub.isNotBlank() -> "$catalogName · $sub"
                        else -> catalogName
                    }
                    // From the name, as an M3U group's is: a position moved whenever a genre came, went or
                    // failed to load, and hidden groups are kept by id. A sports list's groups get their own
                    // prefixes, which is how its playlist is told apart (it reloads more often, see IptvRepository).
                    val catId = categoryIds.getOrPut(groupName) {
                        when {
                            event -> IptvAddonEvents.CATEGORY_PREFIX + groupName
                            sport -> IptvAddonEvents.SPORT_CHANNELS_PREFIX + groupName
                            else -> "addon_cat:$groupName"
                        }
                    }
                    uid++
                    channels += IptvChannel(
                        uid = uid,
                        key = meta.id,
                        num = uid,
                        name = if (event) IptvAddonEvents.displayName(meta.name, meta.live, meta.startMs) else meta.name,
                        logo = meta.logo,
                        categoryId = catId,
                        url = IptvAddonUrls.ref(baseUrl, meta.type.ifBlank { catalogType }, meta.id),
                        epgId = meta.id,
                    )
                }
            }
        }
        val categories = categoryIds.entries.map { (name, id) -> IptvCategory(id = id, name = name) }
        // The add-on's own guide: read from every loaded list that takes a date.
        val guideCatalogs = if (epgProvider(manifest)) {
            loads.filter { "date" in it.extras }.map {
                IptvAddonUrls.EpgCatalog(it.catalog.str("type"), it.catalog.str("id"), limit = it.paging.limit != null, skip = it.paging.skip)
            }
        } else {
            emptyList()
        }
        val guideUrl = playlist.epgUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: guideCatalogs.takeIf { it.isNotEmpty() }?.let { IptvAddonUrls.epgUrl(baseUrl, it) }

        IptvPlaylistContent.build(
            playlist = playlist,
            categories = categories,
            channels = channels,
            guideUrl = guideUrl,
        )
    }

    /** Reads one catalog: each genre for its grouping, then the whole list; failures are kept, not thrown. */
    private suspend fun loadCatalog(baseUrl: String, catalog: JsonObject, seenTotal: MutableSet<String>): CatalogLoad {
        val type = catalog.str("type")
        val id = catalog.str("id")
        val genres = genreOptions(catalog)
        val extras = extraNames(catalog)
        val required = requiredExtras(catalog)
        val paging = Paging(skip = "skip" in extras, limit = if ("limit" in extras) PAGE_LIMIT else null)

        // Unless the add-on insists on a genre, the whole list is read too, for the channels no genre option names.
        // A catalog that needs a date has nothing to read without one.
        val fetches: List<String?> = when {
            "date" in required -> emptyList()
            "genre" in required && genres.isNotEmpty() -> genres
            else -> genres + listOf(null)
        }
        val firstError = AtomicReference<Throwable?>(null)
        val gate = Semaphore(PARALLEL_GROUPS)
        // awaitAll keeps the order of [fetches], so the de-duplication is the same every time.
        var groups: List<Pair<String, List<MetaItem>>> = coroutineScope {
            fetches.map { genre ->
                async {
                    gate.withPermit {
                        val result = runCatching { readAllPages(baseUrl, type, id, genre, seenTotal, paging = paging) }
                        result.exceptionOrNull()?.let { err ->
                            if (err is CancellationException) throw err
                            log.w { "${IptvAddonUrls.host(baseUrl)}: list '$id' genre '${genre ?: "(all)"}' failed: ${describeIptvFailure(err)}" }
                            firstError.compareAndSet(null, err)
                        }
                        (genre ?: "") to result.getOrDefault(emptyList())
                    }
                }
            }.awaitAll()
        }
        if (groups.all { it.second.isEmpty() } && "date" in extras) {
            val today = UTC_DAY.format(Instant.now())
            val byDay = runCatching { readAllPages(baseUrl, type, id, null, seenTotal, date = today, paging = paging) }
            byDay.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val metas = byDay.getOrDefault(emptyList())
            if (metas.isNotEmpty()) {
                groups = listOf("" to metas)
            } else if (byDay.isFailure) {
                firstError.compareAndSet(null, byDay.exceptionOrNull())
            }
        }
        return CatalogLoad(catalog, groups, firstError.get(), paging, extras)
    }

    /** [isChannelList] for a catalog as the manifest's JSON gives it, with the add-on giving streams for its type. */
    private fun isChannelList(catalog: JsonObject, manifest: JsonObject): Boolean {
        val type = catalog.str("type").lowercase(Locale.ROOT)
        if (type !in TYPES) return false
        if (requiredExtras(catalog).any { it !in FILLABLE_EXTRAS }) return false
        val combined = "${catalog.str("id")} ${catalog.str("name")}".lowercase(Locale.ROOT)
        if (NOT_CHANNELS.any { combined.contains(it) }) return false
        val manifestTypes = (manifest["types"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT) }.orEmpty()
        return (manifest["resources"] as? JsonArray).orEmpty().any { resource ->
            when (resource) {
                is JsonPrimitive -> resource.contentOrNull.equals("stream", ignoreCase = true) && type in manifestTypes
                is JsonObject -> resource.str("name").equals("stream", ignoreCase = true) &&
                    ((resource["types"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT) }
                        ?.takeIf { it.isNotEmpty() } ?: manifestTypes).contains(type)
                else -> false
            }
        }
    }

    /**
     * Resolves playable stream candidates for an add-on channel on demand: empty when the add-on gives none in
     * [LINK_TIMEOUT_MS] (the caller says so). [fresh] asks again even when a link is cached: a reconnect after the
     * cached link stopped working must not get the same dead link back.
     */
    suspend fun streamCandidates(playlist: IptvPlaylist, channel: IptvChannel, fresh: Boolean = false): List<IptvStreamCandidate> =
        withContext(Dispatchers.IO) {
            val cacheKey = channel.url ?: "${playlist.id}:${channel.key}"
            val now = System.currentTimeMillis()
            if (fresh) {
                linkCache.remove(cacheKey)
            } else {
                linkCache[cacheKey]?.takeIf { now - it.at < LINKS_TTL_MS }?.let { return@withContext it.candidates }
            }

            val ref = IptvAddonUrls.decodeRef(channel.url) ?: run {
                val base = playlist.url?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext emptyList()
                val type = playlist.addonType?.trim()?.takeIf { it.isNotEmpty() && it != IptvAddonUrls.ALL_LISTS } ?: "tv"
                IptvAddonUrls.Ref(base, type, channel.key)
            }
            val host = IptvAddonUrls.host(ref.base)

            val obj = try {
                withTimeoutOrNull(LINK_TIMEOUT_MS) {
                    fetchJsonObject(IptvAddonUrls.streamUrl(ref.base, ref.type, ref.id), attemptMs = LINK_ATTEMPT_MS)
                }
                    ?: run {
                        log.w { "$host: no answer for '${channel.name}' in ${LINK_TIMEOUT_MS / 1000}s" }
                        return@withContext emptyList()
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w { "$host: streams for '${channel.name}' failed: ${describeIptvFailure(e)}" }
                return@withContext emptyList()
            }
            val streams = obj["streams"] as? JsonArray ?: run {
                log.w { "$host: answer for '${channel.name}' has no streams list" }
                return@withContext emptyList()
            }
            val offered = streams.mapNotNull { el ->
                val s = el as? JsonObject ?: return@mapNotNull null
                val link = s.str("url").trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: return@mapNotNull null
                val info = listOf(s.str("name"), s.str("title"), s.str("description")).joinToString(" ")
                if (NOT_A_STREAM.containsMatchIn(info)) return@mapNotNull null
                val text = s.str("title").ifBlank { s.str("description") }.oneLine()
                val name = s.str("name").oneLine()
                IptvStreamCandidate(
                    link, inferFormat(link), proxyRequestHeaders(s),
                    label = text.ifBlank { name },
                    detail = name.takeIf { text.isNotBlank() && it != text }.orEmpty(),
                ) to info
            }.distinctBy { it.first.url }
            val candidates = rankStreams(channel.name, offered)
            val tried = candidates.count { it.autoTry }
            if (offered.size > tried) {
                log.i { "$host: '${channel.name}' offered ${offered.size} streams; trying $tried, listing ${candidates.size}" }
            }

            if (candidates.isEmpty()) {
                log.w { "$host: ${streams.size} stream(s) for '${channel.name}', none a playable http(s) link" }
            } else {
                if (linkCache.size > 300) linkCache.clear()
                linkCache[cacheKey] = CachedLinks(now, candidates)
            }
            candidates
        }

    /** A stream's `behaviorHints.proxyHeaders.request`: the Referer, Origin or User-Agent its host insists on. */
    private fun proxyRequestHeaders(stream: JsonObject): Map<String, String> {
        val hints = stream["behaviorHints"] as? JsonObject ?: return emptyMap()
        val request = (hints["proxyHeaders"] as? JsonObject)?.get("request") as? JsonObject ?: return emptyMap()
        return buildMap {
            for ((name, value) in request) {
                val text = (value as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                if (name.isNotBlank() && text.isNotEmpty()) put(name.trim(), text)
            }
        }
    }

    /** Loads a Stremio native EPG guide (`epgProvider: true` + `date` catalog extra) into [XmltvGuide]. */
    suspend fun loadGuide(url: String, channels: List<IptvChannel>): XmltvGuide = withContext(Dispatchers.IO) {
        val spec = IptvAddonUrls.decodeEpgUrl(url)
            ?: throw IptvSourceException(IptvSourceException.Kind.BadUrl, "Bad add-on EPG URL")
        val host = IptvAddonUrls.host(spec.base)
        val now = System.currentTimeMillis()
        val windowStart = now - XmltvGuide.WINDOW_BEFORE_MS
        val windowEnd = now + XmltvGuide.WINDOW_AFTER_MS
        val dayMs = 24 * 60 * 60_000L
        val startMs = maxOf(windowStart, now - dayMs)
        val firstDay = startMs - Math.floorMod(startMs, dayMs)

        val entriesByChannel = HashMap<String, MutableList<IptvEpgEntry>>()
        var firstError: Throwable? = null
        for (catalog in spec.catalogs) {
            var dayStart = firstDay
            var days = 0
            while (dayStart < windowEnd && days < MAX_GUIDE_DAYS) {
                coroutineContext.ensureActive()
                val date = UTC_DAY.format(Instant.ofEpochMilli(dayStart))
                val dayIds = HashSet<String>()
                var skip = 0
                for (page in 0 until MAX_PAGES) {
                    coroutineContext.ensureActive()
                    // Only the extras the catalog declares: a router that matches `/date=...` alone 404s on more.
                    val extra = buildList {
                        add("date" to date)
                        if (catalog.skip && skip > 0) add("skip" to skip.toString())
                        if (catalog.limit) add("limit" to GUIDE_PAGE_LIMIT.toString())
                    }
                    val obj = try {
                        fetchJsonObject(IptvAddonUrls.catalogUrl(spec.base, catalog.type, catalog.id, extra))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.w { "$host: guide '${catalog.id}' for $date (page ${page + 1}) failed: ${describeIptvFailure(e)}" }
                        if (firstError == null) firstError = e
                        break
                    }
                    val metas = obj["metasDetailed"] as? JsonArray ?: obj["metas"] as? JsonArray ?: break
                    if (metas.isEmpty()) break
                    var newIds = 0
                    for (el in metas) {
                        val m = el as? JsonObject ?: continue
                        val id = m.str("id").trim().ifBlank { null } ?: continue
                        if (dayIds.add(id)) newIds++
                        val videos = m["videos"] as? JsonArray ?: continue
                        val list = entriesByChannel.getOrPut(id) { ArrayList() }
                        for (vEl in videos) {
                            val v = vEl as? JsonObject ?: continue
                            val start = parseTimeMs(v["startTime"]) ?: continue
                            val stop = parseTimeMs(v["endTime"]) ?: continue
                            if (stop <= start || stop < windowStart || start > windowEnd) continue
                            val title = v.str("title").trim().ifBlank { v.str("name").trim() }.ifBlank { null } ?: continue
                            val desc = v.str("overview").trim().ifBlank { v.str("description").trim() }.ifBlank { null }
                            // The programme's genres decide its kind (Films, Sport, News, Kids), as XMLTV categories do.
                            val kind = (v["genres"] as? JsonArray)
                                ?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.let(IptvProgrammeKind::of) }
                            val image = v.str("thumbnail").trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
                            list += IptvEpgEntry(
                                title = title,
                                startMs = start,
                                endMs = stop,
                                kind = kind,
                                desc = desc,
                                image = image,
                            )
                        }
                    }
                    if (newIds == 0 || !catalog.skip) break
                    skip += metas.size
                }
                dayStart += dayMs
                days++
            }
        }
        if (entriesByChannel.isEmpty()) firstError?.let { throw it.asIptvError() }

        val wantedIds = channels.mapNotNull { it.epgId?.lowercase(Locale.ROOT) }.toSet()
        val byId = LinkedHashMap<String, List<IptvEpgEntry>>()
        for ((id, list) in entriesByChannel) {
            val key = id.lowercase(Locale.ROOT)
            if (wantedIds.isEmpty() || key in wantedIds) {
                byId[key] = list.distinctBy { it.startMs }.sortedBy { it.startMs }.withoutOverlaps()
            }
        }
        XmltvGuide(url = url, fetchedAt = now, programmes = byId, names = emptyMap())
    }

    internal fun clearCache() {
        linkCache.clear()
    }

    private data class MetaItem(
        val id: String,
        val type: String,
        val name: String,
        val logo: String?,
        val genre: String?,
        /** The add-on marks it as on now (`releaseInfo` "LIVE", or "LIVE NOW" in the description). */
        val live: Boolean = false,
        /** Kick-off, when the entry gives one: what makes it a match rather than a channel. */
        val startMs: Long? = null,
    )

    private suspend fun readAllPages(
        baseUrl: String,
        type: String,
        catalogId: String,
        genre: String?,
        seenTotal: MutableSet<String>,
        date: String? = null,
        paging: Paging,
    ): List<MetaItem> {
        val list = ArrayList<MetaItem>()
        val seen = HashSet<String>()
        var skip = 0
        for (page in 0 until MAX_PAGES) {
            coroutineContext.ensureActive()
            val extra = buildList {
                genre?.let { add("genre" to it) }
                date?.let { add("date" to it) }
                if (paging.skip && (skip > 0 || paging.limit != null)) add("skip" to skip.toString())
                paging.limit?.let { add("limit" to it.toString()) }
            }
            val obj = try {
                fetchJsonObject(IptvAddonUrls.catalogUrl(baseUrl, type, catalogId, extra))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (page == 0) throw e
                break
            }
            val metas = obj["metas"] as? JsonArray ?: obj["metasDetailed"] as? JsonArray ?: break
            var added = 0
            var full = false
            for (el in metas) {
                val m = el as? JsonObject ?: continue
                val id = m.str("id").trim().ifBlank { null } ?: continue
                val name = m.str("name").trim().ifBlank { null } ?: continue
                if (!seen.add(id)) continue
                // The cap counts channels across every genre and list; one already counted costs nothing.
                if (id !in seenTotal && seenTotal.size >= MAX_CHANNELS) {
                    full = true
                    break
                }
                seenTotal += id
                added++
                val logo = m.str("logo").ifBlank { m.str("poster") }.trim()
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                val ownGenre = (m["genres"] as? JsonArray)?.firstOrNull()?.let { it as? JsonPrimitive }?.contentOrNull?.trim()?.ifBlank { null }
                val releaseInfo = m.str("releaseInfo")
                list += MetaItem(
                    id, m.str("type").trim(), name, logo, ownGenre,
                    live = IptvAddonEvents.isLive(releaseInfo, m.str("description")),
                    startMs = IptvAddonEvents.startMs(releaseInfo, m.str("released")),
                )
            }
            // Without a declared skip there is no next page to ask for.
            if (!paging.skip || metas.isEmpty() || added == 0 || full) break
            skip += metas.size
        }
        return list
    }

    /**
     * [readJsonObject], tried up to [ATTEMPTS] times, each try given [attemptMs]. Only a failure that can pass is
     * tried again: no answer, a dropped connection, 429 or a 5xx. A 404 or an answer that is not JSON is final.
     */
    private suspend fun fetchJsonObject(url: String, attemptMs: Long = REQUEST_ATTEMPT_MS): JsonObject {
        var last: IptvSourceException? = null
        for (attempt in 0 until ATTEMPTS) {
            if (attempt > 0) {
                delay(RETRY_PAUSES_MS[attempt - 1])
                log.i { "${IptvAddonUrls.host(url)}: trying again (${attempt + 1}/$ATTEMPTS) after ${last?.let(::describeIptvFailure)}" }
            }
            try {
                return withTimeout(attemptMs) { readJsonObject(url) }
            } catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                last = IptvSourceException(IptvSourceException.Kind.Network, "No answer in ${attemptMs / 1000}s", cause = e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IptvSourceException) {
                if (!isTransient(e)) throw e
                last = e
            }
        }
        throw checkNotNull(last)
    }

    internal fun isTransient(e: IptvSourceException): Boolean = when (e.kind) {
        IptvSourceException.Kind.Network -> true
        IptvSourceException.Kind.Http -> e.httpCode == 408 || e.httpCode == 429 || (e.httpCode ?: 0) in 500..599
        else -> false
    }

    /** Words that mark one of an event's streams as a game that is over ("ENDED | ...", "End | Getafe vs. Valencia"). */
    private val ENDED = Regex("""(?i)(?:^|[^\p{L}])(?:ended|finished|end)\s*[|:]""")

    /**
     * The streams offered, best first: at most [MAX_LISTED] for the player's Sources panel, of which playback tries the
     * first [MAX_STREAMS] on its own (the rest have [IptvStreamCandidate.autoTry] off). Add-ons such as PenguPlay answer an event with
     * every feed they found for it (6 to 297 on 2026-12-06, from other broadcasters, other games and games already
     * over), and playback walked them in the add-on's order: the first could be a finished game, and a list of
     * hundreds never ran out. Games marked over are left out while anything else is offered; the rest are ordered by
     * how many words of [channelName] their description shares (the event's teams), then as the add-on gave them.
     */
    internal fun rankStreams(channelName: String, offered: List<Pair<IptvStreamCandidate, String>>): List<IptvStreamCandidate> {
        val notOver = offered.filterNot { (_, info) -> ENDED.containsMatchIn(info) }.ifEmpty { offered }
        val wanted = IptvSportMatch.words(channelName).filter { it.length >= 3 && it !in RANK_IGNORED && it.any(Char::isLetter) }.toSet()
        val ranked = if (wanted.isEmpty()) {
            notOver.map { it.first }
        } else {
            notOver
                .withIndex()
                .sortedWith(compareByDescending<IndexedValue<Pair<IptvStreamCandidate, String>>> { (_, pair) ->
                    val words = IptvSportMatch.words(pair.second).toSet()
                    wanted.count { it in words }
                }.thenBy { it.index })
                .map { it.value.first }
        }
        // fork:live-tv-stream-picker - the Sources panel lists more than failover tries on its own.
        return ranked.take(MAX_LISTED).mapIndexed { i, candidate -> if (i < MAX_STREAMS) candidate else candidate.copy(autoTry = false) }
    }

    /** One line for the Sources panel: an add-on's line breaks become " · ". */
    private fun String.oneLine(): String = lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" · ")

    /** Words in an event's name that say nothing about which stream is the event's. */
    private val RANK_IGNORED = setOf("live", "the", "and", "tv", "hd", "fhd", "uhd", "event", "vs", "versus")

    private suspend fun readJsonObject(url: String): JsonObject = IptvHttp.get(url, IPTV_DEFAULT_HEADERS) { input ->
        val text = input.gunzipIfNeeded().bufferedReader(Charsets.UTF_8).readTextAtMost(MAX_ADDON_ANSWER_CHARS)
            ?.removePrefix("﻿")
            ?: throw IptvSourceException(IptvSourceException.Kind.BadResponse, "Add-on answer is too large")
        // An HTML error page or a captive portal is a bad answer, not a network failure.
        try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            throw IptvSourceException(IptvSourceException.Kind.BadResponse, "Add-on answer is not JSON", cause = e)
        } ?: throw IptvSourceException(IptvSourceException.Kind.BadResponse, "Add-on answer is not a JSON object")
    }

    private fun genreOptions(catalog: JsonObject): List<String> {
        (catalog["extra"] as? JsonArray)?.forEach { el ->
            val e = el as? JsonObject ?: return@forEach
            if (!e.str("name").equals("genre", ignoreCase = true)) return@forEach
            val opts = e["options"] as? JsonArray ?: return emptyList()
            return opts.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } }.distinct()
        }
        val supported = catalog["extraSupported"] as? JsonArray ?: return emptyList()
        if (supported.none { (it as? JsonPrimitive)?.contentOrNull.equals("genre", ignoreCase = true) }) return emptyList()
        val genres = catalog["genres"] as? JsonArray ?: return emptyList()
        return genres.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } }.distinct()
    }

    private fun extraNames(catalog: JsonObject): Set<String> = buildSet {
        (catalog["extra"] as? JsonArray)?.forEach { el ->
            (el as? JsonObject)?.str("name")?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        (catalog["extraSupported"] as? JsonArray)?.forEach { el ->
            (el as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    /** Extras the catalog cannot be read without (`isRequired`, or the older `extraRequired` list). */
    private fun requiredExtras(catalog: JsonObject): Set<String> = buildSet {
        (catalog["extra"] as? JsonArray)?.forEach { el ->
            val e = el as? JsonObject ?: return@forEach
            if ((e["isRequired"] as? JsonPrimitive)?.booleanOrNull == true) add(e.str("name").lowercase(Locale.ROOT))
        }
        (catalog["extraRequired"] as? JsonArray)?.forEach { el ->
            (el as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    private fun epgProvider(manifest: JsonObject): Boolean {
        val hints = manifest["behaviorHints"] as? JsonObject ?: return false
        return (hints["epgProvider"] as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun inferFormat(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".mpd", ignoreCase = true) -> IptvStreamFormat.DASH
            path.endsWith(".ts", ignoreCase = true) -> IptvStreamFormat.TS
            else -> IptvStreamFormat.HLS
        }
    }

    internal fun parseTimeMs(el: JsonElement?): Long? {
        val prim = el as? JsonPrimitive ?: return null
        prim.longOrNull?.let { return if (it < 100_000_000_000L) it * 1000L else it }
        val s = prim.contentOrNull?.trim()?.ifBlank { return null } ?: return null
        s.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000L else it }
        return runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
}

/** One add-on answer is held whole; a few MB at most in practice, so this only stops a runaway body. */
private const val MAX_ADDON_ANSWER_CHARS = 32 * 1024 * 1024

/** The whole text, or null once it runs past [limit] characters. */
internal fun java.io.Reader.readTextAtMost(limit: Int): String? {
    val out = StringBuilder()
    val buffer = CharArray(16 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toString()
        if (out.length + read > limit) return null
        out.appendRange(buffer, 0, read)
    }
}

/**
 * Single matches in a sports add-on's lists, told apart from its 24/7 channels. A match is listed hours or days
 * ahead and has nothing to play until it starts, so it is left out until [LEAD_MS] before kick-off, and a
 * playlist holding matches is reloaded every [REFRESH_MS] instead of by the refresh setting.
 */
internal object IptvAddonEvents {
    val SPORT_TYPES = setOf("sport", "sports")

    /** The category id prefix of a match group. */
    const val CATEGORY_PREFIX = "addon_events:"
    /** The category id prefix of a sports list's channel group: the playlist reloads often even with no match on. */
    const val SPORT_CHANNELS_PREFIX = "addon_sport:"

    const val LEAD_MS = 15 * 60_000L
    const val REFRESH_MS = 15 * 60_000L

    /** Past this after kick-off, a match the add-on no longer calls live is taken as over. */
    private const val OVER_AFTER_MS = 5 * 60 * 60_000L

    // "07 Dec 2026 · 17:30 UTC", the form Sports Streams gives in `releaseInfo`.
    private val DAY_TIME = Regex("""(\d{1,2})\s+([A-Za-z]{3})[A-Za-z]*\.?\s+(\d{4})\D{1,6}?(\d{1,2}):(\d{2})""")
    private val VERSUS = Regex("""(?i)\s(vs?\.?|@)\s""")
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    fun isSportType(type: String): Boolean = type.trim().lowercase(Locale.ROOT) in SPORT_TYPES

    /** A playlist read from a sports list, whose matches come and go (whether or not any is on just now). */
    fun hasEvents(content: IptvPlaylistContent): Boolean =
        content.playlist.type == IptvPlaylistType.Addon && (
            isSportType(content.playlist.addonType.orEmpty()) ||
                content.categories.any { it.id.startsWith(CATEGORY_PREFIX) || it.id.startsWith(SPORT_CHANNELS_PREFIX) }
            )

    fun isLive(releaseInfo: String, description: String): Boolean =
        releaseInfo.trim().equals("live", ignoreCase = true) || description.contains("LIVE NOW", ignoreCase = true)

    /** Kick-off from `releaseInfo` ("07 Dec 2026 · 17:30 UTC", read as UTC) or an ISO `released`. */
    fun startMs(releaseInfo: String, released: String): Long? {
        DAY_TIME.find(releaseInfo)?.destructured?.let { (day, mon, year, hour, minute) ->
            val month = MONTHS.indexOf(mon.lowercase(Locale.ROOT)) + 1
            if (month > 0) {
                runCatching {
                    return LocalDateTime.of(year.toInt(), month, day.toInt(), hour.toInt(), minute.toInt())
                        .toInstant(ZoneOffset.UTC).toEpochMilli()
                }
            }
        }
        val iso = released.trim().takeIf { it.isNotEmpty() } ?: return null
        return runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
    }

    /** A match ("A vs B", or with a kick-off time), not a channel. */
    fun isEvent(name: String, startMs: Long?): Boolean = startMs != null || VERSUS.containsMatchIn(name)

    /** Live, about to start, or (with no kick-off given and not marked live) of unknown timing and so kept. */
    fun showNow(live: Boolean, startMs: Long?, now: Long): Boolean = when {
        live -> true
        startMs == null -> true
        else -> startMs - now <= LEAD_MS && now - startMs <= OVER_AFTER_MS
    }

    /** A match not yet live carries its kick-off in local time ("17:30 · A vs B"). */
    fun displayName(name: String, live: Boolean, startMs: Long?, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
        if (live || startMs == null) name else "${CLOCK.format(Instant.ofEpochMilli(startMs).atZone(zone))} · $name"
}
