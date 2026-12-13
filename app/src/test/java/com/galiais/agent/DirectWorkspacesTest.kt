package com.galiais.agent

import com.galiais.agent.engine.fs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DirectWorkspacesTest {
    private val provider = "com.android.externalstorage.documents"
    private fun resolve(doc: String, grant: String = "primary:Code", authority: String = provider) =
        resolveDirectWorkspace("test", authority, grant, doc, File("/storage/emulated/0"))

    @Test fun stableDirectoriesAndVolumeGrants() {
        val mount = resolve("primary:Code/项目 a")
        assertEquals(mount, resolve(mount.docId, "primary:"))
        assertNotEquals(mount.guest, resolve("primary:Code/other").guest)
        assertEquals("/storage/emulated/0/Code/项目 a|${mount.guest}\n", directMountRecord(mount))
        val card = resolve("A0F0-22bB:Dev/Proj", "A0F0-22bB:Dev/")
        assertEquals("/storage/A0F0-22bB/Dev/Proj", card.source.path)
        assertTrue(directMountRecord(card).contains("|/mnt/purrcat-"))
    }

    @Test fun staysInGrantAndRejectsUnsafeMountNames() {
        for (name in listOf("primary:Code2", "primary:Code/../private", "primary:Code/.", "primary:Code/foo|bar",
            "primary:Code/a\nb", "primary:Code//child", "primary:Code/:x", "primary:Code/\\item", "fake:Code")) {
            assertTrue(name, runCatching { resolve(name) }.isFailure)
        }
        assertThrows(IllegalArgumentException::class.java) { resolve("primary:Code", authority = "fake.documents") }
        assertThrows(IllegalArgumentException::class.java) { resolve("primary:", "primary:") }
        val mount = resolve("primary:Code")
        for (name in listOf("/storage/emulated/0", "/storage/ABCD-1234", "/storage/unknown/app", "/data/test", "/storage/emulated/0/../x")) {
            assertThrows(IllegalArgumentException::class.java) { directMountRecord(mount.copy(source = File(name))) }
        }
        assertThrows(IllegalArgumentException::class.java) { directMountRecord(mount.copy(guest = "/etc")) }
    }

    @Test fun externalNamesKeepNavigationTargetsAndDistinguishNestedProjects() {
        val root = resolve("primary:Code")
        val nested = resolve("primary:Code/子目录 a")
        val trees = listOf(MountedSafTree("test", "uri", "Code", directDocuments = listOf(root.docId, nested.docId)))
        val tab = FileTab(scope = FileScope.LINUX_WORKSPACE, path = nested.guest)
        assertEquals("子目录 a", tab.displayTitle(trees))
        assertEquals("子目录 a", com.galiais.agent.ui.projectDisplayName(nested.guest, trees))
        assertEquals("Code", com.galiais.agent.ui.projectDisplayName(root.guest, trees))
        assertEquals("内部存储/Code/子目录 a/src", trees.externalDisplayPath("${nested.guest}/src"))
        assertNull(trees.externalDisplayPath("${root.guest}-other"))
        assertEquals("Code", tab.copy(path = root.guest).displayTitle(trees))
        val crumbs = com.galiais.agent.ui.files.buildPathBreadcrumbs("${nested.guest}/src", trees)
        assertEquals(listOf("子目录 a" to nested.guest, "src" to "${nested.guest}/src"), crumbs)
        assertEquals("purrcat-other", tab.copy(path = "/mnt/purrcat-other").displayTitle(trees))
    }

    @Test fun reusesTheNearestConnectedAncestorWithinTheGrant() {
        val root = resolve("primary:Code")
        val child = resolve("primary:Code/项目")
        val tree = MountedSafTree("test", "uri", "Code", directDocuments = listOf(root.docId, child.docId))
        assertEquals(child.guest, tree.connectedGuest(child.docId) { true })
        assertEquals("${child.guest}/src", tree.connectedGuest("${child.docId}/src") { true })
        assertEquals("${root.guest}/项目/src", tree.connectedGuest("${child.docId}/src") { it == root.guest })
        assertNull(tree.connectedGuest("primary:Code2") { true })
        assertNull(tree.connectedGuest(child.docId) { false })
    }

    @Test fun syncingACopyNeverWritesInsideTheOriginalOrAnotherExternalProject() {
        val root = resolve("primary:Code")
        val nested = resolve("primary:Code/other")
        val tree = MountedSafTree("test", "uri", "Code", directDocuments = listOf(root.docId))
        for (cwd in listOf(root.guest, "${root.guest}/src", nested.guest, "/home/../mnt/${root.guest.substringAfterLast('/')}")) {
            assertEquals("/home/agent/workspace/mounts/Code", resolveSafMirrorPath(tree, listOf(tree), cwd))
        }
        val old = tree.copy(workspaceMirrorPath = "${root.guest}/mounts/Code")
        assertEquals("/home/agent/workspace/mounts/Code", resolveSafMirrorPath(old, listOf(old), root.guest))
        assertNull(MountedSafTree.fromJson(old.toJson())!!.workspaceMirrorPath)
        assertNull(localMirrorPath("/mnt/../${root.guest}/mounts/Code"))
        assertNull(localMirrorPath(null))
        assertNull(localMirrorPath("/"))
        assertEquals("/home/agent/project/mounts/Code", resolveSafMirrorPath(tree, listOf(tree), "/home/agent/project"))
    }

    @Test fun projectPickerRoutesOnlyMountedTreesToPhoneStorage() {
        val trees = listOf(MountedSafTree("test", "uri", "Code"))
        fun scope(path: String) = com.galiais.agent.ui.projectBrowserScope(path, trees)
        assertEquals(FileScope.ANDROID_STORAGE, scope("saf://test"))
        assertEquals(FileScope.LINUX_WORKSPACE, scope("/home/agent"))
        assertNull(scope("saf://test2"))
        assertNull(scope("saf://test/../other"))
        assertNull(scope("relative"))
    }

    @Test fun persistentTreeRetainsSelectedSubdirectories() {
        val tree = MountedSafTree("id", "uri", "name", directDocuments = listOf("primary:Code", "primary:Code/test"))
        assertEquals(tree, MountedSafTree.fromJson(tree.toJson()))
        assertTrue(MountedSafTree.fromJson(tree.toJson().apply { remove("directDocuments") })!!.directDocuments.isEmpty())
    }
}
