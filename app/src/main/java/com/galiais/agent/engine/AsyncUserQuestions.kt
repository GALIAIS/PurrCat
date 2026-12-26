package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/** Async questions arrive on agentMessage items, independently of server RPC requests. */
fun parseAsyncUserQuestions(raw: JSONArray?): List<Question> = raw?.objects().orEmpty().mapIndexedNotNull { index, q ->
    val title = q.str("title") ?: q.str("question") ?: return@mapIndexedNotNull null
    if (title.isBlank()) return@mapIndexedNotNull null
    val options = q.arr("options")
    val labels = mutableListOf<String>()
    val descriptions = mutableListOf<String>()
    for (i in 0 until options.length()) {
        val option = options.opt(i)
        val label = when (option) {
            is String -> option
            is JSONObject -> option.str("label") ?: option.str("title")
            else -> null
        }?.takeIf { it.isNotBlank() } ?: continue
        if (label in labels) continue
        labels += label
        descriptions += (option as? JSONObject)?.str("description").orEmpty()
    }
    Question(id = q.str("id") ?: "q_$index", header = q.optString("header"), text = title,
        options = labels, allowOther = true, secret = q.optBoolean("isSecret", false),
        optionDescriptions = descriptions, multiSelect = q.optBoolean("multiSelect", false))
}

/** Missing metadata uses the session directory. A known non-local or ambiguous origin must not. */
@androidx.compose.runtime.Immutable
data class MessageFileEnvironment(val localDirectory: String?)

private fun JSONObject.messageFileEnvironment(): MessageFileEnvironment? {
    if (isNull("fileEnvironment")) return null
    val origin = optJSONObject("fileEnvironment")
    if (origin?.opt("environmentId") != "local") return MessageFileEnvironment(null)
    val directory = if (!origin.isNull("cwd")) origin.opt("cwd") else {
        origin.optJSONArray("workspaceRoots")?.takeIf { it.length() == 1 }?.opt(0)
    }
    return MessageFileEnvironment((directory as? String)?.takeIf {
        it.startsWith('/') && !it.startsWith("//") && it.length <= 4096 && it.none(Char::isISOControl)
    })
}

fun codexAgentMessage(item: JSONObject, live: Boolean): TimelineItem.AgentMessage = TimelineItem.AgentMessage(
    id = item.optString("id"), text = item.optString("text"),
    fileEnvironment = item.messageFileEnvironment(),
    streaming = live && item.str("delivery") != "async", phase = item.str("phase"),
    delivery = item.str("delivery"), questions = parseAsyncUserQuestions(item.optJSONArray("questions")),
    timestampMs = parseTimestampMs(item.opt("completedAtMs")) ?: parseTimestampMs(item.opt("startedAtMs")) ?: parseTimestampMs(item.opt("timestamp")),
)

fun formatAsyncQuestionAnswer(questions: List<Question>, answers: Map<String, List<String>>): String {
    require(questions.isNotEmpty()) { "提问内容已失效" }
    require(answers.keys.all { key -> questions.any { it.id == key } }) { "回答与当前问题不匹配" }
    return questions.joinToString("\n\n") { question ->
        val values = answers[question.id].orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(values.isNotEmpty()) { "请回答所有问题" }
        require(question.multiSelect || values.size == 1) { "此问题只能选择一个回答" }
        "${question.text}\n回答：${values.joinToString("；")}"
    }
}
