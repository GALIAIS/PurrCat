package com.galiais.agent.ui

import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.messageImages
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

private val imageExtension = Regex("""\.(?:png|jpe?g|gif|webp|bmp|heic|heif|avif)$""", RegexOption.IGNORE_CASE)

// Android's JSONTokener descends recursively. Bound both depth and object count before parsing.
internal fun toolJson(text: String, limit: Int = 32_768): Any? {
    if (text.length > limit || text.firstOrNull { !it.isWhitespace() } !in listOf('{', '[')) return null
    var quote: Char? = null
    var escaped = false
    var depth = 0
    var nodes = 0
    for (c in text) {
        if (quote != null) {
            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == quote) quote = null
        } else when (c) {
            '"', '\'' -> quote = c
            '[', '{' -> if (++depth > 32 || ++nodes > 4096) return null
            ']', '}' -> if (--depth < 0) return null
            ',' -> if (++nodes > 4096) return null
        }
    }
    if (depth != 0 || quote != null) return null
    return runCatching { JSONTokener(text).nextValue() }.getOrNull()
}

// Escape literal path characters only for file tools. Markdown and file: links already use URL syntax.
private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
internal fun toolLocalImage(raw: String, requireExtension: Boolean): MessageImage? {
    if (raw.isBlank() || raw == "null" || raw.length > 4096 || raw.any { it.isISOControl() }) return null
    val src = if (scheme.containsMatchIn(raw)) raw else raw.replace("%", "%25").replace("#", "%23")
    val name = parseFileLinkTarget(src)?.first?.substringAfterLast('/') ?: return null
    if (name.isEmpty() || (requireExtension && !imageExtension.containsMatchIn(name))) return null
    return MessageImage(src, name = name)
}

/** Called only for expanded image operations. Never interpret shell output or prose as image addresses. */
internal fun toolImages(kind: ToolCallKind, input: String, output: String?): List<MessageImage> {
    if (kind != ToolCallKind.IMAGE && kind != ToolCallKind.READ_FILE) return emptyList()
    val images = linkedMapOf<String, MessageImage>()
    val read = kind == ToolCallKind.READ_FILE
    fun add(raw: String?, explicitPath: Boolean = false) {
        if (raw == null || images.size >= 6) return
        val src = raw.trim()
        if (src.isEmpty() || src == "null") return
        if (src.startsWith("data:image/", true)) {
            if (!read && src.length <= 12 * 1024 * 1024) images.putIfAbsent(src, MessageImage(src))
            return
        }
        if (src.length > 4096 || src.any { it.isISOControl() }) return
        val remote = src.startsWith("https://", true) || src.startsWith("http://", true)
        if (remote && (read || !explicitPath)) return
        val image = if (remote) MessageImage(src, name = src.substringBefore('?').substringBefore('#').substringAfterLast('/').ifBlank { "图片" })
            else toolLocalImage(src, requireExtension = read || !explicitPath) ?: return
        images.putIfAbsent(image.source, image)
    }
    fun collect(value: Any?, depth: Int = 0) {
        if (depth > 5 || images.size >= 6) return
        when (value) {
            is String -> {
                val json = toolJson(value, if (read) 32_768 else 12 * 1024 * 1024)
                if (json != null) collect(json, depth + 1)
                else if (value.trimStart().firstOrNull() !in listOf('{', '[')) add(value)
            }
            is JSONArray -> for (i in 0 until minOf(16, value.length())) collect(value.opt(i), depth + 1)
            is JSONObject -> {
                val structured = value.optJSONObject("structuredContent")
                if (!read && structured != null) {
                    collect(structured, depth + 1)
                    // MCP can repeat the same screenshot as base64 in content.
                    if (images.isNotEmpty() && (structured.has("imagePath") || structured.has("image_path"))) return
                }
                for (key in listOf("imagePath", "image_path", "path", "file_path", "filePath", "Path", "TargetFile")) {
                    add(value.opt(key) as? String, true)
                }
                if (read) return
                if (value.opt("type") in listOf("image", "input_image", "image_url", "localImage") || value.has("base64")) {
                    messageImages(listOf(value)).forEach { add(it.source, true) }
                }
                add(value.opt("url") as? String, true)
                add(value.opt("image_url") as? String, true)
                for (key in listOf("result", "content", "images", "image_url", "params", "text")) {
                    collect(value.opt(key), depth + 1)
                }
            }
        }
    }
    if (!read) collect(output)
    if (images.isEmpty()) collect(input)
    return images.values.toList()
}
