param(
    [Parameter(Mandatory = $true)]
    [string]$Msys2Root
)

$ErrorActionPreference = 'Stop'
$ucrt64 = Join-Path $Msys2Root 'ucrt64'
$bin = Join-Path $ucrt64 'bin'
$meson = Join-Path $bin 'meson.exe'
$sourceDir = Join-Path $env:GITHUB_WORKSPACE 'build-deps\libass'
$buildDir = Join-Path $env:GITHUB_WORKSPACE 'build-deps\libass-build'
$renderSource = Join-Path $sourceDir 'libass\ass_render.c'
$dll = Join-Path $bin 'libass-9.dll'

foreach ($required in @($meson, $renderSource, (Join-Path $bin 'gcc.exe'), (Join-Path $bin 'pkg-config.exe'))) {
    if (-not (Test-Path $required)) {
        throw "Missing libass build input: $required"
    }
}

$source = [System.IO.File]::ReadAllText($renderSource).Replace("`r`n", "`n")
$pattern = 'static void add_background\(RenderContext \*state, EventImages \*event_images\)\s*\{.*?\n\}'
$match = [regex]::Match($source, $pattern, [System.Text.RegularExpressions.RegexOptions]::Singleline)
if (-not $match.Success) {
    throw 'Could not locate libass 0.17.5 add_background() implementation.'
}
if ($source.Contains('Nuvio: combine every visible glyph in this event into one alpha mask')) {
    throw 'The whole-event shadow patch is already present; refusing to patch twice.'
}

$replacement = @'
static void add_background(RenderContext *state, EventImages *event_images)
{
    ASS_Renderer *render_priv = state->renderer;

    // Nuvio: combine every visible glyph in this event into one alpha mask, then
    // blur that mask once. This gives the complete phrase a single connected shadow
    // silhouette instead of separate shadows behind each character.
    int size_x = state->shadow_x > 0 ?
        lround(state->shadow_x * state->border_scale_x) : 0;
    int size_y = state->shadow_y > 0 ?
        lround(state->shadow_y * state->border_scale_y) : 0;
    int raw_left = event_images->left + size_x;
    int raw_top = event_images->top + size_y;
    int raw_right = event_images->left + event_images->width + size_x;
    int raw_bottom = event_images->top + event_images->height + size_y;

    const double blur_radius_scale = 2.0 / sqrt(log(256.0));
    int32_t blur_mask_x = 0, blur_mask_y = 0;
    double blur_r2x = restore_blur(quantize_blur(
        FFMAX(0.0, state->blur * state->blur_scale_x * blur_radius_scale), &blur_mask_x));
    double blur_r2y = restore_blur(quantize_blur(
        FFMAX(0.0, state->blur * state->blur_scale_y * blur_radius_scale), &blur_mask_y));
    int pad_x = blur_r2x > 0.0 ? (int) ceil(3.0 * sqrt(blur_r2x)) : 0;
    int pad_y = blur_r2y > 0.0 ? (int) ceil(3.0 * sqrt(blur_r2y)) : 0;

    int left = FFMAX(raw_left - pad_x, 0);
    int top = FFMAX(raw_top - pad_y, 0);
    int right = FFMIN(raw_right + pad_x, render_priv->width);
    int bottom = FFMIN(raw_bottom + pad_y, render_priv->height);
    int w = right - left;
    int h = bottom - top;
    if (w < 1 || h < 1)
        return;

    Bitmap background = { 0 };
    if (!ass_alloc_bitmap(&render_priv->engine, &background, w, h, true))
        return;
    background.left = left;
    background.top = top;

    // Union the alpha of the character and outline images. The individual shadow
    // images are deliberately excluded; the single combined bitmap below is the only
    // shadow this event receives.
    for (ASS_Image *glyph = event_images->imgs; glyph; glyph = glyph->next) {
        if (glyph->type == IMAGE_TYPE_SHADOW || !glyph->bitmap || glyph->w <= 0 || glyph->h <= 0)
            continue;

        for (int y = 0; y < glyph->h; y++) {
            int dst_y = glyph->dst_y + size_y + y - top;
            if (dst_y < 0 || dst_y >= h)
                continue;

            const uint8_t *src_row = glyph->bitmap + y * glyph->stride;
            uint8_t *dst_row = background.buffer + dst_y * background.stride;
            for (int x = 0; x < glyph->w; x++) {
                int dst_x = glyph->dst_x + size_x + x - left;
                if (dst_x < 0 || dst_x >= w)
                    continue;

                unsigned int src_alpha = src_row[x];
                unsigned int dst_alpha = dst_row[dst_x];
                dst_row[dst_x] = (uint8_t)(src_alpha + dst_alpha -
                    ((src_alpha * dst_alpha + 127) / 255));
            }
        }
    }

    if (blur_r2x > 0.0 || blur_r2y > 0.0) {
        if (!ass_gaussian_blur(&render_priv->engine, &background, blur_r2x, blur_r2y)) {
            ass_free_bitmap(&background);
            return;
        }
    }

    uint32_t clr = state->c[3];
    ass_apply_fade(&clr, state->fade);

    // my_draw_bitmap owns this buffer and frees it if image allocation fails.
    unsigned char *buffer = background.buffer;
    background.buffer = NULL;
    ASS_Image *img = my_draw_bitmap(buffer, background.w, background.h,
                                    (int) background.stride,
                                    background.left, background.top, clr, NULL);
    if (img) {
        img->type = IMAGE_TYPE_SHADOW;
        img->next = event_images->imgs;
        event_images->imgs = img;
    }
    ass_free_bitmap(&background);
}
'@

$replacement = $replacement.Replace("`r`n", "`n")
$updated = $source.Substring(0, $match.Index) + $replacement + $source.Substring($match.Index + $match.Length)

# libass normally applies sub-blur to glyph and outline bitmaps before rendering them.
# In background-box mode that same blur is reserved for the combined shadow mask above.
$glyphBlurAnchor = @'
                double blur_scale_x = state->blur_scale_x * blur_radius_scale;
                double blur_scale_y = state->blur_scale_y * blur_radius_scale;
                filter->blur_x = quantize_blur(info->blur * blur_scale_x, &shadow_mask_x);
                filter->blur_y = quantize_blur(info->blur * blur_scale_y, &shadow_mask_y);
'@
$glyphBlurReplacement = @'
                double blur_scale_x = state->blur_scale_x * blur_radius_scale;
                double blur_scale_y = state->blur_scale_y * blur_radius_scale;
                double glyph_blur = info->border_style == 4 ? 0.0 : info->blur;
                filter->blur_x = quantize_blur(glyph_blur * blur_scale_x, &shadow_mask_x);
                filter->blur_y = quantize_blur(glyph_blur * blur_scale_y, &shadow_mask_y);
'@
$glyphBlurAnchor = $glyphBlurAnchor.Replace("`r`n", "`n")
$glyphBlurReplacement = $glyphBlurReplacement.Replace("`r`n", "`n")
$glyphBlurIndex = $updated.IndexOf($glyphBlurAnchor, [System.StringComparison]::Ordinal)
if ($glyphBlurIndex -lt 0 -or $updated.IndexOf(
    $glyphBlurAnchor,
    $glyphBlurIndex + $glyphBlurAnchor.Length,
    [System.StringComparison]::Ordinal
) -ge 0) {
    throw 'Could not uniquely locate libass glyph-blur setup; refusing a partial shadow-only patch.'
}
$updated = $updated.Substring(0, $glyphBlurIndex) +
    $glyphBlurReplacement +
    $updated.Substring($glyphBlurIndex + $glyphBlurAnchor.Length)

if (-not $updated.Contains('Nuvio: combine every visible glyph in this event into one alpha mask')) {
    throw 'The patched libass source did not contain its verification marker.'
}
[System.IO.File]::WriteAllText($renderSource, $updated, [System.Text.UTF8Encoding]::new($false))

$env:MSYSTEM = 'UCRT64'
$env:MSYS2_ARG_CONV_EXCL = '--prefix='
$env:PATH = "$bin;$($Msys2Root)\usr\bin;$env:PATH"
$env:CPPFLAGS = (($env:CPPFLAGS + ' -DFRIBIDI_LIB_STATIC').Trim())

if (Test-Path $buildDir) {
    Remove-Item $buildDir -Recurse -Force
}
& $meson setup $buildDir $sourceDir "--prefix=$ucrt64" '--libdir=lib' '--wrap-mode=nodownload' '--auto-features=enabled' '--buildtype=release' '--default-library=shared' '-Dcoretext=disabled' '-Dasm=disabled' '-Dcheckasm=disabled' '-Dtest=disabled'
if ($LASTEXITCODE -ne 0) {
    throw 'Meson configuration of the patched libass failed.'
}

& $meson compile -C $buildDir
if ($LASTEXITCODE -ne 0) {
    throw 'Compilation of the patched libass failed.'
}

& $meson install -C $buildDir
if ($LASTEXITCODE -ne 0) {
    throw 'Installation of the patched libass failed.'
}
if (-not (Test-Path $dll)) {
    throw "Patched libass DLL was not installed at $dll"
}
Write-Host "Patched libass installed: $dll"
Write-Host "Patched libass size: $([math]::Round((Get-Item $dll).Length / 1KB, 1)) KB"
