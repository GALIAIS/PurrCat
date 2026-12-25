package com.galiais.agent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.ui.browser.InAppBrowserSheet

internal class ChatBrowserCallbacks(
    val onInsertToComposer: (text: String, images: List<ImageAttachment>) -> Unit,
    val onSendToChat: (text: String, images: List<ImageAttachment>) -> Unit,
)

internal class ChatBrowserBridge {
    var active by mutableStateOf<ChatBrowserCallbacks?>(null)
}

internal val LocalChatBrowserBridge = staticCompositionLocalOf<ChatBrowserBridge?> { null }

/**
 * 手机端全功能内置浏览器入口（兼容旧 `LivePreviewSheet` 调用点）：
 * 委托至 [InAppBrowserSheet]，保留本地 Linux VM 端口扫描与自动隧道能力，
 * 并完整支持多标签、可视化批注、实时样式微调、WebMCP、DevTools 与 Agent 双向操控。
 */
@Composable
fun LivePreviewSheet(
    app: GaliaisApplication,
    initialPort: Int? = null,
    initialUrl: String? = null,
    onInsertToComposer: ((text: String, images: List<ImageAttachment>) -> Unit)? = null,
    onSendToChat: ((text: String, images: List<ImageAttachment>) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    InAppBrowserSheet(
        app = app,
        initialPort = initialPort,
        initialUrl = initialUrl,
        onInsertToComposer = onInsertToComposer,
        onSendToChat = onSendToChat,
        onDismiss = {
            app.inAppBrowser.setVisible(false)
            onDismiss()
        },
    )
}
