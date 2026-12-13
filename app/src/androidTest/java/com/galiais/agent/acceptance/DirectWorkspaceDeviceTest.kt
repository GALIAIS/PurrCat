package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.*
import com.galiais.agent.launchPlatformProcess
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Requires a provisioned, stopped PRoot in the isolated acceptance package. No broad storage grants. */
class DirectWorkspaceDeviceTest {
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
