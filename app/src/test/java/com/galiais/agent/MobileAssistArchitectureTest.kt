package com.galiais.agent

import com.galiais.agent.engine.BUILTIN_PROTOCOL_CATALOG
import com.galiais.agent.engine.CustomProtocolSpec
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.decodeCustomProtocolsJson
import com.galiais.agent.engine.encodeCustomProtocolsJson
import com.galiais.agent.engine.exportProvidersBundleJson
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.MobileInputGuard
import com.galiais.agent.engine.mobile.MobileUiTreePruner
import com.galiais.agent.engine.mobile.UiTreeNode
import com.galiais.agent.engine.parseCustomProtocolsFromBundleJson
import com.galiais.agent.engine.parseProvidersBundleJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileAssistArchitectureTest {

    @Test
    fun uiPrunerAppliesAllPassesAndDetectsPrivateContext() {
        val longUrl = "https://example.com/very/deep/nested/path/with/many/segments/and?token=abcdef1234567890&foo=bar"
        val raw = listOf(
            UiTreeNode(index = 0, className = "android.widget.FrameLayout", left = 0, top = 0, right = 0, bottom = 0),
            UiTreeNode(index = 1, className = "android.view.View", enabled = false, left = 0, top = 10, right = 100, bottom = 50),
            UiTreeNode(index = 2, text = "提交中", className = "android.widget.Button", clickable = true, enabled = false, left = 40, top = 200, right = 300, bottom = 280),
            UiTreeNode(index = 3, text = "开启飞行模式", className = "android.widget.TextView", left = 40, top = 400, right = 420, bottom = 460),
            UiTreeNode(index = 4, className = "android.widget.Switch", clickable = true, checked = true, left = 900, top = 400, right = 1020, bottom = 460),
            UiTreeNode(index = 5, className = "android.widget.LinearLayout", clickable = true, left = 40, top = 600, right = 500, bottom = 700),
            UiTreeNode(index = 6, text = "WLAN 设置", className = "android.widget.TextView", left = 42, top = 602, right = 498, bottom = 698),
            UiTreeNode(index = 7, text = "分隔符", className = "android.widget.TextView", left = 40, top = 740, right = 200, bottom = 780),
            UiTreeNode(index = 8, text = "分隔符", className = "android.widget.TextView", left = 40, top = 790, right = 200, bottom = 830),
            UiTreeNode(index = 9, text = "链接", className = "android.widget.TextView", left = 40, top = 900, right = 120, bottom = 950),
            UiTreeNode(index = 10, text = longUrl, className = "android.widget.TextView", left = 132, top = 902, right = 980, bottom = 948),
            UiTreeNode(index = 11, hintText = "输入密码", className = "android.widget.EditText", editable = true, focused = true, isPassword = true, left = 40, top = 1100, right = 1000, bottom = 1200),
        )

        val result = MobileUiTreePruner.prune(raw, "com.android.chrome")
        assertTrue("Expected pruned count > 0", result.prunedCount > 0)
        assertTrue("Labeled disabled button kept", result.nodes.any { it.text == "提交中" && !it.enabled })
        assertTrue("Switch inherited adjacent label", result.nodes.any { it.className.endsWith("Switch") && it.contentDesc.contains("飞行模式") })
        assertTrue("Overlapping clickable container merged text", result.nodes.any { it.clickable && it.text == "WLAN 设置" })
        assertEquals("Consecutive duplicate static text collapsed", 1, result.nodes.count { it.text == "分隔符" })
        assertTrue("Long URL shortened", result.nodes.none { it.text.contains("token=abcdef") })
        assertEquals(1, result.passwordNodesDetected)
        assertTrue(result.privateContextDetected)
        assertNotNull(result.focusedSummary)
        assertTrue(result.focusedSummary!!.optBoolean("isPassword"))
    }

    @Test
    fun uiPrunerDetectsIncognitoBrowserScreens() {
        val incognitoNodes = listOf(
            UiTreeNode(index = 1, text = "You've gone Incognito", left = 40, top = 200, right = 800, bottom = 280),
        )
        assertNotNull(MobileUiTreePruner.detectPrivateScreen("com.android.chrome", incognitoNodes))
        assertNull(MobileUiTreePruner.detectPrivateScreen("com.android.settings", listOf(UiTreeNode(index = 1, text = "WLAN", left = 0, top = 0, right = 100, bottom = 50))))
    }

    @Test
    fun inputGuardSuppressesSelfInjectionAndNacksRealUserTouch() {
        MobileInputGuard.resetForTest()
        val rev1 = MobileInputGuard.markObservation("com.android.settings", nowMs = 1_000L)
        assertTrue(MobileInputGuard.checkFreshness(rev1).fresh)

        MobileInputGuard.beginInjecting()
        assertFalse(MobileInputGuard.recordPhysicalUserEvent(MobileInputGuard.Scope.POINTER, "com.android.settings", nowMs = 1_050L))
        MobileInputGuard.endInjecting(settleEchoMs = 300L, nowMs = 1_100L)
        assertFalse(MobileInputGuard.recordPhysicalUserEvent(MobileInputGuard.Scope.POINTER, "com.android.settings", nowMs = 1_250L))
        assertTrue(MobileInputGuard.checkFreshness(rev1).fresh)

        assertTrue(MobileInputGuard.recordPhysicalUserEvent(MobileInputGuard.Scope.POINTER, "com.android.settings", nowMs = 1_500L))
        val check = MobileInputGuard.checkFreshness(rev1)
        assertTrue(check.nacked)
        assertFalse(check.fresh)
        assertEquals("pointer", check.lastUserEventScope)

        val rev2 = MobileInputGuard.markObservation("com.android.settings", nowMs = 1_600L)
        assertTrue(rev2 > rev1)
        assertTrue(MobileInputGuard.checkFreshness(rev2).fresh)
        assertTrue(MobileInputGuard.checkFreshness(rev1).nacked)
    }

    @Test
    fun mobileUseConfigEnhancementTogglesRoundTrip() {
        val defaults = MobileUseConfig()
        assertTrue(defaults.pruneUiTree)
        assertTrue(defaults.pauseOnUserTouch)
        assertTrue(defaults.showActionOverlay)

        val custom = MobileUseConfig(
            pruneUiTree = false,
            pauseOnUserTouch = true,
            showActionOverlay = false,
        ).validated()
        val roundTripped = MobileUseConfig.fromJson(custom.toJson().toString())
        assertEquals(custom.pruneUiTree, roundTripped.pruneUiTree)
        assertEquals(custom.pauseOnUserTouch, roundTripped.pauseOnUserTouch)
        assertEquals(custom.showActionOverlay, roundTripped.showActionOverlay)

        val legacy = MobileUseConfig.fromJson("""{"enabled":true,"safetyMode":"balanced"}""")
        assertTrue(legacy.pruneUiTree)
        assertTrue(legacy.pauseOnUserTouch)
        assertTrue(legacy.showActionOverlay)
    }

    @Test
    fun providerBuiltinCatalogHasOnly4StandardProtocolsAndSupportsUserCustomProtocol() {
        assertEquals(4, ProviderProtocol.entries.size)
        assertEquals(4, BUILTIN_PROTOCOL_CATALOG.size)
        assertTrue(BUILTIN_PROTOCOL_CATALOG.first { it.protocol == ProviderProtocol.OPENAI_CHAT }.endpoints.any { it.second == "/v1/rerank" })

        val custom = CustomProtocolSpec(
            id = "my_custom_rest",
            name = "私有 REST 协议",
            shortLabel = "私有REST",
            baseProtocol = "raw_passthrough",
            endpointPath = "/v1/infer",
            modelsPath = "/v1/models",
            healthPath = "/health",
            customAuthHeader = "X-Api-Token",
            defaultHeaders = mapOf("X-Client" to "PurrCat"),
            extraEndpoints = mapOf("guard" to "/v1/guard", "route" to "/v1/route"),
            requestTemplateJson = """{"temperature":0.1}""",
            responseTextPath = "result.action",
            isDecisionProtocol = true,
        ).validated()
        assertEquals("custom:my_custom_rest", custom.wireId)
        val decoded = decodeCustomProtocolsJson(encodeCustomProtocolsJson(listOf(custom)))
        assertEquals(1, decoded.size)
        assertEquals(custom, decoded.first())

        val provider = CustomProvider(
            id = "p_custom",
            name = "Custom Endpoint",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://api.example.com",
            authMode = ProviderAuthMode.BEARER,
            models = listOf("custom-model-1"),
            customProtocolId = custom.wireId,
            customProtocolEndpoints = mapOf(custom.wireId to "https://api.example.com"),
        )
        assertEquals("custom:my_custom_rest", provider.wireProtocolId)
        val bundle = exportProvidersBundleJson(listOf(provider), emptyList(), listOf(custom))
        val parsedProtos = parseCustomProtocolsFromBundleJson(bundle)
        assertEquals(1, parsedProtos.size)
        assertEquals("my_custom_rest", parsedProtos.first().id)
        val (parsedProviders, _) = parseProvidersBundleJson(bundle)
        assertEquals("custom:my_custom_rest", parsedProviders.first().wireProtocolId)
    }
}
