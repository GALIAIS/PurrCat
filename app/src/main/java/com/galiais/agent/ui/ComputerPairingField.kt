package com.galiais.agent.ui

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.galiais.agent.engine.ComputerPairingInput

// Spaces are display-only so moving the cursor or fixing a digit never changes the credential.
private val groupedHex = VisualTransformation { input ->
    val grouped = input.text.chunked(8).joinToString(" ")
    TransformedText(AnnotatedString(grouped), object : OffsetMapping {
        override fun originalToTransformed(offset: Int) = (offset + offset / 8).coerceAtMost(grouped.length)
        override fun transformedToOriginal(offset: Int) = offset - offset / 9
    })
}

@Composable
internal fun ComputerPairingField(
    value: String,
    label: String,
    enabled: Boolean,
    problem: String?,
    onInput: (String) -> Unit,
    onError: (String) -> Unit,
    importing: Boolean = false,
) {
    val context = LocalContext.current
    var reveal by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { reveal = false }
    val json = importing && ('{' in value || '}' in value)
    val hex = ComputerPairingInput.isHex(value)
    val visible = reveal && enabled && !json && problem == null
    val hint = when {
        json -> "下一步核对电脑和连接方式"
        value.isEmpty() -> if (importing) "支持纯令牌和配对 JSON" else "默认 64 位。粘贴配对 JSON 时只提取令牌"
        value.length == 32 && hex -> "32 / 64 位 · 请核对是否误填了配对 ID"
        value.length == 64 && hex -> "64 / 64 位 · 格式正确"
        hex && value.length < 64 -> "${value.length} / 64 位 · 支持自定义令牌"
        value.length == 64 -> "64 位 · 含非十六进制字符，请核对自定义令牌"
        else -> "已输入 ${value.length} 位 · 默认 64 位，支持自定义令牌"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GaliaisTextField(
            value = value, enabled = enabled, label = { Text(label) },
            onValueChange = {
                if (it.isEmpty() || it.length > value.length + 1 || '{' in it) reveal = false
                onInput(it)
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            visualTransformation = when {
                !visible -> PasswordVisualTransformation()
                hex -> groupedHex
                else -> VisualTransformation.None
            },
            singleLine = !visible, maxLines = if (visible) 6 else 1, isError = problem != null,
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
        )
        Text(problem ?: hint, style = SolTheme.typography.bodySmall, color = if (problem == null) G.inkMuted else G.danger)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CompactActionButton(if (importing) "从剪贴板粘贴" else "粘贴令牌", enabled = enabled, tonal = true, onClick = {
                reveal = false
                // Only read plain text on a user gesture. Never follow a clipboard URI.
                val text = try {
                    context.getSystemService(ClipboardManager::class.java)?.primaryClip
                        ?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                } catch (_: SecurityException) { null }
                if (text.isNullOrBlank()) onError("无法读取剪贴板文本，请在输入框内粘贴")
                else onInput(text)
            })
            if (value.isNotEmpty() && !json && problem == null) {
                CompactActionButton(if (visible) "隐藏" else "显示", enabled = enabled, onClick = { reveal = !visible })
            }
            if (value.isNotEmpty() || problem != null) {
                CompactActionButton("清空", enabled = enabled, onClick = { reveal = false; onInput("") })
            }
        }
    }
}
