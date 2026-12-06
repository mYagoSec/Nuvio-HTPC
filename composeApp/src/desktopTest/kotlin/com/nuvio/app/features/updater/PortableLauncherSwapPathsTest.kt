package com.nuvio.app.features.updater

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PortableLauncherSwapPathsTest {
    private val tempRoots = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        tempRoots.forEach { it.deleteRecursively() }
    }

    @Test
    fun renamedLegacyLauncherIsRemovedAndCanonicalNuvioIsRelaunched() {
        val install = tempDir()
        val legacyLauncher = File(install, "NuvioFork.exe").apply { writeText("old launcher") }

        val paths = portableLauncherSwapPaths(install, legacyLauncher)

        assertEquals(File(install, "Nuvio.exe").canonicalFile, paths.launchExe)
        assertEquals("NuvioFork.exe", paths.staleLauncherRelativePath)
    }

    @Test
    fun canonicalLauncherIsNeverScheduledForRemoval() {
        val install = tempDir()
        val launcher = File(install, "Nuvio.exe").apply { writeText("current launcher") }

        val paths = portableLauncherSwapPaths(install, launcher)

        assertEquals(File(install, "Nuvio.exe").canonicalFile, paths.launchExe)
        assertNull(paths.staleLauncherRelativePath)
    }

    @Test
    fun launcherOutsideInstallRootIsNeverScheduledForRemoval() {
        val install = tempDir()
        val externalRoot = tempDir()
        val launcher = File(externalRoot, "NuvioFork.exe").apply { writeText("external launcher") }

        val paths = portableLauncherSwapPaths(install, launcher)

        assertEquals(File(install, "Nuvio.exe").canonicalFile, paths.launchExe)
        assertNull(paths.staleLauncherRelativePath)
    }

    private fun tempDir(): File =
        Files.createTempDirectory("portable-launcher-swap-test").toFile().also { tempRoots += it }
}
