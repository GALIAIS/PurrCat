package com.galiais.agent

import com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO
import com.galiais.agent.engine.SELF_BUILD_CONFIRM_DIALOG
import com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.mobile.DeferredInstallPhase
import com.galiais.agent.engine.mobile.PendingSelfBuildInstall
import com.galiais.agent.engine.mobile.SelfBuildInstallCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SelfBuildConfigTest {

    private fun sampleInstall(id: String = "inst-1", staged: String = "/tmp/$id.apk", confirm: Boolean = false) =
        PendingSelfBuildInstall(
            id = id,
            guestApkPath = "/home/agent/workspace/Galiais/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk",
            stagedApkPath = staged,
            fileName = "app-arm64-v8a-debug.apk",
            requireConfirmation = confirm,
            details = "test",
            phase = DeferredInstallPhase.WAITING_FOR_IDLE,
        )

    @Test
    fun newRepositoryNameDoesNotOverwriteSavedSourcePaths() {
        val defaultPath = "/home/agent/workspace/PurrCat"
        assertEquals(defaultPath, SelfBuildConfig().repoDir)
        assertEquals(defaultPath, SelfBuildConfig.fromJson("{}").repoDir)
        for (path in listOf("/home/agent/workspace/Galiais", "/home/agent/projects/my-fork")) {
            val saved = SelfBuildConfig(repoDir = path)
            assertEquals(path, SelfBuildConfig.fromJson(saved.toJson().toString()).repoDir)
        }
    }

    @Test
    fun fastDebugBuildIsOptInAndIndependentOfTestAndInstallSettings() {
        assertFalse(SelfBuildConfig().fastDebugBuild)
        assertFalse(SelfBuildConfig.fromJson("""{"enabled":true}""").fastDebugBuild)
        val config = SelfBuildConfig(fastDebugBuild = true).validated()
        val restored = SelfBuildConfig.fromJson(config.toJson().toString())
        assertEquals(config, restored)
        assertTrue(restored.runUnitTests)
        assertFalse(restored.allowAgentApply)
    }

    @Test
    fun defaultsAndRoundTripsInstallConfirmMode() {
        val def = SelfBuildConfig()
        assertEquals(SELF_BUILD_CONFIRM_DIALOG, def.installConfirmMode)

        for (mode in listOf(SELF_BUILD_CONFIRM_DIALOG, SELF_BUILD_CONFIRM_AUTO, SELF_BUILD_CONFIRM_MANUAL)) {
            val cfg = SelfBuildConfig(
                enabled = true,
                allowAgentBuild = true,
                allowAgentApply = true,
                installConfirmMode = mode,
            ).validated()
            val decoded = SelfBuildConfig.fromJson(cfg.toJson().toString())
            assertEquals(mode, decoded.installConfirmMode)
            assertEquals(true, decoded.allowAgentBuild)
            assertEquals(true, decoded.allowAgentApply)
        }
    }

    @Test
    fun rejectsUnknownInstallConfirmModeAndFallsBackGracefullyOnFromJson() {
        assertThrows(IllegalArgumentException::class.java) {
            SelfBuildConfig(installConfirmMode = "yolo").validated()
        }
        val decoded = SelfBuildConfig.fromJson("""{"enabled":true,"installConfirmMode":"unknown"}""")
        assertEquals(SELF_BUILD_CONFIRM_DIALOG, decoded.installConfirmMode)
    }

    @Test
    fun deferredInstallWaitsUntilAgentBecomesIdleAndSettles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 80L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-1"))
            delay(120L)
            assertTrue("Busy agent must not be interrupted mid-turn", executed.isEmpty())
            assertEquals(DeferredInstallPhase.WAITING_FOR_IDLE, coordinator.pendingInstall.value?.phase)

            busy.value = false
            delay(200L)
            assertEquals(listOf("job-1"), executed)
            assertNull(coordinator.pendingInstall.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallRearmsIfAgentBecomesBusyDuringSettleWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 150L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-2"))
            busy.value = false
            delay(50L)
            busy.value = true
            delay(180L)
            assertTrue("Must re-arm when another turn starts before settle expires", executed.isEmpty())

            busy.value = false
            delay(260L)
            assertEquals(listOf("job-2"), executed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallCancelCleansUpStagedFileAndPreventsExecution() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val cleaned = CopyOnWriteArrayList<String>()
            val notices = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 40L,
                executeInstall = { executed += it.id },
                onCleanupStaged = { cleaned += it },
                onNotify = { notices += it },
            )
            coordinator.schedule(sampleInstall("job-3", staged = "/tmp/cancel-me.apk"))
            assertTrue(coordinator.cancel(reason = "已取消"))
            assertFalse(coordinator.cancel())
            assertEquals(listOf("/tmp/cancel-me.apk"), cleaned)
            assertEquals(listOf("已取消"), notices)
            assertNull(coordinator.pendingInstall.value)

            busy.value = false
            delay(120L)
            assertTrue(executed.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallNowExecutesImmediatelyOnceWithoutDuplicateTrigger() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 40L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-4"))
            assertTrue(coordinator.installNow("job-4"))
            delay(80L)
            busy.value = false
            delay(120L)
            assertEquals(listOf("job-4"), executed)
            assertNull(coordinator.pendingInstall.value)
        } finally {
            scope.cancel()
        }
    }
}
