package com.galiais.agent.ui

import org.json.JSONArray
import org.json.JSONObject

/**
 * `host-bridge` v1 闭式协议与双帧防白屏遮罩门禁（Kotlin / Node / Web 共享 conformance.json）：
 * - 按消息类型严格校验允许字段白名单（拒绝未知字段 `UNKNOWN_FIELD`）；
 * - 拒绝 AOSP `org.json` `JSONObject.NULL` 字符串化为 `"null"` 与浮点数截断（`1.5 -> 1`）等隐式强转漏洞；
 * - 解析前先做 O(N) 嵌套深度扫描（上限 32）防止深层嵌套数组引发 `StackOverflowError` DoS；
 * - `ZeroFlashCoverGate` 对 **所有** guest 消息（`ready` / `action` / `error` / `theme` / `insets`）统一校验 `token == activeToken`。
 */
object HostBridgeV1 {
    const val PROTOCOL = "purrcat.host-bridge.v1"
    const val VERSION = 1
    const val REQUIRED_FRAMES_BEFORE_REVEAL = 2
    const val MAX_PAYLOAD_BYTES = 65_536
    const val MAX_JSON_DEPTH = 32

    private val allowedTypes = setOf("hello", "ready", "theme", "insets", "action", "error")
    private val allowedThemes = setOf("light", "dark")
    private val forbiddenKeys = setOf("__proto__", "constructor", "prototype")
    private val hexColorRegex = Regex("^#[0-9a-fA-F]{3,8}$")

    private val allowedFieldsByType: Map<String, Set<String>> = mapOf(
        "hello" to setOf("v", "type", "token", "theme", "surface", "insetTop", "insetBottom", "titlebarInsetRight"),
        "ready" to setOf("v", "type", "token", "frames", "seq"),
        "theme" to setOf("v", "type", "token", "theme", "bgHex"),
        "insets" to setOf("v", "type", "token", "insetTop", "insetBottom", "titlebarInsetRight"),
        "action" to setOf("v", "type", "token", "action", "payload"),
        "error" to setOf("v", "type", "token", "code", "message"),
    )

    sealed class ParseResult {
        data class Ok(val message: Message) : ParseResult()
        data class Err(val code: String, val detail: String) : ParseResult()
    }

    data class Message(
        val version: Int,
        val type: String,
        val token: String,
        val theme: String? = null,
        val bgHex: String? = null,
        val surface: String? = null,
        val frames: Int = 0,
        val seq: Int = 0,
        val action: String? = null,
        val payload: String? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
        val insetTop: Int = 0,
        val insetBottom: Int = 0,
        val titlebarInsetRight: Int = 0,
        val raw: JSONObject,
    )

    private fun utf8LengthExceeds(text: String, limit: Int): Boolean {
        if (text.length > limit) return true
        if (text.length * 3 <= limit) return false
        return text.toByteArray(Charsets.UTF_8).size > limit
    }

    private fun exceedsJsonNesting(raw: String, maxDepth: Int = MAX_JSON_DEPTH): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) return true
                }
                '}', ']' -> depth--
            }
        }
        return false
    }

    private fun hasForbiddenKey(any: Any?, depth: Int = 0): Boolean {
        if (depth > MAX_JSON_DEPTH) return true
        return when (any) {
            is JSONObject -> {
                val keys = any.keys()
                var bad = false
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k in forbiddenKeys || hasForbiddenKey(any.opt(k), depth + 1)) {
                        bad = true
                        break
                    }
                }
                bad
            }
            is JSONArray -> {
                var bad = false
                for (i in 0 until any.length()) {
                    if (hasForbiddenKey(any.opt(i), depth + 1)) {
                        bad = true
                        break
                    }
                }
                bad
            }
            else -> false
        }
    }

    private fun exactIntOrNull(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key)
        return when (v) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else null
            else -> null
        }
    }

    private fun exactStringOrNull(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.opt(key) as? String
    }

    private fun validateOptionalNonNegativeInt(obj: JSONObject, key: String): Pair<Boolean, Int> {
        if (!obj.has(key)) return true to 0
        val v = exactIntOrNull(obj, key) ?: return false to 0
        if (v < 0) return false to 0
        return true to v
    }

    fun parse(rawJson: String): ParseResult {
        if (utf8LengthExceeds(rawJson, MAX_PAYLOAD_BYTES)) {
            return ParseResult.Err("PAYLOAD_TOO_LARGE", "host-bridge payload exceeds $MAX_PAYLOAD_BYTES bytes")
        }
        if (exceedsJsonNesting(rawJson)) {
            return ParseResult.Err("INVALID_JSON", "host-bridge json nesting exceeds $MAX_JSON_DEPTH")
        }
        val obj = try {
            JSONObject(rawJson)
        } catch (e: Throwable) {
            return ParseResult.Err("INVALID_JSON", e.message ?: "invalid json")
        }
        if (hasForbiddenKey(obj)) {
            return ParseResult.Err("UNSAFE_KEY", "forbidden prototype key detected")
        }
        val version = exactIntOrNull(obj, "v")
        if (version != VERSION) {
            return ParseResult.Err("UNSUPPORTED_VERSION", "expected integer v=$VERSION")
        }
        val type = exactStringOrNull(obj, "type")
        if (type == null || type !in allowedTypes) {
            return ParseResult.Err("UNKNOWN_TYPE", "unsupported message type: $type")
        }
        val allowedFields = allowedFieldsByType[type].orEmpty()
        val keyIter = obj.keys()
        while (keyIter.hasNext()) {
            val k = keyIter.next()
            if (k !in allowedFields) {
                return ParseResult.Err("UNKNOWN_FIELD", "unknown field '$k' for type '$type'")
            }
        }
        val token = exactStringOrNull(obj, "token")
        if (token == null || token.trim().isEmpty()) {
            return ParseResult.Err("MISSING_TOKEN", "missing or non-string bridge token")
        }

        var theme: String? = null
        var bgHex: String? = null
        var surface: String? = null
        var frames = 0
        var seq = 0
        var action: String? = null
        var payload: String? = null
        var errorCode: String? = null
        var errorMessage: String? = null
        var insetTop = 0
        var insetBottom = 0
        var titlebarInsetRight = 0

        when (type) {
            "hello" -> {
                if (obj.has("theme")) {
                    theme = exactStringOrNull(obj, "theme")
                    if (theme == null || theme !in allowedThemes) {
                        return ParseResult.Err("INVALID_FIELD", "invalid theme: $theme")
                    }
                }
                if (obj.has("surface")) {
                    surface = exactStringOrNull(obj, "surface")
                        ?: return ParseResult.Err("INVALID_FIELD", "surface must be string")
                }
                val (okT, vT) = validateOptionalNonNegativeInt(obj, "insetTop")
                val (okB, vB) = validateOptionalNonNegativeInt(obj, "insetBottom")
                val (okR, vR) = validateOptionalNonNegativeInt(obj, "titlebarInsetRight")
                if (!okT || !okB || !okR) return ParseResult.Err("INVALID_FIELD", "insets must be non-negative integers")
                insetTop = vT
                insetBottom = vB
                titlebarInsetRight = vR
            }
            "theme" -> {
                theme = exactStringOrNull(obj, "theme")
                if (theme == null || theme !in allowedThemes) {
                    return ParseResult.Err("INVALID_FIELD", "theme message requires 'light' or 'dark'")
                }
                if (obj.has("bgHex")) {
                    bgHex = exactStringOrNull(obj, "bgHex")
                    if (bgHex == null || !hexColorRegex.matches(bgHex)) {
                        return ParseResult.Err("INVALID_FIELD", "invalid bgHex color")
                    }
                }
            }
            "insets" -> {
                val (okT, vT) = validateOptionalNonNegativeInt(obj, "insetTop")
                val (okB, vB) = validateOptionalNonNegativeInt(obj, "insetBottom")
                val (okR, vR) = validateOptionalNonNegativeInt(obj, "titlebarInsetRight")
                if (!okT || !okB || !okR) return ParseResult.Err("INVALID_FIELD", "insets must be non-negative integers")
                insetTop = vT
                insetBottom = vB
                titlebarInsetRight = vR
            }
            "ready" -> {
                val f = exactIntOrNull(obj, "frames")
                if (f == null || f < REQUIRED_FRAMES_BEFORE_REVEAL) {
                    return ParseResult.Err("INSUFFICIENT_FRAMES", "ready requires integer frames >= $REQUIRED_FRAMES_BEFORE_REVEAL")
                }
                frames = f
                val (okSeq, vSeq) = validateOptionalNonNegativeInt(obj, "seq")
                if (!okSeq) return ParseResult.Err("INVALID_FIELD", "seq must be non-negative integer")
                seq = vSeq
            }
            "action" -> {
                action = exactStringOrNull(obj, "action")?.trim()
                if (action.isNullOrEmpty()) {
                    return ParseResult.Err("INVALID_FIELD", "action message missing action name")
                }
                if (obj.has("payload")) {
                    payload = exactStringOrNull(obj, "payload")
                        ?: return ParseResult.Err("INVALID_FIELD", "action payload must be string")
                }
            }
            "error" -> {
                errorMessage = exactStringOrNull(obj, "message")?.trim()
                if (errorMessage.isNullOrEmpty()) {
                    return ParseResult.Err("INVALID_FIELD", "error message requires non-empty message")
                }
                if (obj.has("code")) {
                    errorCode = exactStringOrNull(obj, "code")
                        ?: return ParseResult.Err("INVALID_FIELD", "error code must be string")
                }
            }
        }

        return ParseResult.Ok(
            Message(
                version = version,
                type = type,
                token = token,
                theme = theme,
                bgHex = bgHex,
                surface = surface,
                frames = frames,
                seq = seq,
                action = action,
                payload = payload,
                errorCode = errorCode,
                errorMessage = errorMessage,
                insetTop = insetTop,
                insetBottom = insetBottom,
                titlebarInsetRight = titlebarInsetRight,
                raw = obj,
            ),
        )
    }

    fun buildHelloJson(
        token: String,
        darkTheme: Boolean,
        surface: String,
        insetTop: Int = 0,
        insetBottom: Int = 0,
        titlebarInsetRight: Int = 0,
    ): String = JSONObject().apply {
        put("v", VERSION)
        put("type", "hello")
        put("token", token)
        put("theme", if (darkTheme) "dark" else "light")
        put("surface", surface)
        put("insetTop", insetTop.coerceAtLeast(0))
        put("insetBottom", insetBottom.coerceAtLeast(0))
        put("titlebarInsetRight", titlebarInsetRight.coerceAtLeast(0))
    }.toString()

    fun buildThemeJson(token: String, darkTheme: Boolean, bgHex: String): String = JSONObject().apply {
        put("v", VERSION)
        put("type", "theme")
        put("token", token)
        put("theme", if (darkTheme) "dark" else "light")
        put("bgHex", bgHex)
    }.toString()

    fun buildHelloDispatchJs(helloJson: String): String =
        "window.__purrcatHostBridgeHello && window.__purrcatHostBridgeHello(${JSONObject.quote(helloJson)});"

    fun buildThemeDispatchJs(themeJson: String): String =
        "window.__purrcatHostBridgeTheme && window.__purrcatHostBridgeTheme(${JSONObject.quote(themeJson)});"
}

enum class ZeroFlashStage {
    COVERED,
    HELLO_SENT,
    REVEALED,
}

/**
 * 2 帧防白屏遮罩门禁状态机（已加固）：
 * - 对 **所有** guest 消息强制校验 `msg.token == activeToken`；
 * - 仅当收到合法 `ready(token == activeToken, seq >= expectedSeq, frames >= 2)` 才进入 `REVEALED`。
 */
class ZeroFlashCoverGate {
    var stage: ZeroFlashStage = ZeroFlashStage.COVERED
        private set
    var activeToken: String = ""
        private set
    var expectedSeq: Int = 0
        private set
    var revealedCount: Int = 0
        private set
    var rejectedReadyCount: Int = 0
        private set
    var rejectedMessageCount: Int = 0
        private set

    val isRevealed: Boolean get() = stage == ZeroFlashStage.REVEALED

    fun cover(token: String, seq: Int) {
        activeToken = token
        expectedSeq = seq
        stage = ZeroFlashStage.COVERED
    }

    fun markHelloSent(token: String, seq: Int) {
        activeToken = token
        expectedSeq = seq
        stage = ZeroFlashStage.HELLO_SENT
    }

    fun onGuestMessage(rawJson: String): HostBridgeV1.ParseResult {
        val parsed = HostBridgeV1.parse(rawJson)
        if (parsed !is HostBridgeV1.ParseResult.Ok) {
            rejectedMessageCount++
            if (parsed is HostBridgeV1.ParseResult.Err && parsed.code == "INSUFFICIENT_FRAMES") {
                rejectedReadyCount++
            }
            return parsed
        }
        val msg = parsed.message
        // Authenticate EVERY guest message against activeToken (not just ready).
        if (activeToken.isEmpty() || msg.token != activeToken) {
            rejectedMessageCount++
            if (msg.type == "ready") rejectedReadyCount++
            return HostBridgeV1.ParseResult.Err("TOKEN_MISMATCH", "guest message token mismatch")
        }
        if (msg.type == "ready") {
            if (msg.seq < expectedSeq || msg.frames < HostBridgeV1.REQUIRED_FRAMES_BEFORE_REVEAL) {
                rejectedMessageCount++
                rejectedReadyCount++
                return HostBridgeV1.ParseResult.Err("STALE_OR_MISMATCHED_READY", "seq mismatch or insufficient frames")
            }
            if (stage != ZeroFlashStage.REVEALED) {
                stage = ZeroFlashStage.REVEALED
                revealedCount++
            }
        }
        return parsed
    }

    /** 兼容旧版超时兜底揭幕（仅在超时/不可用时调用）。 */
    fun forceRevealFallback(seq: Int) {
        if (seq >= expectedSeq && stage != ZeroFlashStage.REVEALED) {
            stage = ZeroFlashStage.REVEALED
            revealedCount++
        }
    }
}
