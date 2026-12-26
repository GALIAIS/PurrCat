package com.galiais.agent.engine

import org.json.JSONObject
import org.json.JSONTokener

/** PC agents generate 32 random bytes in hex, but --token also accepts case-sensitive custom values. */
internal object ComputerPairingInput {
    const val MAX_INPUT = 32 * 1024
    private val label = Regex("""^(?:配对令牌|(?:pairing\s+)?token)\s*[:：=]\s*""", RegexOption.IGNORE_CASE)
    private val hex = Regex("[0-9a-fA-F]+")

    fun isHex(value: String) = hex.matches(value)

    // This entry prepares a new host. A bare token cannot specify a destination.
    fun draft(raw: String): PcHostDraft = if ('{' in raw || '}' in raw) PcHostDraft.parsePairingJson(raw)
        else PcHostDraft(name = "我的电脑", token = token(raw))

    // The field on an existing form must never import addresses, permissions or relay credentials.
    fun token(raw: String): String {
        require(raw.length <= MAX_INPUT) { "内容过长，请只复制令牌或配对 JSON" }
        if ('{' in raw || '}' in raw) return secret(json(raw))
        val text = raw.trim().replaceFirst(label, "").trim()
        val compact = text.filterNot(Char::isWhitespace)
        if (compact.length == 64 && isHex(compact)) return compact
        require(text.isNotBlank()) { "请填写电脑端配对令牌" }
        require(text.none { it.isWhitespace() || it.isISOControl() } && !masked(text) && "://" !in text) {
            "请复制完整令牌或配对 JSON，检查是否有空格或省略号"
        }
        return text
    }

    private fun masked(text: String) = "…" in text || "..." in text || '•' in text || text.all { it == '*' }

    fun json(raw: String): JSONObject {
        require(raw.length <= MAX_INPUT) { "配对信息过长，请只复制配对 JSON" }
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "请粘贴完整的配对 JSON" }
        // Desktop startup banners can surround a single payload. JSON exceptions can echo the whole input.
        val reader = JSONTokener(raw.substring(start, end + 1))
        return try {
            val obj = reader.nextValue() as? JSONObject
            require(obj != null && reader.nextClean() == 0.toChar())
            obj
        } catch (_: Exception) {
            throw IllegalArgumentException("无法解析配对信息，请只复制一份完整的配对 JSON")
        }
    }

    fun secret(obj: JSONObject): String {
        val value = (obj.opt("token") as? String)?.trim()
        require(!value.isNullOrEmpty() && value.none(Char::isISOControl)) { "配对 JSON 需要非空的文本令牌（token）" }
        require(!masked(value)) { "请复制包含完整令牌的配对 JSON" }
        return value
    }
}
