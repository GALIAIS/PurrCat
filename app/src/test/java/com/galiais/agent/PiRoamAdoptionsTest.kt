package com.galiais.agent

import com.galiais.agent.engine.DualCadenceSduiCoalescer
import com.galiais.agent.engine.HostPluginSduiPayload
import com.galiais.agent.engine.PcSwarmAllocation
import com.galiais.agent.engine.PcSwarmGroup
import com.galiais.agent.engine.PcSwarmGroupPolicy
import com.galiais.agent.engine.PcSwarmState
import com.galiais.agent.engine.PendingSduiOps
import com.galiais.agent.engine.PluginSurfaceCache
import com.galiais.agent.engine.SduiDeltaOp
import com.galiais.agent.engine.UnsafeDeltaPathException
import com.galiais.agent.engine.applySduiDeltaOps
import com.galiais.agent.engine.compileSduiNodes
import com.galiais.agent.ui.HostBridgeV1
import com.galiais.agent.ui.ZeroFlashCoverGate
import com.galiais.agent.ui.ZeroFlashStage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 运行时契约、安全加固与确定性计次性能测试（Counted-Work Tests）：
 * 1. 验证 `runtime/host-bridge-conformance.json` 与测试资源字节完全一致，并逐条跑完所有闭式协议向量；
 * 2. 验证 2 帧 `hello -> ready` 门禁对全部 guest 消息（含 action/error）做 token 鉴权，并防御深层嵌套 DoS；
 * 3. 验证 `PendingSduiOps` 乱序防损坏（`Set->Append->Set` / `Delete(parent)->Set(child)`）、全 7 种操作码
 *    `applySduiDeltaOps` 合并与多线程并发安全；
 * 4. 验证 `PluginSurfaceCache` 子树零重组复用、`applySurfaceDelta`、`deltaCoalescer` 接线与 `close()`。
 */
class PiRoamAdoptionsTest {

    @Test
    fun hostBridgeV1MatchesSharedConformanceJsonAndParity() {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("host-bridge-conformance.json")) {
            "missing shared host-bridge-conformance.json test resource"
        }
        val resourceText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        // Verify cross-language parity with runtime/host-bridge-conformance.json when present in repo tree
        val runtimeCopy = File("../runtime/host-bridge-conformance.json").takeIf { it.isFile }
            ?: File("runtime/host-bridge-conformance.json").takeIf { it.isFile }
        if (runtimeCopy != null) {
            assertEquals("runtime and Android conformance.json drifted!", runtimeCopy.readText(Charsets.UTF_8), resourceText)
        }

        val spec = JSONObject(resourceText)
        assertEquals(HostBridgeV1.VERSION, spec.getInt("version"))
        assertEquals(HostBridgeV1.PROTOCOL, spec.getString("protocol"))

        val validVectors = spec.getJSONArray("validVectors")
        assertTrue(validVectors.length() >= 6)
        for (i in 0 until validVectors.length()) {
            val vec = validVectors.getJSONObject(i)
            val name = vec.getString("name")
            val parsed = HostBridgeV1.parse(vec.getString("raw"))
            assertTrue("valid vector $name failed: $parsed", parsed is HostBridgeV1.ParseResult.Ok)
            val msg = (parsed as HostBridgeV1.ParseResult.Ok).message
            assertEquals(vec.getString("expectType"), msg.type)
            if (vec.has("expectTheme")) assertEquals(vec.getString("expectTheme"), msg.theme)
            if (vec.has("expectFrames")) assertEquals(vec.getInt("expectFrames"), msg.frames)
            if (vec.has("expectSeq")) assertEquals(vec.getInt("expectSeq"), msg.seq)
        }

        val invalidVectors = spec.getJSONArray("invalidVectors")
        assertTrue(invalidVectors.length() >= 15)
        for (i in 0 until invalidVectors.length()) {
            val vec = invalidVectors.getJSONObject(i)
            val name = vec.getString("name")
            val parsed = HostBridgeV1.parse(vec.getString("raw"))
            assertTrue("invalid vector $name unexpectedly passed", parsed is HostBridgeV1.ParseResult.Err)
            assertEquals("wrong error code for $name", vec.getString("expectError"), (parsed as HostBridgeV1.ParseResult.Err).code)
        }

        // Deeply nested arrays DoS must return INVALID_JSON instead of StackOverflowError
        val deepNested = "[".repeat(40) + "]".repeat(40)
        val deepRes = HostBridgeV1.parse(deepNested)
        assertTrue(deepRes is HostBridgeV1.ParseResult.Err && deepRes.code == "INVALID_JSON")

        // Oversized payload rejected cleanly
        val huge = """{"v":1,"type":"action","token":"t","action":"copy","payload":"${"a".repeat(70_000)}"}"""
        val hugeRes = HostBridgeV1.parse(huge)
        assertTrue(hugeRes is HostBridgeV1.ParseResult.Err && hugeRes.code == "PAYLOAD_TOO_LARGE")

        // Builders produce valid closed-schema messages
        assertTrue(HostBridgeV1.parse(HostBridgeV1.buildHelloJson("tok", darkTheme = true, surface = "p1")) is HostBridgeV1.ParseResult.Ok)
        assertTrue(HostBridgeV1.parse(HostBridgeV1.buildThemeJson("tok", darkTheme = false, bgHex = "#f7f8fa")) is HostBridgeV1.ParseResult.Ok)
    }

    @Test
    fun zeroFlashCoverGateAuthenticatesAllGuestMessagesAndRequiresTwoFrames() {
        val gate = ZeroFlashCoverGate()
        assertEquals(ZeroFlashStage.COVERED, gate.stage)
        assertFalse(gate.isRevealed)

        gate.markHelloSent(token = "tok-session-1", seq = 5)
        assertEquals(ZeroFlashStage.HELLO_SENT, gate.stage)

        // Frame 1 ready is rejected
        val r1 = gate.onGuestMessage("""{"v":1,"type":"ready","token":"tok-session-1","frames":1,"seq":5}""")
        assertTrue(r1 is HostBridgeV1.ParseResult.Err)
        assertFalse(gate.isRevealed)

        // Mismatched token on non-ready action/error MUST ALSO be rejected!
        val rActionBad = gate.onGuestMessage("""{"v":1,"type":"action","token":"tok-FORGED","action":"copy","payload":"pwn"}""")
        assertTrue(rActionBad is HostBridgeV1.ParseResult.Err && rActionBad.code == "TOKEN_MISMATCH")
        val rErrBad = gate.onGuestMessage("""{"v":1,"type":"error","token":"tok-FORGED","message":"boom"}""")
        assertTrue(rErrBad is HostBridgeV1.ParseResult.Err && rErrBad.code == "TOKEN_MISMATCH")

        // Mismatched token & stale seq on ready rejected
        val rWrongTok = gate.onGuestMessage("""{"v":1,"type":"ready","token":"tok-OTHER","frames":2,"seq":5}""")
        assertTrue(rWrongTok is HostBridgeV1.ParseResult.Err)
        val rStaleSeq = gate.onGuestMessage("""{"v":1,"type":"ready","token":"tok-session-1","frames":2,"seq":4}""")
        assertTrue(rStaleSeq is HostBridgeV1.ParseResult.Err)
        assertFalse(gate.isRevealed)

        // Valid 2-frame ready reveals immediately
        val rOk = gate.onGuestMessage("""{"v":1,"type":"ready","token":"tok-session-1","frames":2,"seq":5}""")
        assertTrue(rOk is HostBridgeV1.ParseResult.Ok)
        assertTrue(gate.isRevealed)
        assertEquals(1, gate.revealedCount)
        assertEquals(3, gate.rejectedReadyCount)
        assertEquals(5, gate.rejectedMessageCount)

        // Valid authenticated action succeeds
        val rActionOk = gate.onGuestMessage("""{"v":1,"type":"action","token":"tok-session-1","action":"copy","payload":"ok"}""")
        assertTrue(rActionOk is HostBridgeV1.ParseResult.Ok)

        // Theme switch re-covers cleanly until next 2-frame handshake
        gate.cover(token = "tok-session-2", seq = 6)
        assertFalse(gate.isRevealed)
    }

    @Test
    fun countedWorkSduiDeltaCoalescerOrderingConcurrencyAndReconciler() {
        val pending = PendingSduiOps(maxOps = 10_000)
        val chunk = "0123456789abcdefghijklmnopqrstuvwxyzABCD"
        repeat(20_000) {
            pending.push(SduiDeltaOp.Append(listOf("nodes", "0", "text"), chunk))
        }
        assertEquals(20_000, pending.pushedCount)
        assertEquals(19_999, pending.foldedCount)
        assertEquals(1, pending.size)
        val drained = pending.drain()
        assertEquals(1, drained.size)
        assertEquals(800_000, (drained.single() as SduiDeltaOp.Append).text.length)

        // Ordering invariant: Set(P,"a") -> Append(P,"b") -> Set(P,"c") MUST resolve to "c" (not "cb"!)
        val pOrder = PendingSduiOps()
        pOrder.push(SduiDeltaOp.Set(listOf("msg"), "a"))
        pOrder.push(SduiDeltaOp.Append(listOf("msg"), "b"))
        pOrder.push(SduiDeltaOp.Set(listOf("msg"), "c"))
        val applied1 = applySduiDeltaOps(JSONObject(), pOrder.drain())
        assertEquals("c", applied1.getString("msg"))

        // Parent delete invariant: Set(["a","b"],1) -> Delete(["a"]) -> Set(["a","b"],2) MUST resolve to 2
        pOrder.push(SduiDeltaOp.Set(listOf("a", "b"), 1))
        pOrder.push(SduiDeltaOp.Delete(listOf("a")))
        pOrder.push(SduiDeltaOp.Set(listOf("a", "b"), 2))
        val applied2 = applySduiDeltaOps(JSONObject(), pOrder.drain())
        assertEquals(2, applied2.getJSONObject("a").getInt("b"))

        // TrimFront + Splice + Permute reconciler parity
        val baseArr = JSONObject().put("text", "abcdef").put("items", JSONArray(listOf("x", "y", "z")))
        val applied3 = applySduiDeltaOps(
            baseArr,
            listOf(
                SduiDeltaOp.TrimFront(listOf("text"), 2),
                SduiDeltaOp.Splice(listOf("items"), index = 1, deleteCount = 1, items = listOf("Y1", "Y2")),
                SduiDeltaOp.Permute(listOf("items"), order = listOf(3, 2, 1, 0)),
            ),
        )
        assertEquals("cdef", applied3.getString("text"))
        assertEquals("z", applied3.getJSONArray("items").getString(0))
        assertEquals("x", applied3.getJSONArray("items").getString(3))

        // Prototype pollution path rejected
        try {
            pending.push(SduiDeltaOp.Set(listOf("__proto__", "x"), 1))
            fail("expected UnsafeDeltaPathException")
        } catch (_: UnsafeDeltaPathException) {
            // expected
        }

        // Thread-safety stress test across 4 worker threads
        val concurrentPending = PendingSduiOps()
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        repeat(4) {
            pool.submit {
                try {
                    repeat(500) {
                        concurrentPending.push(SduiDeltaOp.Append(listOf("stream"), "a"))
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(2000, (concurrentPending.drain().single() as SduiDeltaOp.Append).text.length)

        // Deterministic counted-work dual cadence (100ms UI / 1000ms persist) + monotonic clock guard
        var uiOpsReceived = 0
        var persistEvents = 0
        val coalescer = DualCadenceSduiCoalescer(
            uiCadenceMs = 100L,
            persistCadenceMs = 1000L,
            onUiFlush = { uiOpsReceived += it.size },
            onPersistFlush = { persistEvents++ },
        )
        var t = 0L
        repeat(105) { step ->
            t = step * 10L
            coalescer.push(SduiDeltaOp.Append(listOf("log"), "a"), nowMs = t)
        }
        assertEquals(10, coalescer.uiFlushCount)
        assertEquals(10, uiOpsReceived)
        assertEquals(1, coalescer.persistFlushCount)
        assertEquals(1, persistEvents)
        coalescer.flushAll(nowMs = t + 10L)
        assertEquals(11, coalescer.uiFlushCount)
        assertEquals(2, coalescer.persistFlushCount)
    }

    @Test
    fun countedWorkSduiSubtreeReuseAndSurfaceDeltaReconciliation() {
        val raw1 = listOf(
            JSONObject("""{"id":"card-a","type":"card","title":"Static A"}"""),
            JSONObject("""{"id":"card-b","type":"card","title":"Dynamic 1"}"""),
            JSONObject("""{"id":"card-c","type":"card","title":"Static C"}"""),
        )
        val compiled1 = compileSduiNodes(raw1)

        val raw2 = listOf(
            JSONObject("""{"id":"card-a","type":"card","title":"Static A"}"""),
            JSONObject("""{"id":"card-b","type":"card","title":"Dynamic 2"}"""),
            JSONObject("""{"id":"card-c","type":"card","title":"Static C"}"""),
        )
        val compiled2 = compileSduiNodes(raw2, previous = compiled1)

        // Unchanged subtrees keep exact reference identity (zero recomposition work)
        assertSame(compiled1[0], compiled2[0])
        assertSame(compiled1[2], compiled2[2])
        assertTrue(compiled1[1] !== compiled2[1])

        // PluginSurfaceCache SWR + applySurfaceDelta + deltaCoalescer wiring + close()
        val cache = PluginSurfaceCache()
        try {
            val payload = HostPluginSduiPayload.fromJson(
                JSONObject().put("title", "Demo").put("revision", "r1").put("nodes", JSONArray().put(raw1[0])),
            )
            cache.put("root", "gen-1", "/ws", "p1", "main", payload, nowMs = 10_000L)
            val (hit, stale) = cache.peekForOpen("root", "gen-1", "/ws", "p1", "main")
            assertFalse(stale)
            assertEquals("r1", hit?.payload?.revision)
            assertTrue(cache.isFresh("root", "gen-1", "/ws", "p1", "main", ttlMs = 5_000L, nowMs = 10_080L))
            assertTrue(cache.deltaCoalescer.pending.pushedCount >= 1)

            val patched = cache.applySurfaceDelta(
                "root", "gen-1", "/ws", "p1", "main",
                listOf(SduiDeltaOp.Set(listOf("title"), "Demo Patched"), SduiDeltaOp.Set(listOf("revision"), "r2")),
                nowMs = 10_200L,
            )
            assertEquals("Demo Patched", patched?.payload?.title)
            assertEquals("r2", patched?.payload?.revision)
            // Unchanged node card-a is reused by reference across applySurfaceDelta!
            assertSame(hit?.payload?.compiledNodes?.first(), patched?.payload?.compiledNodes?.first())
        } finally {
            cache.close()
        }
    }

    @Test
    fun pcSwarmStateParsesUnlimitedScaleProvidersGroupsAndCursors() {
        val raw = JSONObject(
            """
            {
              "ok": true,
              "hostId": "pc-main",
              "defaultCursors": 16,
              "totalCursors": 64,
              "unlimited": true,
              "concurrencyLimit": 0,
              "desktopSynced": true,
              "activeCursors": 2,
              "allocations": [
                {"providerId": "openai", "providerName": "OpenAI", "engine": "codex", "model": "gpt-5", "count": 40, "weight": 2.0, "groupId": "grp-web", "role": "网页采集", "assignedCount": 40},
                {"providerId": "anthropic", "providerName": "Claude", "engine": "claude", "model": "claude-sonnet-4", "count": 24, "weight": 1.0, "groupId": "grp-doc", "role": "表格录入", "assignedCount": 24}
              ],
              "groups": [
                {"groupId": "grp-web", "groupName": "网页编队", "groupColor": "#38BDF8", "paused": false, "memberCount": 40, "groupPolicy": {"concurrency": 0, "leaseMs": 90000, "speedMultiplier": 1.5, "isolation": "tab", "targetPool": ["Chrome"], "autoRebalance": true}}
              ],
              "cursors": [
                {"agentId": "cursor-1", "label": "网页采集 #1", "color": "#38BDF8", "groupId": "grp-web", "providerId": "openai", "engine": "codex", "model": "gpt-5", "role": "网页采集", "priority": 5, "paused": false, "speed": 1.5, "badgeStyle": "compact", "online": true, "x": 320, "y": 240}
              ]
            }
            """.trimIndent(),
        )
        val state = PcSwarmState.fromJson(raw)
        assertEquals("pc-main", state.hostId)
        assertEquals(16, state.defaultCursors)
        assertEquals(64, state.totalCursors)
        assertTrue(state.unlimited)
        assertEquals(0, state.concurrencyLimit)
        assertTrue(state.desktopSynced)
        assertEquals(2, state.allocations.size)
        assertEquals(40, state.allocations[0].assignedCount)
        assertEquals(1, state.groups.size)
        assertEquals("tab", state.groups[0].groupPolicy.isolation)
        assertEquals(listOf("Chrome"), state.groups[0].groupPolicy.targetPool)
        assertEquals(1, state.cursors.size)
        assertEquals("compact", state.cursors[0].badgeStyle)
        assertTrue(state.cursors[0].online)

        // Round-trip serialization for allocations & groups
        val allocJson = PcSwarmAllocation(providerId = "gemini", engine = "agy", count = 16).toJson()
        assertEquals("gemini", allocJson.getString("providerId"))
        assertEquals(16, allocJson.getInt("count"))
        val grpJson = PcSwarmGroup("g1", "Alpha", "#22C55E", groupPolicy = PcSwarmGroupPolicy(concurrency = 0, isolation = "window")).toJson()
        assertEquals("Alpha", grpJson.getString("groupName"))
        val wire = PcSwarmGroupPolicy(concurrency = 3, isolation = "affinity").toJson()
        assertEquals(3, wire.getInt("concurrencyLimit"))
        assertEquals(3, PcSwarmGroupPolicy.fromJson(wire).concurrency)
        assertEquals("affinity", PcSwarmGroupPolicy.fromJson(wire).isolation)
    }
}
