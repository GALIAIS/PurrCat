package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.*
import com.galiais.agent.launchPlatformProcess
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Requires a provisioned, stopped PRoot in the isolated acceptance package. No broad storage grants. */
class DirectWorkspaceDeviceTest {
    @Test fun removingExpiredTreeClearsNestedTrustWithoutTouchingNeighbors() = expiredTree(explicit = true)

    @Test fun runtimeRefreshDropsRevokedBindingsButKeepsTheCopy() = expiredTree(explicit = false)

    private fun expiredTree(explicit: Boolean) = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        if (!app.runtime.snapshot.value.bound && InstrumentationRegistry.getArguments().getString("liveRuntime") != "true") {
            app.runtime.bind()
        }
        check(withTimeout(10_000) { app.runtime.snapshot.first { it.bound } }.idle)
        val fm = app.fileManager
        val settings = app.settings
        val before = settings.state.value
        val doc = "primary:Android/media/${app.packageName}/expired-${System.nanoTime()}"
        val authority = "com.android.externalstorage.documents"
        val uri = android.provider.DocumentsContract.buildTreeDocumentUri(authority, doc)
        val tree = fm.mountSafTree(uri, "Expired").copy(
            directDocuments = listOf(doc), workspaceMirrorPath = "$DEFAULT_WORKSPACE/mounts/expired",
        )
        val root = resolveDirectWorkspace(tree.id, authority, doc, doc, android.os.Environment.getExternalStorageDirectory()).guest
        val child = "$root/子目录 a"
        val other = "$root-other"
        try {
            // Recreate a persisted binding after the provider has revoked its grant.
            fm.javaClass.getDeclaredMethod("saveSafTrees", List::class.java).apply { isAccessible = true }
                .invoke(fm, fm.mountedSafTrees.value.map { if (it.id == tree.id) tree else it })
            check(runCatching { directWorkspace(app, tree, doc) }.isFailure)
            settings.addProject(root)
            settings.toggleProjectCollapsed(root)
            settings.setDefaultCwd(root)
            listOf(root, child, other).forEach(settings::trust)
            if (explicit) {
                app.removeExternalTree(tree)
                check(fm.mountedSafTrees.value.none { it.id == tree.id })
            } else {
                fm.refreshDirectMounts()
                val retained = fm.mountedSafTrees.value.single { it.id == tree.id }
                check(retained.workspaceMirrorPath == tree.workspaceMirrorPath)
                check(retained.directDocuments.isEmpty()) { "Revoked workspace still associated" }
            }
            val state = settings.state.value
            check(root !in state.projects && root !in state.collapsedProjects && state.defaultCwd != root)
            check(state.trustedProjects == before.trustedProjects + other) { "Unexpected trust after detach: ${state.trustedProjects - before.trustedProjects}" }
        } finally {
            if (fm.mountedSafTrees.value.any { it.id == tree.id }) fm.unmountSafTree(tree.id)
            listOf(root, child, other).forEach(settings::untrust)
            settings.removeProject(root)
            settings.setDefaultCwd(before.defaultCwd)
        }
    }

    @Test fun isolatedExternalDirectory() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(File(app.filesDir, "linux-proot/.galiais-ready").exists())
        val parent = File(requireNotNull(app.getExternalFilesDir(null)), "mount-test-${System.nanoTime()}")
        val source = File(parent, "项目 with spaces")
        check(source.mkdirs())
        val mount = DirectWorkspace("isolated", "test", source, DIRECT_PREFIX + "0123456789abcdef0123")
        val config = File(app.filesDir, "workspace-mounts.list")
        val original = config.takeIf { it.exists() }?.readBytes()
        val files = WorkspaceFiles(app.runtime, app.envSsh)
        val fm = app.fileManager
        // Isolate the VFS test from Android's interactive document picker.
        val mounts = fm.javaClass.getDeclaredField("directMounts").apply { isAccessible = true }
        val previous = mounts.get(fm)
        fun guest(command: String) {
            launchPlatformProcess(app, RUNTIME_MODE_PROOT, File(app.filesDir, "vm-runtime/run-proot.sh"),
                listOf("/bin/sh", "-ec", command)).use { managed ->
                val reader = managed.process.inputStream.bufferedReader()
                managed.acknowledge(reader)
                check(managed.process.waitFor(15, TimeUnit.SECONDS))
                check(managed.process.exitValue() == 0) {
                    "Guest failure ${managed.process.exitValue()} " + managed.process.errorStream.bufferedReader().readText().takeLast(500)
                }
            }
        }
        try {
            File(source, "in.txt").writeText("input")
            File(parent, "neighbor").writeText("outside")
            writeDirectMountList(app, listOf(mount))
            guest("cd '${mount.guest}'; test x\$(cat in.txt) = xinput; test ! -e ../neighbor; printf guest > out.txt")
            check(File(source, "out.txt").readText() == "guest")
            mounts.set(fm, mapOf(mount.guest to mount))
            check(files.list(mount.guest).map { it.name }.toSet() == setOf("in.txt", "out.txt"))
            check((files.read("${mount.guest}/out.txt") as FilePreview.Text).content == "guest")
            files.write("${mount.guest}/out.txt", "edited")
            check(File(source, "out.txt").readText() == "edited")
            check(runCatching { files.remove(mount.guest) }.isFailure)
            writeDirectMountList(app, emptyList())
            mounts.set(fm, previous)
            guest("test ! -e '${mount.guest}/out.txt'")
            check(runCatching { files.list(mount.guest) }.isFailure)
            check(File(parent, "neighbor").readText() == "outside")
        } finally {
            mounts.set(fm, previous)
            if (original != null) config.writeBytes(original) else config.delete()
            parent.deleteRecursively()
        }
    }
}
