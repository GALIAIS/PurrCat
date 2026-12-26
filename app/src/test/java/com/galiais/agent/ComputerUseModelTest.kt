package com.galiais.agent

import com.galiais.agent.engine.ComputerPairingCode
import com.galiais.agent.engine.ComputerPairingInput
import com.galiais.agent.engine.PcScreenFrame
import com.galiais.agent.engine.PcMonitorInfo
import com.galiais.agent.engine.PcPeekTile
import com.galiais.agent.engine.mouseParams
import com.galiais.agent.engine.peekMonitor
import com.galiais.agent.engine.checkDesktopResult
import com.galiais.agent.engine.canPoint
import com.galiais.agent.engine.PcAuditEntry
import com.galiais.agent.engine.PcAuditIntegrity
import com.galiais.agent.engine.PcBuildStatus
import com.galiais.agent.engine.PcDiscoveredHost
import com.galiais.agent.engine.PcGuardPolicy
import com.galiais.agent.engine.PcGuardTestResult
import com.galiais.agent.engine.PcHighRiskApproval
import com.galiais.agent.engine.PcHostDraft
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.PcProcessItem
import com.galiais.agent.engine.PcRemoteFileEntry
import com.galiais.agent.engine.PcSystemInfo
import com.galiais.agent.engine.PcUsbDetectedHost
import com.galiais.agent.engine.PcWindowItem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerUseModelTest {
    @Test fun pcQrAllowsOnlyLocalTargetsAndNeverImportsPermissions() {
        val pin = "a".repeat(64)
        val ticket = "f".repeat(64)
        val qr = JSONObject().put("kind", "purrcat-pair-v1").put("address", "192.168.0.7")
            .put("name", "Desk").put("port", 29842).put("ticket", ticket).put("tlsFingerprint", pin)
            .put("pairId", "pair1").put("permissionLevel", "admin").put("allowForeground", true)
            .put("url", "http://unexpected.invalid").put("token", "ignore")
        val code = checkNotNull(ComputerPairingCode.parseOrNull(qr.toString()))
        val request = code.request()
        assertEquals("qr_pair", request.getString("action"))
        assertFalse(code.usb || ticket in code.toString())
        assertFalse(listOf("allowForeground", "permissionLevel", "url", "token").any { request.has(it) })
        assertEquals(pin, request.getString("tlsFingerprint"))
        assertEquals(ticket, request.getString("ticket"))
        for ((key, value) in listOf("address" to "127.0.0.2", "address" to "172.32.0.5",
            "address" to "010.7.0.8", "address" to "192.168.1.9/path", "address" to "8.8.8.8",
            "ticket" to "short", "port" to 0, "port" to 65536, "tlsFingerprint" to "", "pairId" to "")) {
            val bad = JSONObject(qr.toString()).put(key, value)
            val err = runCatching { ComputerPairingCode.parseOrNull(bad.toString()) }.exceptionOrNull()
            check(err != null && ticket !in err.message.orEmpty())
        }
        val local = qr.put("address", "127.0.0.1").put("tlsFingerprint", "")
        assertTrue(checkNotNull(ComputerPairingCode.parseOrNull(local.toString())).usb)
        assertEquals(null, ComputerPairingCode.parseOrNull("""{"token":"manual"}"""))
        assertEquals(null, ComputerPairingCode.parseOrNull("https://example.org"))
    }

    @Test fun pairingJsonRejectsNonTextSecretsAndNeverEchoesBadInput() {
        for (value in listOf("null", "false", "42", "{}", "[]", "\"   \"")) {
            check(runCatching { PcHostDraft.parsePairingJson("""{"token":$value}""") }.isFailure) {
                "Invalid token type was accepted"
            }
        }
        val bad = """{"token":"private-fixture", broken}"""
        val err = runCatching { PcHostDraft.parsePairingJson(bad) }.exceptionOrNull()
        check(err != null && "private-fixture" !in err.message.orEmpty())
    }

    @Test fun pcTokenFieldOnlyReadsTokenWhileImportKeepsFullHost() {
        val token = "0Aa9".repeat(16)
        val json = """{"name":"desk","address":"192.0.2.1","transport":"lan","token":"$token","port":1234,"pairId":"route"}"""
        val banner = "手机端配对参数:\n$json\n"
        for (text in listOf(token, "配对令牌： $token ", "Token: $token", token.chunked(8).joinToString(" \n"), banner)) {
            assertEquals(token, ComputerPairingInput.token(text))
        }
        val host = ComputerPairingInput.draft(banner)
        assertEquals("desk", host.name)
        assertEquals(1234, host.port)
        assertEquals("route", host.pairId)
        assertEquals("lan", host.transport)
        val bare = ComputerPairingInput.draft("  MiX-custom_token+/=  ")
        assertEquals("MiX-custom_token+/=", bare.token)
        assertTrue(bare.id.isEmpty())
        assertEquals("usb", bare.transport)
        assertEquals("x y", ComputerPairingInput.token("""{"token":"x y"}"""))
        for (bad in listOf("", "Token: ", "ab…de", "****", "https://example.org", "two\nvalues", "{}", "{", "$json$json",
            """{"token":null}""", """{"token":"abc…789"}""", "a".repeat(32769))) {
            check(runCatching { ComputerPairingInput.token(bad) }.isFailure)
            check(runCatching { ComputerPairingInput.draft(bad) }.isFailure)
        }
    }

    @Test fun multiScreenMouseUsesPhysicalBoundsAndObservation() {
        val frame = PcScreenFrame("pc", byteArrayOf(), 900, 300, 3600, 1200, "usb", -1920, -120,
            monitors = listOf(PcMonitorInfo(0, "", true, 0, 0, 1680, 1080), PcMonitorInfo(1, "", false, -1920, -120, 1920, 1200)),
            observationRevision = 212L, monitor = -1, physicalBounds = true)
        val params = frame.mouseParams("drag", 1f to 1f, 0f to 0f)
        assertFalse(params.getBoolean("normalized"))
        assertEquals(-1920, params.getInt("x"))
        assertEquals(-120, params.getInt("y"))
        assertEquals(1679, params.getInt("toX"))
        assertEquals(1079, params.getInt("toY"))
        assertEquals(212L, params.getLong("expectedObservationRevision"))
        val tile = PcPeekTile(1, "", -1920, -120, 1800, 600)
        val peek = frame.copy(peekTiles = listOf(tile))
        assertEquals(1, peek.peekMonitor(0.49f to 0.49f))
        assertEquals(null, peek.peekMonitor(0.5f to 0.5f))
        assertFalse(frame.copy(originX = 0).canPoint)
        assertFalse(frame.copy(physicalBounds = false).canPoint)
        assertTrue(runCatching { frame.mouseParams("click", Float.NaN to 0f) }.isFailure)
        val legacy = frame.copy(monitor = 0, physicalBounds = false, observationRevision = null, monitors = emptyList())
        val click = legacy.mouseParams("click", 0.5f to 0.25f)
        assertTrue(click.getBoolean("normalized"))
        assertFalse(click.has("expectedObservationRevision"))
        assertEquals(500, click.getInt("x"))
    }

    @Test fun desktopInputRejectsBusinessErrorsAndWrongTargets() {
        checkDesktopResult(JSONObject().put("ok", true).put("hostId", "pc"), "pc")
        listOf(JSONObject().put("ok", false), JSONObject().put("hostId", "other"),
            JSONObject().put("nacked", true).put("inputGuard", JSONObject().put("reason", "expired"))).forEach {
            val failure = runCatching { checkDesktopResult(it, "pc") }.exceptionOrNull()
            assertTrue(failure != null)
            if (it.has("inputGuard")) assertTrue(failure?.message.orEmpty().contains("expired"))
        }
    }

    @Test fun usbDiscoveryDoesNotReuseRemoteIdAsLocalRecord() {
        val discovered = PcUsbDetectedHost.fromJson(JSONObject().put("id", "shared-pc")
            .put("name", "lab").put("pairId", "unique-computer").put("port", 29840))
        val draft = discovered.toDraft("test-token")
        assertTrue(draft.id.isBlank())
        assertEquals("unique-computer", draft.pairId)
        assertEquals("", draft.toRpcParams().getString("id"))
        assertEquals("manual", draft.copy(id = "manual").toRpcParams().getString("id"))
    }

    @Test
    fun rejectsInvalidPcPairingInsteadOfChangingDestination() {
        listOf("0", "65536", "1.2", "null").forEach { port ->
            assertTrue(runCatching {
                PcHostDraft.parsePairingJson("""{"token":"fixture","port":$port}""")
            }.isFailure)
        }
        assertTrue(runCatching {
            PcHostDraft.parsePairingJson("""{"token":"fixture","transport":"unknown"}""")
        }.isFailure)
        val usb = PcUsbDetectedHost.fromJson(JSONObject().put("id", "lab").put("pairId", "lab123")
            .put("emergencyStopActive", true).put("verified", true))
        assertEquals("lab123", usb.toDraft().pairId)
        assertTrue(usb.emergencyStopActive)
    }


    @Test
    fun `parses pc-agent pairing JSON banner accurately`() {
        val raw = """
            手机端配对参数:
            {"action":"add","id":"galiais-win","name":"GALIAIS","transport":"usb","address":"127.0.0.1","port":29840,"mac":"AA:BB:CC:DD:EE:FF","permissionLevel":"operate","token":"secret-token-1234"}
        """.trimIndent()
        val draft = PcHostDraft.parsePairingJson(raw)
        assertEquals("galiais-win", draft.id)
        assertEquals("GALIAIS", draft.name)
        assertEquals("usb", draft.transport)
        assertEquals("127.0.0.1", draft.address)
        assertEquals(29840, draft.port)
        assertEquals("AA:BB:CC:DD:EE:FF", draft.mac)
        assertEquals("operate", draft.permissionLevel)
        assertEquals("secret-token-1234", draft.token)
        val rpc = draft.toRpcParams("add")
        assertEquals("add", rpc.getString("action"))
        assertEquals("secret-token-1234", rpc.getString("token"))
    }

    @Test
    fun `parses PcHostInfo, PcWindowItem and PcAuditEntry cleanly`() {
        val host = PcHostInfo.fromJson(
            JSONObject()
                .put("id", "office-mac")
                .put("name", "公司 Mac")
                .put("os", "darwin")
                .put("transport", "relay")
                .put("relayUrl", "https://relay.example.com")
                .put("pairId", "mac-01")
                .put("permissionLevel", "admin")
                .put("hasToken", true)
                .put("isDefault", true),
        )
        assertEquals("macOS", host.osLabel)
        assertEquals("公网中继", host.transportLabel)
        assertEquals("完全管理", host.permissionLabel)
        assertTrue(host.endpointSummary.contains("relay.example.com"))
        assertTrue(host.isDefault)

        val win = PcWindowItem.fromJson(
            JSONObject()
                .put("hwnd", "12345")
                .put("title", "Galiais IDE")
                .put("process", "Code")
                .put("pid", 888)
                .put("active", true)
                .put("width", 1920)
                .put("height", 1080),
        )
        assertEquals("Galiais IDE", win.title)
        assertTrue(win.active)

        val blocked = PcAuditEntry.fromJson(
            JSONObject()
                .put("ts", 1795700000000L)
                .put("action", "system")
                .put("hostId", "office-mac")
                .put("blocked", "high_risk_denied")
                .put("reason", "用户拒绝"),
        )
        assertFalse(blocked.ok)
        assertEquals("high_risk_denied", blocked.blocked)
    }

    @Test
    fun `parses LAN discovery, build matrix, remote files, processes and relaySecret`() {
        val relayDraft = PcHostDraft.parsePairingJson(
            """{"transport":"relay","relayUrl":"https://r.example.com","pairId":"p1","relaySecret":"rsec-99","tls":true,"tlsFingerprint":"PC_ONLY","relayTlsFingerprint":"ABCD","token":"tok-1"}""",
        )
        assertEquals("relay", relayDraft.transport)
        assertEquals("rsec-99", relayDraft.relaySecret)
        assertEquals("ABCD", relayDraft.tlsFingerprint)
        assertEquals("rsec-99", relayDraft.toRpcParams().getString("relaySecret"))
        val relayWithoutRelayFp = PcHostDraft.parsePairingJson(
            """{"transport":"relay","relayUrl":"https://r.example.com","pairId":"p1","relaySecret":"rsec-99","tls":true,"tlsFingerprint":"PC_ONLY","token":"tok-1"}""",
        )
        assertEquals("", relayWithoutRelayFp.tlsFingerprint)

        val disc = PcDiscoveredHost.fromJson(
            JSONObject()
                .put("address", "192.168.1.55")
                .put("port", 29840)
                .put("name", "Studio-Win")
                .put("os", "windows")
                .put("arch", "amd64")
                .put("tls", true)
                .put("tlsFingerprint", "FF00")
                .put("engine", "native-go"),
        )
        val fromDisc = disc.toDraft("my-tok")
        assertEquals("lan", fromDisc.transport)
        assertEquals("192.168.1.55", fromDisc.address)
        assertEquals("FF00", fromDisc.tlsFingerprint)
        assertEquals("my-tok", fromDisc.token)

        val bs = PcBuildStatus.fromJson(
            JSONObject()
                .put("toolchain", JSONObject().put("installed", true).put("goVersion", "go1.26.0 linux/arm64").put("goBin", "/home/agent/.galiais/toolchains/go/bin/go"))
                .put("sourceReady", true)
                .put("sourceHash", "abc123def456")
                .put("targets", JSONArray().put(
                    JSONObject().put("os", "windows").put("arch", "amd64").put("label", "Windows x64")
                        .put("filename", "galiais-desktop-windows-amd64.exe").put("built", true).put("size", 7_600_000L).put("upToDate", true),
                )),
        )
        assertTrue(bs.toolchainInstalled)
        assertEquals(1, bs.targets.size)
        assertTrue(bs.targets[0].upToDate)

        val rf = PcRemoteFileEntry.fromJson(JSONObject().put("name", "report.pdf").put("path", "/tmp/report.pdf").put("isDir", false).put("size", 2048L))
        assertEquals("report.pdf", rf.name)
        val pr = PcProcessItem.fromJson(JSONObject().put("pid", 1024).put("name", "chrome.exe").put("cpu", 3.5))
        assertEquals(1024, pr.pid)
        val si = PcSystemInfo.fromJson(JSONObject().put("hostname", "GALIAIS").put("platform", "windows").put("arch", "amd64").put("cpus", 16).put("engine", "native-go"))
        assertEquals(16, si.cpus)
        assertEquals("native-go", si.engine)
    }

    @Test
    fun `parses USB auto-detected host and builds prefilled USB draft`() {
        val detected = PcUsbDetectedHost.fromJson(
            JSONObject()
                .put("id", "work-pc")
                .put("name", "Workstation")
                .put("hostname", "WORK-PC")
                .put("os", "windows")
                .put("arch", "amd64")
                .put("port", 29840)
                .put("tls", true)
                .put("tlsFingerprint", "AABBCC")
                .put("mac", "11:22:33:44:55:66")
                .put("engine", "native-go")
                .put("matchedHostId", "host-1")
                .put("matchedHostName", "办公室电脑")
                .put("verified", true)
                .put("usbAutoPair", true)
                .put("latencyMs", 7),
        )
        assertEquals("办公室电脑", detected.displayName)
        assertTrue(detected.verified)
        assertTrue(detected.usbAutoPair)
        assertEquals(7, detected.latencyMs)

        val draft = detected.toDraft("tok-usb")
        assertEquals("usb", draft.transport)
        assertEquals("127.0.0.1", draft.address)
        assertEquals(29840, draft.port)
        assertTrue(draft.tls)
        assertEquals("AABBCC", draft.tlsFingerprint)
        assertEquals("tok-usb", draft.token)
    }

    @Test
    fun `parses PcGuardPolicy, builtin overrides, custom command rules and test verdict`() {
        val rawPolicy = JSONObject()
            .put("enabled", true)
            .put("sensitiveAppGuard", false)
            .put("builtinActions", JSONObject().put("DISK_WIPE", "confirm").put("RM_RF_ROOT", "allow"))
            .put(
                "builtinCatalog",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "DISK_WIPE")
                            .put("title", "底层磁盘擦写")
                            .put("detail", "mkfs / wipefs")
                            .put("severity", "critical")
                            .put("defaultAction", "deny")
                            .put("patternPreview", "mkfs / wipefs"),
                    )
                    .put(
                        JSONObject()
                            .put("id", "RM_RF_ROOT")
                            .put("title", "递归强制删除文件")
                            .put("detail", "rm -rf")
                            .put("severity", "critical")
                            .put("defaultAction", "deny")
                            .put("patternPreview", "rm -rf ..."),
                    ),
            )
            .put(
                "customRules",
                JSONArray().put(
                    JSONObject()
                        .put("id", "allow-dist")
                        .put("title", "放行清理 dist")
                        .put("pattern", "rm -rf ./dist")
                        .put("matchType", "prefix")
                        .put("action", "allow")
                        .put("enabled", true)
                        .put("createdAt", 1796000000000L),
                ),
            )

        val policy = PcGuardPolicy.fromJson(rawPolicy)
        assertTrue(policy.enabled)
        assertFalse(policy.sensitiveAppGuard)
        assertTrue(policy.hasRelaxedDefaults)
        assertEquals(2, policy.builtinRules.size)
        assertEquals("confirm", policy.builtinRules[0].action)
        assertEquals("deny", policy.builtinRules[0].defaultAction)
        assertEquals("allow", policy.builtinRules[1].action)
        assertEquals(1, policy.customRules.size)
        assertEquals("前缀", policy.customRules[0].matchTypeLabel)
        assertEquals("放行", policy.customRules[0].actionLabel)

        val testRes = PcGuardTestResult.fromJson(
            JSONObject()
                .put("command", "mkfs.ext4 /dev/sdb1")
                .put("verdict", "require_confirm")
                .put("riskLevel", "critical")
                .put("matchedRuleId", "DISK_WIPE")
                .put("matchedRuleTitle", "底层磁盘擦写")
                .put("requiresConfirm", true)
                .put("requiredTier", "admin"),
        )
        assertEquals("require_confirm", testRes.verdict)
        assertEquals("DISK_WIPE", testRes.matchedRuleId)
        assertTrue(testRes.requiresConfirm)
        assertEquals("admin", testRes.requiredTier)

        val approval = PcHighRiskApproval(
            id = "a1",
            hostId = "lab",
            hostName = "实验机",
            action = "shell",
            subAction = "",
            reason = "底层磁盘擦写",
            summary = "mkfs.ext4 /dev/sdb1",
            riskLevel = "critical",
            requiresDwellMs = 500,
            ruleTitle = "底层磁盘擦写",
        )
        assertEquals("critical", approval.riskLevel)
        assertEquals(500, approval.requiresDwellMs)
        assertEquals("底层磁盘擦写", approval.ruleTitle)
    }

    @Test
    fun `parses PcAuditIntegrity cleanly and fails closed when verified is absent`() {
        val ok = PcAuditIntegrity.fromJson(
            JSONObject()
                .put("verified", true)
                .put("total", 12)
                .put("valid", 12)
                .put("tampered", 0)
                .put("chainBreaks", 0)
                .put("hmacMismatches", 0),
        )
        assertTrue(ok.verified)
        assertEquals(12, ok.total)
        assertEquals(12, ok.valid)
        assertEquals(0, ok.tampered)

        val broken = PcAuditIntegrity.fromJson(
            JSONObject()
                .put("verified", false)
                .put("total", 12)
                .put("valid", 10)
                .put("tampered", 2)
                .put("chainBreaks", 1)
                .put("hmacMismatches", 2),
        )
        assertFalse(broken.verified)
        assertEquals(2, broken.tampered)
        assertEquals(1, broken.chainBreaks)
        assertEquals(2, broken.hmacMismatches)

        val missing = PcAuditIntegrity.fromJson(JSONObject())
        assertFalse(missing.verified)
        assertEquals(0, missing.total)
    }
}
