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

fun codexAgentMessage(item: JSONObject, live: Boolean): TimelineItem.AgentMessage = TimelineItem.AgentMessage(
    id = item.optString("id"), text = item.optString("text"),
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
