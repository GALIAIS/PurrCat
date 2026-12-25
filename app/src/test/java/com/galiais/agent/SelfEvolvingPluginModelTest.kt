package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.HostPluginFilter
import com.galiais.agent.engine.HostPluginInfo
import com.galiais.agent.engine.HostPluginReview
import com.galiais.agent.engine.HostPluginSession
import com.galiais.agent.engine.matchesPluginQuery
import com.galiais.agent.engine.pluginOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import com.galiais.agent.engine.HostPluginSduiPayload
import com.galiais.agent.engine.HostPluginSnapshot
import com.galiais.agent.engine.HostPluginSourceSnapshot
import com.galiais.agent.engine.HostPluginSurface
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.PluginSurfaceCache
import com.galiais.agent.engine.PluginSurfaceViewMemory
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.compileSduiNodes
import com.galiais.agent.engine.resolveToolboxPluginApps
import com.galiais.agent.ui.PluginReviewGate
import com.galiais.agent.ui.PluginReviewHost
import com.galiais.agent.ui.PluginSurfaceState
import com.galiais.agent.ui.pluginSurfaceKey
import com.galiais.agent.ui.sduiNodeKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfEvolvingPluginModelTest {

    @Test
    fun `parses self-evolving plugin snapshot fields accurately`() {
        val raw = JSONObject()
            .put("generationId", "gen-5-abcd1234")
            .put("generationSeq", 5)
            .put("safeMode", false)
            .put("hasLastKnownGood", true)
            .put("agentControlAvailable", true)
            .put("pluginsRoot", "/home/agent/.galiais/plugins")
            .put("hostDescriptor", JSONObject().put("executionTier", "trusted-in-process"))
            .put(
                "composerActions",
                JSONArray().put(
                    JSONObject()
                        .put("pluginId", "galiais.builtin.workspace-inspector")
                        .put("id", "workspace-inspect")
                        .put("label", "工作区体检看板")
                        .put("description", "打开插件看板")
                        .put("panelId", "overview"),
                ),
            )
            .put(
                "plugins",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "galiais.core.agent-runtime")
                            .put("name", "Agent 运行时内核")
                            .put("version", "1.0.0")
                            .put("kind", "core")
                            .put("status", "active")
                            .put("enabled", true),
                    )
                    .put(
                        JSONObject()
                            .put("id", "galiais.builtin.workspace-inspector")
                            .put("name", "工作区体检（Agent 升级版）")
                            .put("version", "2.0.0")
                            .put("kind", "local")
                            .put("overriddenBuiltin", true)
                            .put("snapshotCount", 3)
                            .put("status", "active")
                            .put("enabled", true)
                            .put(
                                "composerActions",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "workspace-inspect")
                                        .put("label", "工作区体检看板")
                                        .put("panelId", "overview"),
                                ),
                            ),
                    ),
            )

        val snap = HostPluginSnapshot.fromJson(raw)
        assertTrue(snap.agentControlAvailable)
        assertEquals(5, snap.generationSeq)
        assertEquals(1, snap.corePlugins.size)
        assertEquals(1, snap.extensionPlugins.size)
        assertEquals(1, snap.composerActions.size)
        assertEquals("overview", snap.composerActions[0].panelId)
        assertNull(snap.composerActions[0].command)

        val ext = snap.extensionPlugins.first()
        assertTrue(ext.overriddenBuiltin)
        assertEquals(3, ext.snapshotCount)
        assertFalse(ext.isRemovable) // 已覆写的内置插件走“恢复原版”，不走“卸载”
        assertEquals("galiais.builtin.workspace-inspector", ext.composerActions.first().pluginId)
    }

    @Test
    fun `parses source snapshot entry accurately`() {
        val snap = HostPluginSourceSnapshot.fromJson(
            JSONObject()
                .put("id", "1764044000000-ab12cd")
                .put("pluginId", "local.evolve.demo")
                .put("version", "0.2.0")
                .put("createdAt", 1764044000000L)
                .put("note", "升级前自动快照")
                .put("fileCount", 3),
        )
        assertEquals("1764044000000-ab12cd", snap.id)
        assertEquals("local.evolve.demo", snap.pluginId)
        assertEquals("0.2.0", snap.version)
        assertEquals(1764044000000L, snap.createdAt)
        assertEquals("升级前自动快照", snap.note)
        assertEquals(3, snap.fileCount)
    }

    @Test
    fun `parses Phase 4 worker tier, SDUI surfaces, slots, translators, and studio overrides`() {
        val raw = JSONObject()
            .put("generationId", "gen-9-beefcafe")
            .put("generationSeq", 9)
            .put("agentControlAvailable", true)
            .put("studioOverrides", JSONArray().put("artifact-renderer.js"))
            .put(
                "drivers",
                JSONArray().put(
                    JSONObject()
                        .put("id", "local-echo-agent")
                        .put("name", "回声引擎")
                        .put("protocol", "plugin-driver")
                        .put("executable", true)
                        .put("pluginId", "local.worker.suite"),
                ),
            )
            .put(
                "plugins",
                JSONArray().put(
                    JSONObject()
                        .put("id", "local.worker.suite")
                        .put("name", "线程隔离套件")
                        .put("version", "1.0.0")
                        .put("kind", "local")
                        .put("executionTier", "worker-isolated")
                        .put("status", "active")
                        .put("enabled", true)
                        .put("surfaces", JSONArray().put(JSONObject().put("id", "worker-home").put("title", "原生页")))
                        .put("uiSlots", JSONArray().put(JSONObject().put("id", "top-pill").put("slot", "chat.topbar").put("badge", "Worker").put("surfaceId", "worker-home")))
                        .put("translators", JSONArray().put(JSONObject().put("id", "custom-wire").put("name", "自定义协议"))),
                ),
            )

        val snap = HostPluginSnapshot.fromJson(raw)
        assertEquals(listOf("artifact-renderer.js"), snap.studioOverrides)
        assertTrue(snap.drivers.first().executable)
        val p = snap.extensionPlugins.first()
        assertTrue(p.isWorkerIsolated)
        assertEquals("原生页", p.surfaces.first().title)
        assertEquals("chat.topbar", p.uiSlots.first().slot)
        assertEquals("custom-wire", p.translators.first().id)

        val sdui = HostPluginSduiPayload.fromJson(
            JSONObject()
                .put("pluginId", "local.worker.suite")
                .put("surfaceId", "worker-home")
                .put("title", "原生页")
                .put("nodes", JSONArray().put(JSONObject().put("type", "metric").put("label", "模式").put("value", "Worker"))),
        )
        assertFalse(sdui.hidden)
        assertEquals(1, sdui.nodes.size)
        assertEquals("metric", sdui.nodes.first().optString("type"))
    }

    @Test
    fun `round-trips CustomProvider plugin wire protocol accurately`() {
        val original = CustomProvider(
            id = "p_plug_1",
            name = "插件协议上游",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://example.com/api",
            authMode = ProviderAuthMode.BEARER,
            customProtocolId = "plugin:custom-wire",
            models = listOf("custom-m1"),
        )
        assertEquals("plugin:custom-wire", original.wireProtocolId)
        assertEquals("插件:custom-wire", original.displayTypeBadge())
        assertEquals("插件:custom-wire", original.supportedProtocolsSummary())

        val json = original.toGatewayJson("sk-test")
        assertEquals("plugin:custom-wire", json.getString("protocol"))
        assertEquals("plugin:custom-wire", json.getString("customProtocolId"))

        val parsed = CustomProvider.fromJson(json, hasApiKey = true)
        assertEquals("plugin:custom-wire", parsed.customProtocolId)
        assertEquals("plugin:custom-wire", parsed.wireProtocolId)
        assertEquals("插件:custom-wire", parsed.displayTypeBadge())
    }

    @Test
    fun `parses global overlay placement metadata and route matching`() {
        val slot = HostPluginUiSlot.fromJson(
            JSONObject()
                .put("pluginId", "local.overlay.kit")
                .put("id", "orb-1")
                .put("slot", "global.overlay")
                .put("label", "悬浮助手")
                .put("badge", "ORB")
                .put("surfaceId", "dash")
                .put("routes", JSONArray().put("home").put("chat"))
                .put("alignment", "bottomStart")
                .put("offsetX", 16)
                .put("offsetY", -110)
                .put("draggable", true)
                .put("displayMode", "fab"),
        )
        assertEquals("global.overlay", slot.slot)
        assertEquals("bottomStart", slot.alignment)
        assertEquals(16, slot.offsetX)
        assertEquals(-110, slot.offsetY)
        assertTrue(slot.draggable)
        assertEquals("fab", slot.displayMode)
        assertTrue(slot.matchesRoute("home"))
        assertTrue(slot.matchesRoute("chat"))
        assertFalse(slot.matchesRoute("files"))

        val wildcardSlot = slot.copy(routes = emptyList())
        assertTrue(wildcardSlot.matchesRoute("files"))
        assertTrue(wildcardSlot.matchesRoute("terminal"))
    }
    @Test fun importUsesOnlyReviewedFilesAndChosenSupportedPermissions() {
        val raw = """{"payload":{
            "manifest":{"id":"local.review","name":"插件","version":"2.0.0","entrypoint":"lib/main.mjs",
                "capabilities":{"required":["rpc"],"optional":["commands","workspace.write","services.consume"]}},
            "files":{"lib/main.mjs":"export function activate() {}"},
            "grantedCapabilities":["workspace.write"],"expectedGenerationId":"wrong"}}"""
        val bundle = HostPluginReview.parseBundle(raw)
        assertEquals(setOf("manifest", "files"), bundle.keys().asSequence().toSet())
        val response = JSONObject("""{"expectedGenerationId":"g2","fileCount":1,"unsupportedCapabilities":["services.consume"],
            "previous":{"version":"1.0.0","enabled":false,"configuredCapabilities":["commands","old","services.consume"]}}""")
            .put("manifest", bundle.getJSONObject("manifest"))
            .put("reviewToken", "a".repeat(64)).put("signed", false).put("trusted", false)
            .put("fingerprint", "").put("sourceId", "")
        val review = HostPluginReview.fromPreview(bundle, response)
        assertEquals("1.0.0", review.previousVersion)
        assertFalse(review.enabled)
        assertEquals(setOf("commands"), review.initialSelection)
        assertEquals("lib/main.mjs", review.manifest.entrypoint)
        assertTrue(runCatching {
            HostPluginReview.fromPreview(bundle, response.put("manifest", JSONObject().put("id", "other")))
        }.isFailure)
        bundle.getJSONObject("files").put("lib/main.mjs", "changed")
        val install = review.installation(setOf("old", "services.consume", "workspace.write"))
        assertEquals("g2", install.getString("expectedGenerationId"))
        assertEquals("export function activate() {}", install.getJSONObject("files").getString("lib/main.mjs"))
        assertEquals("""["rpc","workspace.write"]""", install.getJSONArray("grantedCapabilities").toString())
        assertEquals("""["rpc"]""", review.installation(emptySet()).getJSONArray("grantedCapabilities").toString())
        assertTrue(runCatching { HostPluginReview.parseBundle("""{"manifest":{},"files":{"a":123}}""") }.isFailure)
    }

    @Test fun signedPluginReviewsRequireMatchingPublisherAndVersion() {
        val raw = """{"files":{},"manifest":{"capabilities":{"optional":["commands"]},"id":"signed.sample","kind":"community","name":"签名样本","version":"1.0.0"},"signature":{"algorithm":"Ed25519","publicKey":"MCowBQYDK2VwAyEAXebbxyUTqGw9Ef8EevZTfc5FEHdtNHNfnJmKHC6oJ7E=","value":"aBARey8XPJQwzoCmrqH94T3kQulq8fmJX6IQcU4lgz818cb5AnSrfRpl6glAhCyohUPkz7d8oXrSPilHvM0yBw=="}}"""
        val signed = HostPluginReview.parseBundle(JSONObject().put("payload", JSONObject(raw)).toString())
        val signature = signed.getJSONObject("signature")
        val fingerprint = "219695e559b9062696f6d7ad81ac777c41f770ffc1b171d7f151cf40b40f046d"
        val token = "a".repeat(64)
        val source = "signed.sample"
        val local = JSONObject(raw).apply { remove("signature") }
        val misplaced = JSONObject().put("signature", signature).put("payload", local)
        assertTrue(runCatching { HostPluginReview.parseBundle(misplaced.toString()) }.isFailure)
        assertTrue(runCatching { HostPluginReview.parseBundle(JSONObject(raw).put("signature", false).toString()) }.isFailure)
        fun response() = JSONObject().put("manifest", JSONObject(raw).getJSONObject("manifest"))
            .put("expectedGenerationId", "g1").put("fileCount", 0).put("reviewToken", token)
            .put("signed", true).put("trusted", true).put("sourceId", source).put("fingerprint", fingerprint)
        fun rejected(request: JSONObject, result: JSONObject) {
            assertTrue(runCatching { HostPluginReview.fromPreview(request, result) }.isFailure)
        }
        val untrusted = response().put("trusted", false).put("sourceId", "")
        val approval = HostPluginReview.fromPreview(signed, untrusted)
        assertTrue(approval.needsTrust)
        assertTrue(runCatching { approval.installation(emptySet()) }.isFailure)
        assertEquals(signature.getString("value"),
            approval.subscription().getJSONObject("catalog").getJSONObject("signature").getString("value"))
        for (broken in listOf(
            response().put("signed", false), response().put("signed", "true"), response().put("trusted", "true"),
            response().put("trusted", false), response().put("sourceId", ""), response().put("fingerprint", "bad"),
            response().put("fingerprint", "d".repeat(64)),
            response().put("reviewToken", "A".repeat(64)), response().put("reviewToken", ""),
            response().apply { getJSONObject("manifest").put("version", "2.0.0") },
        )) rejected(signed, broken)
        rejected(local, response())
        val market = JSONObject().put("pluginId", source).put("version", "1.0.0").put("sourceId", source)
        rejected(market, untrusted)
        rejected(market, response().put("sourceId", "other"))
        rejected(market, response().apply { getJSONObject("manifest").put("version", "2.0.0") })
        val blocked = HostPluginReview.fromPreview(market, response().put("blockedReason", "缺少依赖"))
        assertTrue(runCatching { blocked.installation(emptySet()) }.isFailure)
        val release = HostPluginReview.fromPreview(market, response().put("downgrade", true))
        market.put("version", "other")
        val install = release.installation(setOf("commands", "rpc"))
        assertEquals("1.0.0", install.getString("version"))
        assertEquals(source, install.getString("sourceId"))
        assertEquals(token, install.getString("reviewToken"))
        assertEquals("""["commands"]""", install.getJSONArray("grantedCapabilities").toString())
    }

    @Test fun pluginReviewUsesCurrentEnvironmentAndRejectsDuplicateSubmission() {
        val original = PluginReviewHost("root/one", "g1")
        var live = original
        val gate = PluginReviewGate { live }
        assertTrue(gate.begin(original))
        gate.verify(original)
        assertFalse(gate.begin(original))
        for (other in listOf(original.copy(environment = "root/two"), original.copy(environment = "proot/one"),
            original.copy(generation = "g2"), original.copy(ready = false), original.copy(generation = ""))) {
            live = other
            assertTrue(runCatching { gate.verify(original) }.isFailure)
        }
        gate.finish()
        live = original.copy(environment = "root/two")
        assertFalse(gate.begin(live))
        live = original.copy(generation = "g2")
        assertFalse(gate.begin(original))
        assertTrue(gate.begin(live))
        val manifest = JSONObject().put("id", "local.demo").put("version", "1.0.0")
        val review = HostPluginReview.fromPreview(JSONObject().put("manifest", manifest),
            JSONObject().put("manifest", manifest).put("expectedGenerationId", "g1").put("fileCount", 0)
                .put("reviewToken", "b".repeat(64)).put("signed", false).put("trusted", false)
                .put("fingerprint", "").put("sourceId", ""))
        assertTrue(runCatching { gate.verify(live, review) }.isFailure)
        gate.finish()
        assertTrue(gate.begin(live))
    }

    @Test fun pluginControlsReflectConfiguredGrantsEntryAndActualStatus() {
        val raw = JSONObject("""{"id":"local.demo","name":"样本","status":"failed","error":"激活异常",
            "grantedCapabilities":["rpc"],"capabilities":{"optional":["workspace.write"]},"commands":[{"name":"Inspect"}]}""")
        val info = HostPluginInfo.fromJson(raw)
        assertEquals(listOf("rpc"), info.configuredCapabilities)
        for (entry in listOf("", "../main.mjs", "src/../main.mjs", "/main.mjs")) {
            assertNull(HostPluginInfo.fromJson(raw.put("entrypoint", entry)).entrypoint)
        }
        assertEquals("状态不可读", HostPluginSnapshot.fromJson(JSONObject().put("stateError", "状态不可读")).stateError)
        assertNull(HostPluginSnapshot.fromJson(JSONObject().put("stateError", JSONObject.NULL)).stateError)
        assertTrue(HostPluginFilter.ISSUES.includes(info))
        assertFalse(HostPluginFilter.ACTIVE.includes(info))
        assertTrue(HostPluginFilter.PAUSED.includes(info.copy(status = "safe_mode_skipped")))
        assertTrue(info.matchesPluginQuery("/inspect"))
        assertTrue(info.matchesPluginQuery("workspace.write"))
        assertFalse(info.matchesPluginQuery("no-match"))
        val snapshot = HostPluginSnapshot(plugins = listOf(info))
        assertEquals("样本 · 激活异常", snapshot.pluginOutcome(info.id, "已启用"))
        assertTrue(runCatching { snapshot.pluginOutcome("missing", "已安装") }.isFailure)
    }

    @Test fun pluginRequestsAreOrderedAndDisconnectedResultsAreDiscarded() = runBlocking {
        var env = "a"
        val host = HostPluginSession { env }
        fun response(id: String) = JSONObject().put("generationId", id).put("plugins", JSONArray())
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val slow = async(start = CoroutineStart.UNDISPATCHED) {
            host.update { calls += "list"; gate.await(); response("first") }
        }
        val change = async(start = CoroutineStart.UNDISPATCHED) {
            host.update { calls += "toggle"; response("second") }
        }
        assertEquals(listOf("list"), calls)
        gate.complete(Unit)
        slow.await()
        change.await()
        assertEquals(listOf("list", "toggle"), calls)
        assertEquals("second", host.state.value.generationId)
        val disconnect = CompletableDeferred<Unit>()
        val stale = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { host.update { disconnect.await(); response("stale") } }
        }
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { host.update { calls += "stale"; response("stale") } }
        }
        host.disconnected()
        disconnect.complete(Unit)
        assertTrue(stale.await().isFailure)
        assertTrue(queued.await().isFailure)
        assertFalse("stale" in calls)
        assertEquals("", host.state.value.generationId)
        assertTrue(runCatching { host.update { env = "b"; response("wrong-env") } }.isFailure)
        assertTrue(runCatching { host.update { JSONObject().put("generationId", "invalid") } }.isFailure)
        host.update { response("new") }
        assertEquals("new", host.state.value.generationId)
    }

    @Test
    fun `parses SDUI refreshIntervalMs clamping and structural content equality`() {
        fun sampleJson(value: String, refresh: Int) = JSONObject()
            .put("pluginId", "galiais.plugin.system-one-monitor")
            .put("surfaceId", "monitor")
            .put("title", "System One")
            .put("subtitle", "live")
            .put("refreshIntervalMs", refresh)
            .put(
                "nodes",
                JSONArray().put(
                    JSONObject().put("id", "kpi-1").put("type", "metric").put("label", "GPU").put("value", value),
                ),
            )

        val a = HostPluginSduiPayload.fromJson(sampleJson("99%", 2000))
        val aDup = HostPluginSduiPayload.fromJson(sampleJson("99%", 2000))
        val b = HostPluginSduiPayload.fromJson(sampleJson("98%", 2000))
        val tooFast = HostPluginSduiPayload.fromJson(sampleJson("99%", 200))
        val tooSlow = HostPluginSduiPayload.fromJson(sampleJson("99%", 300_000))
        val disabled = HostPluginSduiPayload.fromJson(sampleJson("99%", 0))

        assertEquals(2000, a.refreshIntervalMs)
        assertEquals(1000, tooFast.refreshIntervalMs)
        assertEquals(60_000, tooSlow.refreshIntervalMs)
        assertEquals(0, disabled.refreshIntervalMs)
        assertTrue(a.hasSameContentAs(aDup))
        assertFalse(a.hasSameContentAs(b))
        assertFalse(a.hasSameContentAs(null))
        assertEquals("kpi-1", sduiNodeKey(a.nodes.first(), 0))
        assertEquals("metric:3", sduiNodeKey(JSONObject().put("type", "metric"), 3))
    }

    @Test
    fun recursiveSduiComposablesDeclareUiComposableToAvoidApplierInferencerStackOverflow() {
        var root = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (java.io.File(root, "app/src/main/java").isDirectory) return@repeat
            root = root.parentFile ?: return@repeat
        }
        val foundation = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/SolFoundationCore.kt").readText(Charsets.UTF_8)
        for (sig in listOf("fun Text(\n    text: String,", "fun Text(\n    text: AnnotatedString,", "fun Surface(\n    modifier: Modifier", "fun Surface(\n    onClick: () -> Unit,", "fun IconButton(")) {
            assertTrue(
                "Expected @UiComposable directly on SolFoundationCore $sig",
                foundation.contains("@Composable\n@UiComposable\n$sig"),
            )
        }
        val primitives = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/UiPrimitives.kt").readText(Charsets.UTF_8)
        assertTrue(primitives.contains("@Composable @UiComposable\nfun CompactActionButton("))
        val solIcon = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/SolIcon.kt").readText(Charsets.UTF_8)
        assertTrue(solIcon.contains("@Composable\n@UiComposable\ninternal fun SolIcon("))
        val components = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/Components.kt").readText(Charsets.UTF_8)
        for (sig in listOf("fun CrispCard(", "fun Hairline(", "fun TagPill(", "fun GaliaisTextField(")) {
            assertTrue(
                "Expected @UiComposable directly on Components $sig",
                components.contains("@Composable @UiComposable\n$sig"),
            )
        }
        val renderer = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/PluginSduiRenderer.kt").readText(Charsets.UTF_8)
        for (sig in listOf("internal fun PluginSduiNode(", "private fun RenderSduiNode(")) {
            assertTrue(
                "Expected @UiComposable directly on $sig",
                renderer.contains("@Composable\n@UiComposable\n$sig"),
            )
        }
        val extended = java.io.File(root, "app/src/main/java/com/galiais/agent/ui/SduiExtendedNodes.kt").readText(Charsets.UTF_8)
        for (sig in listOf(
            "internal fun SduiExtendedNode(",
            "private fun SduiTabsNode(",
            "private fun SduiAccordionNode(",
            "private fun SduiTreeBranch(",
            "private fun SduiGridNode(",
        )) {
            assertTrue(
                "Expected @UiComposable directly on $sig",
                extended.contains("@Composable\n@UiComposable\n$sig"),
            )
        }
        assertTrue(
            "Expected @UiComposable on PluginCompiledSduiNode and PluginSurfaceViewport",
            renderer.contains("@Composable\n@UiComposable\ninternal fun PluginCompiledSduiNode(") &&
                renderer.contains("@Composable\n@UiComposable\ninternal fun PluginSurfaceViewport("),
        )
    }

    @Test
    fun `compiled SDUI nodes intern unchanged subtrees and cache supports instant SWR open`() {
        val raw1 = JSONObject()
            .put("pluginId", "local.monitor")
            .put("surfaceId", "main")
            .put("title", "Monitor")
            .put("subtitle", "step 100")
            .put("revision", "rev-001")
            .put("refreshIntervalMs", 2500)
            .put(
                "nodes",
                JSONArray()
                    .put(JSONObject().put("id", "card-static").put("type", "card").put("title", "Static").put("children", JSONArray().put(JSONObject().put("id", "t1").put("type", "text").put("text", "same"))))
                    .put(JSONObject().put("id", "kpi-live").put("type", "metric").put("label", "Loss").put("value", "0.42")),
            )
        val raw2 = JSONObject()
            .put("pluginId", "local.monitor")
            .put("surfaceId", "main")
            .put("title", "Monitor")
            .put("subtitle", "step 101")
            .put("revision", "rev-002")
            .put("refreshIntervalMs", 2500)
            .put(
                "nodes",
                JSONArray()
                    .put(JSONObject().put("id", "card-static").put("type", "card").put("title", "Static").put("children", JSONArray().put(JSONObject().put("id", "t1").put("type", "text").put("text", "same"))))
                    .put(JSONObject().put("id", "kpi-live").put("type", "metric").put("label", "Loss").put("value", "0.41")),
            )

        val p1 = HostPluginSduiPayload.fromJson(raw1)
        val p2 = HostPluginSduiPayload.fromJson(raw2, previous = p1)
        assertEquals("rev-001", p1.revision)
        assertEquals("rev-002", p2.revision)
        assertFalse(p1.hasSameContentAs(p2))
        assertTrue("Unchanged card subtree must reuse exact reference", p1.compiledNodes[0] === p2.compiledNodes[0])
        assertFalse("Changed metric node must produce new instance", p1.compiledNodes[1] === p2.compiledNodes[1])

        val cache = PluginSurfaceCache()
        cache.put("chroot", "gen-1", "/home/agent/workspace", "local.monitor", "main", p1, nowMs = 1_000L)
        val (exactHit, exactStale) = cache.peekForOpen("chroot", "gen-1", "/home/agent/workspace", "local.monitor", "main")
        assertEquals("rev-001", exactHit?.payload?.revision)
        assertFalse(exactStale)

        // Generation switch still returns previous snapshot as SWR preview (zero blank screen)
        val (swrHit, swrStale) = cache.peekForOpen("chroot", "gen-2", "/home/agent/workspace", "local.monitor", "main")
        assertEquals("rev-001", swrHit?.payload?.revision)
        assertTrue(swrStale)
        assertTrue(cache.isFresh("chroot", "gen-1", "/home/agent/workspace", "local.monitor", "main", ttlMs = 5_000L, nowMs = 4_000L))
        assertFalse(cache.isFresh("chroot", "gen-1", "/home/agent/workspace", "local.monitor", "main", ttlMs = 5_000L, nowMs = 9_000L))

        cache.clearPlugin("local.monitor")
        assertNull(cache.peekLatest("local.monitor", "main"))
    }

    @Test
    fun `toolbox resolves toolbox_app, legacy nav_tab, and surface plugins with pin and recency order`() {
        val pColab = HostPluginInfo(
            id = "galiais.plugin.colab-manager",
            name = "Colab Web",
            version = "5.2.0",
            description = "Colab",
            status = "active",
            enabled = true,
            surfaces = listOf(HostPluginSurface("galiais.plugin.colab-manager", "dashboard", "Colab Web")),
            uiSlots = listOf(HostPluginUiSlot("galiais.plugin.colab-manager", "colab-nav", "nav.tab", label = "Colab", surfaceId = "dashboard")),
        )
        val pMon = HostPluginInfo(
            id = "galiais.plugin.system-one-monitor",
            name = "Hexagon 监控",
            version = "1.0.0",
            description = "Monitor",
            status = "active",
            enabled = true,
            surfaces = listOf(HostPluginSurface("galiais.plugin.system-one-monitor", "monitor", "Hexagon")),
            uiSlots = listOf(HostPluginUiSlot("galiais.plugin.system-one-monitor", "mon-app", "toolbox.app", priority = 10, label = "训练", surfaceId = "monitor")),
        )
        val pProf = HostPluginInfo(
            id = "galiais.plugin.verdict-profiler",
            name = "Verdict 画像",
            version = "1.0.0",
            description = "Profiler",
            status = "active",
            enabled = true,
            surfaces = listOf(HostPluginSurface("galiais.plugin.verdict-profiler", "profiler", "画像")),
        )
        val pDisabled = pProf.copy(id = "local.off", enabled = false, status = "disabled")
        val snap = HostPluginSnapshot(generationId = "gen-1", plugins = listOf(pColab, pMon, pProf, pDisabled))

        val resolved = resolveToolboxPluginApps(
            snapshot = snap,
            pinnedIds = listOf("galiais.plugin.verdict-profiler"),
            recentIds = listOf("galiais.plugin.colab-manager"),
        )
        assertEquals(3, resolved.size)
        assertEquals("galiais.plugin.verdict-profiler", resolved[0].plugin.id)
        assertTrue(resolved[0].pinned)
        assertEquals("galiais.plugin.colab-manager", resolved[1].plugin.id)
        assertEquals("dashboard", resolved[1].primarySurfaceId)
        assertEquals("galiais.plugin.system-one-monitor", resolved[2].plugin.id)
        assertEquals("monitor", resolved[2].primarySurfaceId)

        assertTrue(resolveToolboxPluginApps(snap.copy(safeMode = true)).isEmpty())
    }

    @Test
    fun `compiled SDUI guarantees collision-free keys for duplicate node ids and tab ids`() {
        val nodes = listOf(
            JSONObject().put("id", "x").put("type", "text").put("text", "first"),
            JSONObject().put("id", "x#1").put("type", "text").put("text", "preexisting"),
            JSONObject().put("id", "x").put("type", "text").put("text", "duplicate"),
            JSONObject().put("id", "t").put("type", "tabs").put(
                "tabs",
                JSONArray()
                    .put(JSONObject().put("id", "tab").put("label", "A").put("children", JSONArray()))
                    .put(JSONObject().put("id", "tab#1").put("label", "B").put("children", JSONArray()))
                    .put(JSONObject().put("id", "tab").put("label", "C").put("children", JSONArray())),
            ),
        )
        val compiled = compileSduiNodes(nodes)
        assertEquals(listOf("x", "x#1", "x#2", "t"), compiled.map { it.key })
        assertEquals(listOf("tab", "tab#1", "tab#2"), compiled[3].tabs.map { it.id })
    }

    @Test
    fun `surface cache enforces privacy cachePolicy and touchOrPromote upgrades SWR hits`() {
        val cache = PluginSurfaceCache()
        val memOnly = HostPluginSduiPayload.fromJson(
            JSONObject()
                .put("pluginId", "local.secret")
                .put("surfaceId", "main")
                .put("revision", "rev-mem")
                .put("nodes", JSONArray().put(JSONObject().put("type", "text").put("text", "sensitive"))),
        )
        assertEquals("memory-only", memOnly.cachePolicy)
        val noStore = HostPluginSduiPayload.fromJson(
            JSONObject()
                .put("pluginId", "local.nostore")
                .put("surfaceId", "main")
                .put("revision", "rev-ns")
                .put("cachePolicy", "no-store")
                .put("nodes", JSONArray().put(JSONObject().put("type", "text").put("text", "ephemeral"))),
        )
        assertEquals("no-store", noStore.cachePolicy)
        cache.put("chroot", "gen-1", "/ws", "local.nostore", "main", noStore, nowMs = 1_000L)
        assertNull(cache.peekExact("chroot", "gen-1", "/ws", "local.nostore", "main"))
        assertNull(cache.peekLatest("local.nostore", "main"))

        cache.put("chroot", "gen-1", "/ws", "local.secret", "main", memOnly, nowMs = 1_000L)
        val (swrHit, swrStale) = cache.peekForOpen("chroot", "gen-2", "/ws", "local.secret", "main")
        assertTrue(swrStale)
        assertEquals("rev-mem", swrHit?.payload?.revision)

        // Validating unchanged:true promotes the SWR hit into exactLru for gen-2
        cache.touchOrPromote("chroot", "gen-2", "/ws", "local.secret", "main", memOnly, nowMs = 2_000L)
        val (exactAfterPromote, staleAfterPromote) = cache.peekForOpen("chroot", "gen-2", "/ws", "local.secret", "main")
        assertFalse(staleAfterPromote)
        assertEquals("rev-mem", exactAfterPromote?.payload?.revision)
        assertEquals("gen-2", exactAfterPromote?.generationId)
    }

    @Test
    fun `view memory isolates mode generation cwd and enforces LRU bound`() {
        val mem = PluginSurfaceViewMemory(maxEntries = 3)
        val e1 = mem.forSurface("chroot", "gen-1", "/ws1", "p.a", "s1")
        e1.scrollIndex = 7
        val e2 = mem.forSurface("chroot", "gen-2", "/ws1", "p.a", "s1")
        assertEquals(0, e2.scrollIndex)
        val e3 = mem.forSurface("proot", "gen-1", "/ws1", "p.a", "s1")
        val e4 = mem.forSurface("chroot", "gen-1", "/ws2", "p.b", "s1")
        assertTrue(e1 !== e2 && e2 !== e3 && e3 !== e4)
        // e1 was evicted by LRU maxEntries=3
        val e1Again = mem.forSurface("chroot", "gen-1", "/ws1", "p.a", "s1")
        assertEquals(0, e1Again.scrollIndex)
        mem.clearPlugin("p.b")
        val e4Again = mem.forSurface("chroot", "gen-1", "/ws2", "p.b", "s1")
        assertTrue(e4 !== e4Again)
    }

    @Test
    fun `surface state reconciles rotated and server-reset form keys and discards stale fetch epochs`() {
        val snap = HostPluginSnapshot(
            generationId = "gen-1",
            plugins = listOf(
                HostPluginInfo(
                    id = "local.demo",
                    name = "Demo",
                    version = "1.0.0",
                    description = "",
                    status = "active",
                    enabled = true,
                    surfaces = listOf(HostPluginSurface("local.demo", "main", "Main")),
                ),
            ),
        )
        val owner = snap.pluginSurfaceKey(RuntimeSnapshot("ready", ""), "local.demo", "main", "/ws")
        val viewMem = PluginSurfaceViewMemory().forSurface("chroot", "gen-1", "/ws", "local.demo", "main")

        fun makePayload(rev: String, segKey: String, segVal: String, qVal: String) = HostPluginSduiPayload.fromJson(
            JSONObject()
                .put("pluginId", "local.demo")
                .put("surfaceId", "main")
                .put("revision", rev)
                .put(
                    "nodes",
                    JSONArray()
                        .put(JSONObject().put("id", "seg").put("type", "segmented").put("key", segKey).put("value", segVal))
                        .put(JSONObject().put("id", "q").put("type", "input").put("key", "q").put("value", qVal)),
                ),
        )

        val p1 = makePayload("r1", "nav_tab_0", "overview", "alpha")
        val state = PluginSurfaceState(owner, viewMem, initialPayload = p1)
        state.form["nav_tab_0"] = "gpus"
        state.form["q"] = "draft-edit"
        state.form["custom_set_only"] = "keep-me"

        // Same server value for q ("alpha") preserves user's local draft; rotated nav_tab_0 is pruned
        val e1 = state.nextFetchEpoch()
        val p2 = makePayload("r2", "nav_tab_1", "gpus", "alpha")
        assertTrue(state.tryApplyPayload(e1, p2))
        assertFalse("Rotated widget key nav_tab_0 must be pruned", state.form.containsKey("nav_tab_0"))
        assertEquals("draft-edit", state.form["q"])
        assertEquals("keep-me", state.form["custom_set_only"])

        // Server resetting q from "alpha" to "" clears local form override immediately
        val staleEpoch = state.nextFetchEpoch()
        val newerEpoch = state.nextFetchEpoch()
        val p3 = makePayload("r3", "nav_tab_1", "gpus", "")
        assertTrue(state.tryApplyPayload(newerEpoch, p3))
        assertFalse("Server-reset field q must drop stale local form value", state.form.containsKey("q"))

        // Out-of-order older poll completing later must be ignored
        assertFalse(state.tryApplyPayload(staleEpoch, p1))
        assertEquals("r3", state.payload?.revision)
    }

    @Test
    fun `host plugin parser keeps uiSlots with blank id when slot name is valid`() {
        val raw = JSONObject()
            .put("id", "local.manifest-only")
            .put("name", "Manifest Only")
            .put("version", "1.0.0")
            .put("status", "active")
            .put("enabled", true)
            .put(
                "uiSlots",
                JSONArray().put(
                    JSONObject()
                        .put("slot", "toolbox.replace")
                        .put("label", "接管工具箱"),
                ),
            )
        val parsed = HostPluginInfo.fromJson(raw)
        assertEquals(1, parsed.uiSlots.size)
        assertEquals("toolbox.replace", parsed.uiSlots[0].slot)
        assertEquals("toolbox.replace", parsed.uiSlots[0].id)
    }
}
