package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.junit.Test
import java.io.File

/** Offline by default. The optional download case uses the normal installer and an unmetered connection. */
class OnDemandRuntimeTest {
    @Test fun isolatedRuntime() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("liveRuntime") == "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val log = File(app.filesDir, "on-demand-test.log")
        log.writeText("starting\n")
        val runtime = app.runtime
        val repo = app.conversations
        val online = args.getString("installOfficial")
        val id = online ?: args.getString("installCached")
        if (online != null) {
            check(BuiltInAgents.ALL.any { it.id == online })
            check(!app.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered)
        }
        val expected = args.getString("expected", "").split(',').filter { it.isNotBlank() }.toSet()
        val files = WorkspaceFiles(runtime, app.envSsh)
        val display = if (android.os.Build.VERSION.SDK_INT >= 31) IsolatedTestDisplay() else null
        try {
            withTimeout(if (online == null) 180_000 else 660_000) {
                while (!runtime.snapshot.value.bound) delay(100)
                withContext(Dispatchers.Main) {
                    runtime.switchMode(RUNTIME_MODE_PROOT)
                    if (runtime.snapshot.value.idle) runtime.start()
                }
                var previous = ""
                while (!runtime.snapshot.value.ready || !repo.initialSyncDone.value) {
                    val state = runtime.snapshot.value
                    if (previous != state.message) {
                        previous = state.message
                        log.appendText("${state.state} ${state.message}\n")
                    }
                    check(state.state != "error") { state.message }
                    delay(150)
                }
                repo.cliUpdates.refresh()
                val statuses = repo.cliUpdates.states.value
                check(statuses.size == 3)
                val installed = BuiltInAgents.ALL.filter { repo.hub.isInstalled(it.id) }.map { it.id }.toSet()
                log.appendText("ready $installed\n")
                check(installed == expected) { "Unexpected installations $installed" }
                check(statuses.values.none { it.bundled || it.canRestore })
                check(statuses.values.all { !it.missing || it.latestVersion != null })
                val dir = "$DEFAULT_WORKSPACE/purrcat-test-${System.nanoTime()}"
                files.createDirectory(dir)
                try {
                    files.write("$dir/hello.txt", "hello")
                    check(files.list(dir).any { it.name == "hello.txt" })
                    check(files.exec(listOf("cat", "hello.txt"), dir).stdout == "hello")
                    check(files.fuzzySearch("hlo", dir).any { it.fileName == "hello.txt" })
                    val bytes = byteArrayOf(0, -1, 1, 50)
                    files.writeBytes("$dir/bytes.bin", bytes)
                    check(files.readBytes("$dir/bytes.bin").contentEquals(bytes))
                    files.rename("$dir/bytes.bin", "$dir/renamed.bin")
                    check(runCatching { files.readBytes("$dir/renamed.bin", maxBytes = 2) }.isFailure)
                    files.writeBytes("$dir/empty", byteArrayOf())
                    check(files.readBytes("$dir/empty").isEmpty())
                    check(files.exec(listOf("git", "init", "-q"), dir).exitCode == 0)
                    check(files.gitOverview(dir).isRepo)
                    log.appendText("workspace OK\n")
                } finally { files.remove(dir) }
                if (online == "pi") {
                    check("pi" !in installed)
                    log.appendText("install pi from npm\n")
                    val result = repo.hub.install(BuiltInAgents.PI)
                    check(result.installed && result.error == null && repo.hub.isInstalled("pi"))
                    log.appendText("installed pi ${result.version}\n")
                    check(BuiltInAgents.ALL.filter { repo.hub.isInstalled(it.id) }.map { it.id }.toSet() == expected + online)
                } else if (id != null) {
                    val state = statuses.getValue(id)
                    check(state.missing && (online != null || state.cachedBytes > 0))
                    log.appendText("install $id ${state.cachedBytes}\n")
                    val observing = launch(start = CoroutineStart.UNDISPATCHED) {
                        repo.cliUpdates.states.map { it[id]?.phase }.distinctUntilChanged().collect {
                            log.appendText("phase $it\n")
                        }
                    }
                    try {
                        repo.cliUpdates.install(id, requireNotNull(state.latestVersion)).join()
                    } finally { observing.cancelAndJoin() }
                    val result = repo.cliUpdates.states.value.getValue(id)
                    log.appendText("installed ${result.currentVersion} ${result.error}\n")
                    check(result.currentVersion == state.latestVersion && !result.pendingRestart && repo.hub.isInstalled(id))
                    check(runtime.snapshot.value.ready)
                    check(BuiltInAgents.ALL.filter { repo.hub.isInstalled(it.id) }.map { it.id }.toSet() == expected + id)
                }
                for (agent in expected + listOfNotNull(id)) {
                    val binary = if (agent == "antigravity") "agy" else agent
                    val check = files.exec(listOf(binary, "--version"), DEFAULT_WORKSPACE)
                    val version = repo.cliUpdates.states.value[agent]?.currentVersion
                        ?: repo.hub.statuses.value.getValue(agent).version
                    check(check.exitCode == 0 && !version.isNullOrBlank() && version in (check.stdout + check.stderr)) {
                        "Failed to execute $binary from PATH"
                    }
                    log.appendText("binary $binary $version OK\n")
                }
                if (args.getString("disconnect") == "true") {
                    check("claude" in expected)
                    val service = runtime.javaClass.getDeclaredField("service").apply { isAccessible = true }.get(runtime)
                    val channel = service.javaClass.getDeclaredField("claude").apply { isAccessible = true }.get(service)
                    // Exercise the post-handshake failure callback without signalling any OS process by PID.
                    channel.javaClass.getDeclaredMethod("failure", String::class.java).apply { isAccessible = true }
                        .invoke(channel, "test disconnect")
                    withTimeout(15_000) {
                        while (runtime.snapshot.value.engineInfo?.has("claude") == true || repo.hub.isInstalled("claude")) delay(100)
                    }
                    check(runtime.snapshot.value.ready && repo.cliUpdates.states.value.getValue("claude").pendingRestart)
                    check(files.exec(listOf("printf", "available"), DEFAULT_WORKSPACE).stdout == "available")
                    if ("codex" in expected) check(runtime.snapshot.value.engineInfo?.has("codex") == true)
                    log.appendText("isolated disconnect OK\n")
                    repo.cliUpdates.reloadEngine("claude").join()
                    check(runtime.snapshot.value.ready && repo.hub.isInstalled("claude"))
                    check(runtime.snapshot.value.engineInfo?.has("claude") == true)
                    log.appendText("reconnect OK\n")
                }
            }
        } finally {
            try {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main) { if (runtime.snapshot.value.bound) runtime.stop() }
                    withTimeoutOrNull(10_000) {
                        while (!runtime.snapshot.value.idle && runtime.snapshot.value.bound) delay(100)
                    }
                }
            } finally { display?.close() }
        }
        log.appendText("done\n")
    }
}
