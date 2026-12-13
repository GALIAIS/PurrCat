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

    @Test fun persistentTreeRetainsSelectedSubdirectories() {
        val tree = MountedSafTree("id", "uri", "name", directDocuments = listOf("primary:Code", "primary:Code/test"))
        assertEquals(tree, MountedSafTree.fromJson(tree.toJson()))
        assertTrue(MountedSafTree.fromJson(tree.toJson().apply { remove("directDocuments") })!!.directDocuments.isEmpty())
    }
}
