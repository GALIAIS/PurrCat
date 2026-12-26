package com.galiais.agent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.galiais.agent.engine.ComputerPairingCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ComputerPairingDialog(
    code: ComputerPairingCode,
    connect: suspend (ComputerPairingCode) -> String,
    onConnected: (String) -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(code) { mutableStateOf(false) }
    var failure by remember(code) { mutableStateOf<String?>(null) }
    val route = if (code.usb) "USB 直连" else "加密局域网 · ${code.address}:${code.port}"
    GaliaisConfirmDialog(
        title = if (failure == null) "连接这台电脑？" else "连接未完成",
        message = "${code.name}\n$route\n\n" + (failure ?: "请确认二维码来自你的电脑。连接后不会自动操控桌面。"),
        confirmText = when {
            busy -> "验证中…"
            failure != null -> "重新扫码"
            else -> "连接"
        },
        confirmEnabled = !busy,
        dismissText = if (busy) null else "取消",
        onDismiss = { if (!busy) onDismiss() },
        onConfirm = {
            if (failure != null) onRescan()
            else if (!busy) {
                busy = true
                scope.launch {
                    try {
                        onConnected(connect(code))
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        failure = e.message?.take(160) ?: "请在电脑上换码后重试"
                    } finally {
                        busy = false
                    }
                }
            }
        },
    )
}
