package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test

class DesktopConnectTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private fun capture(name: String, node: SemanticsNodeInteraction) {
        val bitmap = node.captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("desktop-$name.png", bytes.toByteArray(), "image/png")
    }

    @Test fun officialPairingOnlyHandsCodeToChatGptAfterConfirmation() {
        val code = "pair-test-private"
        val link = "https://chatgpt.com/codex/pair?pairing_code=$code"
        val pair = RemoteQrParser.parse(link) as ParsedRemoteQr.OpenWeb
        var chosen = ""
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        QrParsedActionDialog(pair, onDismiss = {}) { chosen = it }
                    }
                }
            }
            compose.onNodeWithText(code, substring = true).assertDoesNotExist()
            check(chosen.isEmpty())
            capture("pair", compose.onNode(isDialog()))
            compose.onNodeWithText("前往 ChatGPT 验证").performClick()
            compose.runOnIdle { check(chosen == link) }
        }
        val handoff = officialDesktopIntent(chosen)
        check(handoff.`package` == "com.openai.chatgpt" && handoff.dataString == link)
        check(runCatching { officialDesktopIntent(link.replace("chatgpt.com", "chatgpt.com.test")) }.isFailure)
        check(runCatching { officialDesktopIntent("$link&pairing_code=another") }.isFailure)
    }

    @Test fun accountControllersAreAvailableWithoutLocalRuntime() {
        var selected = ""
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            for ((id, title) in listOf("codex" to "Codex", "claude" to "Claude", "antigravity" to "Antigravity")) {
                                EngineDiscoveryRow(id, title, EngineKind.of(id), EngineDiscoveryState(id),
                                    null, false, null, true, null, {}, { error("No direct host") }, { selected = it }, {})
                            }
                        }
                    }
                }
            }
            capture("accounts", compose.onRoot())
            for ((action, url) in listOf("打开 ChatGPT" to "https://chatgpt.com/codex",
                "打开 Claude" to "https://claude.ai/code", "打开控制台" to "https://antigravity.google.com")) {
                compose.onNodeWithText(action).performScrollTo().performClick()
                compose.runOnIdle { check(selected == url) }
                if (action != "打开 ChatGPT") {
                    val tab = officialDesktopIntent(url)
                    check(tab.dataString == url && tab.hasExtra("android.support.customtabs.extra.SESSION"))
                }
            }
            compose.onNodeWithText("连接").assertDoesNotExist()
        }
    }

    @Test fun failedProbeKeepsDraftAndLetsUserSaveWithoutConnecting() {
        val draft = RemoteEndpointConfig(engine = "codex", kind = RemoteEndpointKind.CODEX_WS,
            name = "测试电脑", url = "wss://pc.example/route", bearerToken = "fixture")
        var attempts = 0
        var dismissed = false
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        AddRemoteEndpointDialog(draft, onDismiss = { dismissed = true }) { endpoint, active, _ ->
                            check(endpoint.bearerToken == "fixture" && endpoint.url == draft.url)
                            attempts++
                            if (active) error("未收到初始化响应")
                        }
                    }
                }
            }
            compose.onNodeWithText("验证并连接").performClick()
            compose.onNodeWithText("未收到初始化响应").assertIsDisplayed()
            check(attempts == 1 && !dismissed)
            capture("draft", compose.onNode(isDialog()))
            compose.onNodeWithText("Claude").performClick()
            compose.onNodeWithText("云会话").performClick()
            compose.onNodeWithText(draft.url).assertDoesNotExist()
            compose.onNodeWithText("Codex").performClick()
            compose.onNodeWithText(draft.url).assertExists()
            compose.onNodeWithText("仅保存").performClick()
            compose.runOnIdle { check(dismissed && attempts == 2) }
        }
    }

    @Test fun sshDraftKeepsCustomPortAndMethodAcrossTabs() {
        val draft = RemoteEndpointConfig(engine = "codex", kind = RemoteEndpointKind.CODEX_SSH,
            name = "工作站", sshHost = "desktop", sshPort = 2202)
        var saved: RemoteEndpointConfig? = null
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        AddRemoteEndpointDialog(draft, onDismiss = {}) { endpoint, _, _ -> saved = endpoint }
                    }
                }
            }
            compose.onNode(hasSetTextAction() and hasText("2202")).performScrollTo().performTextReplacement("3422")
            compose.onNodeWithText("WebSocket").performScrollTo().performClick()
            compose.onNodeWithText("SSH").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction() and hasText("3422"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            compose.onNodeWithText("3422").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Claude").performScrollTo().performClick()
            compose.onNodeWithText("3422").assertDoesNotExist()
            compose.onNodeWithText("Codex").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction() and hasText("3422"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            compose.onNodeWithText("3422").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("仅保存").performClick()
            compose.runOnIdle { check(saved == draft.copy(sshPort = 3422)) }
        }
    }

    @Test fun computerQrDecodesAndRequiresOneConfirmation() {
        val ticket = "b".repeat(64)
        val pin = "a".repeat(64)
        val payload = """{"kind":"purrcat-pair-v1","pairId":"pc1","name":"测试电脑","address":"192.168.1.9","port":29842,"ticket":"$ticket","tlsFingerprint":"$pin"}"""
        val bitmap = checkNotNull(QrCodeUtils.encodeToImageBitmap(payload, 720)).asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val y = ByteArray(pixels.size) { pixels[it].toByte() }
        check(QrCodeUtils.decodeYuvLuminance(y, bitmap.width, bitmap.height) == payload)
        val code = checkNotNull(ComputerPairingCode.parseOrNull(checkNotNull(QrCodeUtils.decodeBitmap(bitmap))))
        val wait = kotlinx.coroutines.CompletableDeferred<String>()
        var attempts = 0
        var result = ""
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        ComputerPairingDialog(code, {
                            attempts++
                            check(it.request().getString("pairId") == "pc1")
                            wait.await()
                        }, { result = it }, { error("unexpected rescan") }, { error("unexpected close") })
                    }
                }
            }
            compose.onNodeWithText("测试电脑", substring = true).assertIsDisplayed()
            compose.onNodeWithText("192.168.1.9:29842", substring = true).assertIsDisplayed()
            compose.onNodeWithText(ticket, substring = true).assertDoesNotExist()
            compose.onNodeWithText(pin, substring = true).assertDoesNotExist()
            check(attempts == 0)
            capture("qr-connect", compose.onNode(isDialog()))
            compose.onNodeWithText("连接").performClick()
            compose.onNodeWithText("验证中…").assertIsNotEnabled()
            wait.complete("pc1")
            compose.waitUntil(3000) { result == "pc1" }
            check(attempts == 1)
        }
    }

    @Test fun computerQrFailureRequiresRescanAndNeverReplays() {
        val code = checkNotNull(ComputerPairingCode.parseOrNull(
            """{"kind":"purrcat-pair-v1","pairId":"usb","address":"127.0.0.1","port":29840,"ticket":"${"1".repeat(64)}","tlsFingerprint":""}"""))
        var attempts = 0
        var rescan = false
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        ComputerPairingDialog(code, { attempts++; error("二维码已失效") }, { error("unexpected save") },
                            { rescan = true }, {})
                    }
                }
            }
            compose.onNodeWithText("连接").performClick()
            compose.onNodeWithText("二维码已失效", substring = true).assertIsDisplayed()
            compose.onNodeWithText("重新扫码").performClick()
            compose.runOnIdle { check(rescan && attempts == 1) }
        }
    }

    private fun maskedInput() = compose.onNode(hasSetTextAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))

    @Test fun manualPcTokenExtractsOnlySecretAndKeepsDestination() {
        val app = inst.targetContext.applicationContext as com.galiais.agent.GaliaisApplication
        val draft = PcHostDraft(name = "已选电脑", transport = "lan", address = "192.0.2.15", port = 29901,
            pairId = "local-pair", permissionLevel = "observe")
        val token = "aB1d".repeat(16)
        var saved: PcHostDraft? = null
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        PcHostEditorSheet(app, null, draft, emptyList(), {}) { input, editing ->
                            check(!editing)
                            saved = input
                        }
                    }
                }
            }
            val field = maskedInput()
            field.performScrollTo().performTextReplacement(
                """{"transport":"relay","pairId":"other","permissionLevel":"admin","token":"$token","relaySecret":"secret"}""")
            compose.waitForIdle()
            capture("manual-field", field)
            compose.onNodeWithText("64 / 64 位 · 格式正确").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("显示").performScrollTo().performClick()
            compose.onNodeWithText(token.chunked(8).joinToString(" ")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("隐藏").performScrollTo().assertIsDisplayed()
            capture("manual-check", compose.onNode(isDialog()))
            compose.onNodeWithText("隐藏").performClick()
            maskedInput().assertExists()
            compose.onNodeWithText("保存").performClick()
            compose.runOnIdle {
                val result = checkNotNull(saved)
                check(result.token == token) { "The token field submitted the whole pairing payload" }
                check(result == draft.copy(token = token))
            }
        }
    }

    @Test fun editingPcTokenRecoversFromBadPasteAndKeepsSavedSecretWhenCleared() {
        val app = inst.targetContext.applicationContext as com.galiais.agent.GaliaisApplication
        val host = PcHostInfo(id = "known", name = "工作站", hasToken = true, transport = "lan", address = "192.0.2.8")
        var saved: PcHostDraft? = null
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                            PcHostEditorSheet(app, host, sshAliases = emptyList(), onDismiss = {}) { draft, editing ->
                                check(editing)
                                saved = draft
                            }
                        }
                    }
                }
            }
            val field = maskedInput()
            field.performScrollTo().performTextReplacement("f".repeat(32))
            compose.onNodeWithText("32 / 64 位 · 请核对是否误填了配对 ID").performScrollTo().assertIsDisplayed()
            field.performTextReplacement("""{"token":null}""")
            compose.onNodeWithText("保存").assertIsNotEnabled()
            compose.onNodeWithText("配对 JSON 需要非空的文本令牌（token）").performScrollTo().assertIsDisplayed()
            field.performTextReplacement("Token: " + "A02f".repeat(16))
            compose.onNodeWithText("64 / 64 位 · 格式正确").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("清空").performScrollTo().assertIsDisplayed()
            capture("manual-edit", compose.onNode(isDialog()))
            compose.onNodeWithText("清空").performClick()
            compose.onNodeWithText("保存").assertIsEnabled().performClick()
            compose.runOnIdle {
                val request = checkNotNull(saved).toRpcParams("update")
                check(request.getString("id") == host.id && !request.has("token"))
            }
        }
    }

    @Test fun pcPasteSheetSupportsBothTokenAndJsonAfterBadInput() {
        IsolatedTestDisplay().use { display ->
            for (json in listOf(false, true)) {
                var parsed: PcHostDraft? = null
                var dismissed = false
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = json) {
                            PcPastePairSheet(onDismiss = { dismissed = true }, onParsed = { parsed = it })
                        }
                    }
                }
                val field = maskedInput()
                field.performTextReplacement("""{"token":"private-test", broken}""")
                compose.onNodeWithText("下一步").performClick()
                compose.onNodeWithText("无法解析配对信息，请只复制一份完整的配对 JSON").assertIsDisplayed()
                compose.onNodeWithText("private-test", substring = true).assertDoesNotExist()
                check(!dismissed && parsed == null)
                val content = if (json) """{"token":"Ab-c","transport":"lan","address":"192.0.2.9","port":5678}""" else "配对令牌：Ab-c"
                field.performTextReplacement(content)
                compose.onNodeWithText("下一步").performClick()
                compose.runOnIdle {
                    val draft = checkNotNull(parsed)
                    check(dismissed && draft.token == "Ab-c")
                    if (json) check(draft.transport == "lan" && draft.address == "192.0.2.9" && draft.port == 5678)
                    else check(draft.transport == "usb" && draft.id.isBlank())
                }
            }
        }
    }

    @Test fun pcPairingKeepsOriginalSshDetailsAfterRejectedSave() {
        val draft = PcHostDraft.parsePairingJson("""{"id":"desk","name":"测试电脑","transport":"ssh","sshAlias":"desk","sshPort":2202,"broadcast":"10.1.2.255","token":"fixture"}""")
        val saving = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = inst.targetContext.applicationContext as com.galiais.agent.GaliaisApplication
        var attempts = 0
        var dismissed = false
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        PcHostEditorSheet(app, null, draft, emptyList(), { dismissed = true }) { input, editing ->
                            check(!editing && input.sshPort == 2202 && input.broadcast == "10.1.2.255")
                            check(input.token == "fixture" && input.toRpcParams().getBoolean("createOnly"))
                            if (++attempts == 1) {
                                saving.await()
                                error("主机 ID 已存在")
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText("保存").performClick()
            compose.onNodeWithText("保存中").assertIsNotEnabled()
            compose.onNodeWithText("2202").assertIsNotEnabled()
            saving.complete(Unit)
            compose.onNodeWithText("主机 ID 已存在").assertIsDisplayed()
            check(!dismissed)
            compose.onNodeWithText("2202").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("保存").performClick()
            compose.runOnIdle { check(dismissed && attempts == 2) }
        }
    }

    @Test fun desktopSessionsEnterFromHomeAndActiveConnectionWithoutLocalAgents() {
        val targets = listOf(RemoteEndpointKind.CODEX_WS, RemoteEndpointKind.CLAUDE_CCR, RemoteEndpointKind.ANTIGRAVITY_SSH)
            .map { RemoteEndpointConfig(it.id, it.engine, it, "PC-${it.engine}") }
        var selected = ""
        IsolatedTestDisplay(densityDpi = 520).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            DesktopSessionTargets(targets) { selected = it.id }
                            SavedEndpointCard(targets.first(), true, true, null, "", null, {}, {}, {}, null, {},
                                onOpenSessions = { selected = "active" })
                            SavedEndpointCard(targets.last(), false, true, null, "", null, {}, {}, {}, null, {},
                                onOpenSessions = { error("inactive") })
                        }
                    }
                }
            }
            for (target in targets) {
                compose.onAllNodesWithText(target.name)[0].performScrollTo().performClick()
                compose.runOnIdle { check(selected == target.id) }
            }
            compose.onNodeWithText("打开会话").performScrollTo().performClick()
            compose.runOnIdle { check(selected == "active") }
        }
    }

    @Test fun discoveryReachesSeventhDesktopAndIdentifiesSavedAction() {
        val items = (1..7).map { n ->
            DiscoveredDesktopItem("pc-$n", "codex", "codex_ws", "工作站 $n", status = "online", connectable = true)
        }
        val profile = RemoteEndpointConfig(id = "ws", engine = "codex", kind = RemoteEndpointKind.CODEX_WS,
            name = "开发机", url = "ws://pc.example/desktop?channel=hidden")
        var connected = ""
        IsolatedTestDisplay(densityDpi = 520).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            SavedEndpointCard(profile, true, true, "ws", "切换", null, {}, {}, {}, null, {})
                            EngineDiscoveryRow("codex", "Codex", EngineKind.CODEX,
                                EngineDiscoveryState("codex", loggedIn = true, items = items),
                                null, true, null, false, null, {}, { connected = it.id }, {}, {})
                        }
                    }
                }
            }
            compose.onNodeWithText("切换中").assertIsNotEnabled()
            compose.onNodeWithText("测试连接").assertIsNotEnabled()
            compose.onNodeWithText("hidden", substring = true).assertDoesNotExist()
            compose.onNodeWithText("工作站 7").assertDoesNotExist()
            capture("list", compose.onRoot())
            compose.onNodeWithText("显示更多", substring = true).performScrollTo().performClick()
            compose.onNodeWithText("工作站 7").performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("连接")[6].performScrollTo().performClick()
            compose.runOnIdle { check(connected == "pc-7") }
        }
    }
}
