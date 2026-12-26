package com.galiais.agent.engine.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.galiais.agent.quote
import java.io.DataInputStream
import java.io.Closeable
import java.util.UUID

internal class MobileDisplaySession private constructor(
    val id: Int,
    val sessionId: String,
    val backend: MobileBackendKind,
    private val socket: LocalSocket,
) : Closeable {
    @Volatile var target: MobilePreviewTarget? = null
        private set

    fun launched(packageName: String) {
        target = MobilePreviewTarget(id, sessionId, packageName, backend)
    }

    // The engine holds its driver mutex across each complete request and response.
    private fun request(command: Char): ByteArray? = try {
        socket.outputStream.write(command.code)
        DataInputStream(socket.inputStream).readDisplayFrame()
    } catch (failure: Exception) {
        // A timeout or a short read leaves the stream unframed. Never reuse it.
        close()
        throw IllegalStateException("副屏连接中断，请重新启动目标应用", failure)
    }

    fun preview(first: Boolean): ByteArray? = request(if (first) 'P' else 'N')

    fun screenshot(): Bitmap {
        val bytes = request('S') ?: error("副屏暂时没有画面，请重试")
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("副屏图像无效")
    }

    @Volatile var closed = false
        private set

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        fun supported(backend: MobileBackendKind) =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU)

        suspend fun start(
            backend: MobileBackendKind,
            apkPath: String,
            launch: suspend (String) -> Unit,
        ): MobileDisplaySession {
            check(supported(backend)) { "当前系统或驱动不支持独立副屏" }
            val sessionId = UUID.randomUUID().toString()
            val name = "galiais-display-$sessionId"
            val server = LocalServerSocket(name)
            try {
                // Root 单次命令结束会回收整个进程组。副屏服务由会话套接字管理，断开时释放。
                val launcher = if (backend == MobileBackendKind.ROOT) "/system/bin/setsid " else ""
                launch(
                    "CLASSPATH=${quote(apkPath)} ${launcher}/system/bin/app_process /system/bin " +
                        "com.galiais.agent.engine.mobile.MobileDisplayHost $name </dev/null >/dev/null 2>&1 &",
                )
                val wait = StructPollfd().apply { fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                check(Os.poll(arrayOf(wait), 8000) > 0) { "副屏服务未启动，请检查 Root 或 Shizuku 授权" }
                val socket = server.accept()
                try {
                    check(socket.peerCredentials.uid in setOf(0, 2000)) { "副屏服务身份无效" }
                    socket.soTimeout = 8000
                    val input = DataInputStream(socket.inputStream)
                    val id = input.readInt()
                    if (id < 0) error("无法创建独立副屏：" + input.readUTF())
                    check(id > 0) { "系统未分配独立副屏" }
                    return MobileDisplaySession(id, sessionId, backend, socket)
                } catch (e: Throwable) { socket.close(); throw e }
            } finally { server.close() }
        }
    }
}
