package com.galiais.agent.engine.mobile

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

internal fun persistMobileShot(root: File, cache: File, jpeg: ByteArray): Pair<String?, File> {
    val guestDir = "/home/agent/.galiais/mobile-shots"
    fun save(directory: File): File {
        directory.mkdirs()
        val out = File.createTempFile("shot-", ".jpg", directory)
        try {
            out.writeBytes(jpeg)
            out.setReadable(false, false)
            out.setReadable(true, true)
            check(out.canRead()) { "无法读取已保存的截图" }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        directory.listFiles { f -> f != out && f.isFile && f.name.endsWith(".jpg") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(29)
            ?.forEach { it.delete() }
        return out
    }
    return try {
        val out = save(File(root, guestDir.removePrefix("/")))
        "$guestDir/${out.name}" to out
    } catch (_: Exception) {
        null to save(File(cache, "mobile-shots"))
    }
}

internal suspend fun rotateRecordings(directory: File, newest: File, remove: suspend (List<File>) -> Unit = { files ->
    files.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
}) {
    val previous = checkNotNull(directory.listFiles { file ->
        file != newest && file.name.startsWith("rec-") && file.extension == "mp4" &&
            java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }) { "无法读取录屏目录" }
    val expired = previous.sortedByDescending { it.lastModified() }.drop(9)
    if (expired.isNotEmpty()) remove(expired)
}

internal suspend fun <T> withRecordingCleanup(cleanup: suspend () -> Unit, record: suspend () -> T): T =
    try { record() } finally { withContext(NonCancellable) { cleanup() } }
