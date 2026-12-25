package com.galiais.agent.ui

import org.commonmark.node.Node

/**
 * Markdown 解析与渲染防爆熔断护栏与流式增量块切分记忆器。
 *
 * 1. [sanitizeMarkdownNesting]：防止超深嵌套引用（`> > > ...` 超过 14 层）导致 CommonMark 或 Compose 递归栈与测量爆炸；
 * 2. [TableHealthVerdict] / [evaluateTableHealth]：检测超大/畸形表格（过多单元格或大量空单元格），避免主线程一次性构建上千个 Text 节点掉帧；
 * 3. [StreamingMarkdownSplitMemo]：流式输出单调追加时跳过已冻结的前缀块，仅增量扫描末尾活跃块，将每帧切分复杂度从 O(N) 降至 O(1)。
 */
internal object MarkdownGuards {
    const val MAX_NESTING_DEPTH = 14
    const val MAX_TABLE_CELLS = 480
    const val MAX_TABLE_ROWS = 120
    const val MAX_EMPTY_TABLE_CELLS = 160
    const val MAX_SINGLE_DOC_CHARS = 180_000

    /** 将超出 [maxDepth] 层的连续引用前缀 `> > ...` 折平至安全深度，保留正文内容不丢失。 */
    fun sanitizeMarkdownNesting(markdown: String, maxDepth: Int = MAX_NESTING_DEPTH): String {
        if (markdown.length < maxDepth * 2 || '>' !in markdown) return markdown
        var needsFix = false
        var lineStart = 0
        val len = markdown.length
        while (lineStart < len) {
            var lineEnd = markdown.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = len
            if (countLeadingQuoteMarkers(markdown, lineStart, lineEnd) > maxDepth) {
                needsFix = true
                break
            }
            lineStart = lineEnd + 1
        }
        if (!needsFix) return markdown

        val out = StringBuilder(markdown.length)
        var inFence = false
        var fenceChar = ' '
        var fenceLen = 0
        lineStart = 0
        while (lineStart < len) {
            var lineEnd = markdown.indexOf('\n', lineStart)
            val hasNewline = lineEnd >= 0
            if (lineEnd < 0) lineEnd = len
            val line = markdown.substring(lineStart, lineEnd)
            val trimmedStart = line.trimStart()
            if (!inFence && (trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~"))) {
                val ch = trimmedStart[0]
                val run = trimmedStart.takeWhile { it == ch }.length
                if (ch == '~' || '`' !in trimmedStart.substring(run)) {
                    inFence = true
                    fenceChar = ch
                    fenceLen = run
                }
                out.append(line)
            } else if (inFence) {
                if (trimmedStart.startsWith(fenceChar) && trimmedStart.takeWhile { it == fenceChar }.length >= fenceLen &&
                    trimmedStart.dropWhile { it == fenceChar }.isBlank()
                ) {
                    inFence = false
                }
                out.append(line)
            } else {
                val depth = countLeadingQuoteMarkers(markdown, lineStart, lineEnd)
                if (depth > maxDepth) {
                    var pos = lineStart
                    var kept = 0
                    while (pos < lineEnd && kept < maxDepth) {
                        while (pos < lineEnd && (markdown[pos] == ' ' || markdown[pos] == '\t')) pos++
                        if (pos < lineEnd && markdown[pos] == '>') {
                            kept++
                            pos++
                            if (pos < lineEnd && markdown[pos] == ' ') pos++
                        } else break
                    }
                    // 跳过剩余多余的 `>` 标记，只保留安全深度前缀与真实正文
                    var bodyPos = pos
                    while (bodyPos < lineEnd) {
                        var probe = bodyPos
                        while (probe < lineEnd && (markdown[probe] == ' ' || markdown[probe] == '\t')) probe++
                        if (probe < lineEnd && markdown[probe] == '>') {
                            bodyPos = probe + 1
                            if (bodyPos < lineEnd && markdown[bodyPos] == ' ') bodyPos++
                        } else break
                    }
                    repeat(maxDepth) { out.append("> ") }
                    out.append(markdown, bodyPos, lineEnd)
                } else {
                    out.append(line)
                }
            }
            if (hasNewline) out.append('\n')
            lineStart = lineEnd + 1
        }
        return out.toString()
    }

    private fun countLeadingQuoteMarkers(text: String, start: Int, end: Int): Int {
        var i = start
        var count = 0
        while (i < end) {
            while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
            if (i < end && text[i] == '>') {
                count++
                i++
            } else {
                break
            }
        }
        return count
    }

    enum class TableHealthVerdict { OK, TOO_MANY_ROWS, TOO_MANY_CELLS, TOO_MANY_EMPTY_CELLS }

    fun evaluateTableHealth(
        rowCount: Int,
        totalCells: Int,
        emptyCells: Int,
    ): TableHealthVerdict = when {
        rowCount > MAX_TABLE_ROWS -> TableHealthVerdict.TOO_MANY_ROWS
        totalCells > MAX_TABLE_CELLS -> TableHealthVerdict.TOO_MANY_CELLS
        emptyCells > MAX_EMPTY_TABLE_CELLS && emptyCells * 2 >= totalCells -> TableHealthVerdict.TOO_MANY_EMPTY_CELLS
        else -> TableHealthVerdict.OK
    }
}

internal fun extractRawText(node: Node): String {
    val sb = StringBuilder()
    fun walk(n: Node) {
        when (n) {
            is org.commonmark.node.Text -> sb.append(n.literal)
            is org.commonmark.node.Code -> sb.append(n.literal)
            is org.commonmark.node.SoftLineBreak, is org.commonmark.node.HardLineBreak -> sb.append(' ')
        }
        var c = n.firstChild
        while (c != null) {
            walk(c)
            c = c.next
        }
    }
    walk(node)
    return sb.toString()
}

/**
 * 流式 Markdown 前缀增量块记忆器：
 * 当流式文本单调增长（`text.startsWith(frozenPrefix)`）时，直接复用已冻结的前缀块列表，
 * 仅对末尾新增片段执行 `splitStreamingMarkdownBlocks`，消除长回复每 48ms 的全量 O(N) 重扫描。
 */
internal class StreamingMarkdownSplitMemo {
    private var lastText: String = ""
    private var frozenPrefixLength: Int = 0
    private var frozenBlocks: List<String> = emptyList()
    private var lastResult: StreamingMarkdownSplit = StreamingMarkdownSplit(emptyList(), "")

    fun split(text: String): StreamingMarkdownSplit {
        if (text == lastText) return lastResult
        if (frozenPrefixLength > 0 && text.length >= frozenPrefixLength &&
            text.regionMatches(0, lastText, 0, frozenPrefixLength)
        ) {
            val tailSlice = text.substring(frozenPrefixLength)
            val tailSplit = splitStreamingMarkdownBlocks(tailSlice)
            if (tailSplit.frozenBlocks.isNotEmpty()) {
                val combined = ArrayList<String>(frozenBlocks.size + tailSplit.frozenBlocks.size)
                combined.addAll(frozenBlocks)
                combined.addAll(tailSplit.frozenBlocks)
                frozenBlocks = combined
                frozenPrefixLength = text.length - tailSplit.liveTail.length
            }
            lastText = text
            lastResult = StreamingMarkdownSplit(frozenBlocks, tailSplit.liveTail)
            return lastResult
        }
        val full = splitStreamingMarkdownBlocks(text)
        lastText = text
        frozenBlocks = full.frozenBlocks
        frozenPrefixLength = if (full.frozenBlocks.isNotEmpty()) {
            (text.length - full.liveTail.length).coerceAtLeast(0)
        } else 0
        lastResult = full
        return full
    }
}
