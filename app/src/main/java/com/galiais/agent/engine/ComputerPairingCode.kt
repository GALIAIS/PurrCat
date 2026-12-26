package com.galiais.agent.engine

import org.json.JSONObject

/** A scanned ticket lives only until confirmation. Never put it in saved state, logs or the host draft. */
internal class ComputerPairingCode private constructor(
    val name: String,
    val address: String,
    val port: Int,
    val pairId: String,
    private val pin: String,
    private val ticket: String,
) {
    val usb get() = address == "127.0.0.1"

    fun request() = jsonOf("action" to "qr_pair", "address" to address, "port" to port,
        "pairId" to pairId, "tlsFingerprint" to pin, "ticket" to ticket)

    companion object {
        private val hex = Regex("[0-9A-Fa-f]{64}")
        private const val INVALID = "配对码无效，请扫描电脑端当前显示的二维码"

        fun parseOrNull(raw: String): ComputerPairingCode? {
            if (!raw.trimStart().startsWith("{") || raw.length > 2048) return null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (obj.opt("kind") != "purrcat-pair-v1") return null
            val address = obj.opt("address") as? String ?: error(INVALID)
            val port = obj.opt("port") as? Int ?: error(INVALID)
            val pair = obj.opt("pairId") as? String ?: error(INVALID)
            val pin = obj.opt("tlsFingerprint") as? String ?: error(INVALID)
            val ticket = obj.opt("ticket") as? String ?: error(INVALID)
            val octets = address.split('.')
            val lan = octets.size == 4 && octets.all {
                val n = it.toIntOrNull()
                n != null && n in 0..255 && it == n.toString()
            } && (octets[0] == "10" || address.startsWith("192.168.") ||
                (octets[0] == "172" && octets[1].toInt() in 16..31))
            require((lan || address == "127.0.0.1") && port in 1..65535 && pair.isNotBlank() &&
                pair.length <= 128 && hex.matches(ticket) && (hex.matches(pin) || (!lan && pin.isEmpty()))) { INVALID }
            val name = (obj.opt("name") as? String).orEmpty().filter {
                !it.isISOControl() && it.category != CharCategory.FORMAT
            }.take(48).trim().ifEmpty { "我的电脑" }
            return ComputerPairingCode(name, address, port, pair, pin, ticket)
        }
    }
}
