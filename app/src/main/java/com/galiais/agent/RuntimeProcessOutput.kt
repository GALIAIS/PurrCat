package com.galiais.agent

import java.io.Reader

internal fun readRuntimeStatusLine(input: Reader): String? {
    val line = StringBuilder()
    while (true) {
        val value = input.read()
        if (value < 0) return if (line.isEmpty()) null else error("运行环境状态消息被截断")
        if (value == 10) return line.toString()
        check(line.length < 65536) { "运行环境状态消息过长" }
        line.append(value.toChar())
    }
}
internal fun diagnosticTail(input: Reader): String {
    val tail = StringBuilder()
    val buffer = CharArray(4096)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return tail.toString()
        tail.append(buffer, 0, count)
        if (tail.length > 16384) tail.delete(0, tail.length - 16384)
    }
}
