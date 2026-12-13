package com.galiais.agent.engine.fs

import com.galiais.agent.engine.DEFAULT_WORKSPACE
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

class ExternalTreeRegressionTest {
    private val storage = FileScope.ANDROID_STORAGE
    private val local = FileRef(storage, "/storage/emulated/0")
    private val root = FileRef(storage, "saf://abc")
    private val child = FileRef(storage, "saf://abc/primary%3ADev%2Fsrc")

    @Test fun fileBrowserDoesNotBypassTheStorageRouter() {
        val ui = listOf(File("."), File("app")).map { File(it, "src/main/java/com/galiais/agent/ui") }
            .single { File(it, "FilesScreen.kt").isFile }
        val sources = File(ui, "files").walkTopDown().filter { it.extension in setOf("kt", "java") } +
            sequenceOf(File(ui, "FilesScreen.kt"))
        val bypass = Regex("""\b(?:physicalPathFor|resolvePhysicalFile)\b""")
        val offenders = sources.filter { bypass.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertTrue("Route browser paths through the repository first: $offenders", offenders.isEmpty())
    }

    @Test fun documentTreesNeverReachPhysicalResolution() {
        for (refs in listOf(listOf(root), listOf(child), listOf(root, child), listOf(local, child), listOf(child, local))) {
            assertThrows(IllegalArgumentException::class.java) {
                resolveToolDirectories(refs) { throw AssertionError("Unexpected physical lookup for $it") }
            }
        }
    }

    @Test fun localToolsPreserveOrderAndNeverRedirectMissingDestinations() {
        val temp = Files.createTempDirectory("tool-folders").toFile()
        try {
            val first = File(temp, "a").apply { check(mkdir()) }
            val second = File(temp, "b").apply { check(mkdir()) }
            val linux = FileRef(FileScope.LINUX_WORKSPACE, DEFAULT_WORKSPACE)
            assertEquals(listOf(first, second), resolveToolDirectories(listOf(linux, local)) {
                if (it == linux) first else second
            })
            assertThrows(IllegalStateException::class.java) { resolveToolDirectories(listOf(local)) { File(temp, "gone") } }
            assertThrows(SecurityException::class.java) { resolveToolDirectories(listOf(local)) { throw SecurityException() } }
            assertThrows(CancellationException::class.java) { resolveToolDirectories(listOf(local)) { throw CancellationException() } }
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun unmountPurgesOnlyItsTreeAndBindingsFromBothDirections() {
        val guest = "/mnt/purrcat-0123456789abcdef0123"
        val removal = RemovedTree("abc", listOf(guest), "saf://other")
        val expired = RemovedTree(null, listOf(guest), "saf://other")
        assertFalse(expired.contains(storage, child.path))
        assertTrue(expired.contains(FileScope.LINUX_WORKSPACE, "$guest/src"))
        val stale = listOf("android_storage|saf://abc", "android_storage|${child.path}",
            "linux_workspace|$guest", "linux_root|$guest/src")
        val keep = listOf("android_storage|saf://abcd", "linux_root|${guest}0", "host_root|$guest", "android_storage|/sdcard/a|b")
        val tab = FileTab(scope = storage, path = child.path, backStack = stale + keep, forwardStack = keep + stale)
        assertEquals(tab.copy(path = "saf://other", backStack = keep, forwardStack = keep), removal.cleanTab(tab))
        assertEquals(DEFAULT_WORKSPACE, removal.cleanTab(tab.copy(scope = FileScope.LINUX_ROOT, path = "$guest/src")).path)
        assertEquals(local.path, removal.cleanTab(tab.copy(path = local.path)).path)
        assertEquals(root.path, child.parentPath)
        assertEquals(root.path, root.parentPath)
    }
}
