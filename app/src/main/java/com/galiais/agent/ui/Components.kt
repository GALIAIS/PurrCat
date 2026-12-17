package com.galiais.agent.ui

import com.galiais.agent.ui.ds.planScrollableTabWidths
import com.galiais.agent.ui.ds.solScrollableTabEdgeFade
import com.galiais.agent.ui.ds.drawSolTabPillIndicator
import com.galiais.agent.ui.ds.SolVariableTabGeometry
import com.galiais.agent.ui.ds.rememberTabScroll
import com.galiais.agent.ui.ds.rememberTabIndicator
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.SolSpacing
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ds.SolAnimatedSingleLineText
import com.galiais.agent.ui.ds.SolBadgeLabel
import com.galiais.agent.ui.ds.SolButtonLayout
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCheckbox
import com.galiais.agent.ui.ds.SolCheckboxVisual
import com.galiais.agent.ui.ds.SolChip
import com.galiais.agent.ui.ds.SolChipStyle
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolLabeledButton
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolPageFrame
import com.galiais.agent.ui.ds.SolProgressArc
import com.galiais.agent.ui.ds.SolRadio
import com.galiais.agent.ui.ds.SolRadioVisual
import com.galiais.agent.ui.ds.SolSearchField
import com.galiais.agent.ui.ds.SolSettingsLink
import com.galiais.agent.ui.ds.SolSettingsToggle
import com.galiais.agent.ui.ds.SolSlider
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolSwitch
import com.galiais.agent.ui.ds.SolSwitchVisual
import com.galiais.agent.ui.ds.SolTagAction
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.computeVariableSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.resolveSolPopoverSurfaceTokens
import com.galiais.agent.ui.ds.resolveSolSegmentedTokens
import com.galiais.agent.ui.ds.solAnimatedSurface
import com.galiais.agent.ui.ds.solFieldIdleFill
import com.galiais.agent.ui.ds.solPressScale
import kotlin.math.roundToInt

/** 标记当前处于浮层容器（底部抽屉、对话框、悬浮气泡或父卡片内部），子卡片自动降级为轻填充细框以保持清晰扁平层级。 */
val LocalFlatCardContext = compositionLocalOf { false }

/**
 * 扁平无阴影卡片：通过表面色阶与精细描边区分层级（零投影、零假高光、零硬影偏移）。
 * 显式传入 [background] 时视为语义着色卡片；在抽屉/弹窗/父卡片内自动切换为柔和内嵌层。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable @UiComposable
fun CrispCard(
    modifier: Modifier = Modifier,
    radius: Dp = Dp.Unspecified,
    background: Color = Color.Unspecified,
    borderColor: Color = Color.Unspecified,
    padding: PaddingValues? = null,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
    flat: Boolean = LocalFlatCardContext.current,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    verticalSpacing: Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = D
    SolSurface(
        modifier = modifier.fillMaxWidth(),
        shape = if (radius != Dp.Unspecified) d.shape(radius) else null,
        groupPosition = groupPosition,
        borderColor = borderColor,
        flat = flat,
        contentPadding = padding ?: PaddingValues(horizontal = d.space(14.dp), vertical = d.space(12.dp)),
        containerColor = background,
        onClick = onClick,
        onLongClick = onLongClick,
        verticalSpacing = verticalSpacing,
        content = content,
    )
}

internal val GaliaisColors.hairlineColor: Color
    get() = border.copy(alpha = if (dark) 0.82f else 0.72f)

@Composable @UiComposable
fun Hairline(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = D.hairline,
        color = G.hairlineColor,
    )
}

/** 页头下的极细分隔线。 */
@Composable
fun HeaderDivider() {
    Hairline()
}

/** 固定 2dp 高度的顶栏底部分隔/加载槽位：对极短加载防抖 160ms，彻底杜绝进页瞬间闪出进度条与页面抖动。 */
@Composable
fun HeaderProgressSlot(loading: Boolean, modifier: Modifier = Modifier) {
    val showBar = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (loading) {
            kotlinx.coroutines.delay(160)
            showBar.value = true
        } else {
            showBar.value = false
        }
    }
    Box(modifier.fillMaxWidth().height(2.dp), contentAlignment = Alignment.BottomCenter) {
        HeaderDivider()
        if (showBar.value) {
            GaliaisProgressBar(modifier = Modifier.fillMaxWidth(), thin = true)
        }
    }
}

/** 统一语义状态枚举（方案 A：FA7 Pro+ / Pro 双层 Duotone 极简微章，形状 + 语义图标 + 柔和色阶协同表达）。 */
enum class StatusVisual {
    RUNNING,
    SUCCESS,
    WARNING,
    DANGER,
    STOPPED,
    SKIPPED,
    PENDING,
}

/** Duotone 轨道微弧旋转 / 真实进度环：progress 非空时按真实比例绘制，为空时采用全局 60 FPS VSync 锁相硬件图层旋转（0 Canvas 重绘，失焦/退后台自动 0Hz）。 */
@Composable
fun StatusProgressArc(
    color: Color,
    size: Dp = 14.dp,
    progress: Float? = null,
    strokeWidth: Dp = 1.9.dp,
    modifier: Modifier = Modifier,
) {
    SolProgressArc(color, size, progress, strokeWidth, modifier)
}

/** 统一 Duotone 语义状态微章（无边框轻盈嵌入行内、列表与胶囊）。 */
@Composable
fun StatusGlyph(
    visual: StatusVisual,
    color: Color,
    size: Dp = 15.dp,
    progress: Float? = null,
    modifier: Modifier = Modifier,
) {
    when (visual) {
        StatusVisual.RUNNING -> StatusProgressArc(
            color = color,
            size = (size - 1.dp).coerceAtLeast(10.dp),
            progress = progress,
            strokeWidth = if (size <= 13.dp) 1.7.dp else 1.9.dp,
            modifier = modifier,
        )
        StatusVisual.SUCCESS -> SolIcon(GaliaisIcons.CheckCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.WARNING -> SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.DANGER -> SolIcon(GaliaisIcons.XCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.STOPPED -> SolIcon(GaliaisIcons.PowerOff, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.SKIPPED -> SolIcon(GaliaisIcons.MinusCircle, contentDescription = null, tint = color, modifier = modifier.size(size))
        StatusVisual.PENDING -> SolIcon(GaliaisIcons.CirclePending, contentDescription = null, tint = color, modifier = modifier.size(size))
    }
}

/** 语义状态徽章：与当前按钮圆角体系同频，柔和浅底 + 0.65dp 细边 + Duotone 微章或进度环 + 文本。 */
@Composable
fun StatusBadge(
    label: String,
    visual: StatusVisual,
    color: Color,
    background: Color,
    progress: Float? = null,
    textColor: Color = color,
    borderAlpha: Float = 0.20f,
    modifier: Modifier = Modifier,
) {
    val shape = D.chipShape
    val showBorder = background == G.surface || background == G.surfaceSubtle
    val resolvedAlpha = if (G.dark) (borderAlpha + 0.08f).coerceAtMost(0.45f) else borderAlpha
    Row(
        modifier = modifier
            .clip(shape)
            .background(background)
            .let { if (showBorder) it.border(D.hairline, G.border.copy(alpha = resolvedAlpha + 0.35f), shape) else it }
            .padding(horizontal = 8.5.dp, vertical = 3.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        StatusGlyph(visual = visual, color = color, size = 13.dp, progress = progress)
        Text(
            text = label,
            style = SolTheme.typography.labelSmall,
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 图表图例专用圆角色条（替代孤立小圆点，与分段进度条语言呼应）。 */
@Composable
fun ColorSwatchPill(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.width(10.dp).height(5.dp).clip(RoundedCornerShape(999.dp)).background(color))
}

/** 兼容旧调用的运行态微弧指示器（已升级为 Duotone 细轨道旋转环，不再是闪烁圆点）。 */
@Composable
fun PulsingDot(color: Color, size: Dp = 7.dp) {
    StatusProgressArc(
        color = color,
        size = (size + 5.dp).coerceIn(11.dp, 15.dp),
        strokeWidth = 1.75.dp,
    )
}

/**
 * 解析引擎语义强调色与不透明柔底色（`alpha == 1f`）：
 * 保证 Codex / Claude / Antigravity / Pi 及任意自定义插件引擎在全部浅/深色主题下
 * 文字与柔底色均满足 WCAG AA（≥4.5:1）对比度，且二次 `.copy(alpha=...)` 不会反相爆蓝/泛灰。
 */
internal fun resolveAgentAccentAndTint(
    engineId: String,
    rawAccentHex: Long?,
    colors: GaliaisColors,
): Pair<Color, Color> = when (engineId) {
    "codex" -> colors.codex to colors.codexTint
    "claude" -> colors.claude to colors.claudeTint
    else -> {
        val seed = rawAccentHex?.let { Color(it.toInt()) } ?: colors.accent
        val lch = ColorEngine.toOklch(seed.toArgb().toLong())
        val baseAccent = if (colors.dark) {
            if (ColorEngine.relativeLuminance(seed) >= 0.20) seed
            else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 72.0)
        } else {
            if (ColorEngine.relativeLuminance(seed) <= 0.24) seed
            else ColorEngine.tone(lch.h, lch.c, 45.0)
        }
        val tint = lerp(colors.surface, baseAccent, if (colors.dark) 0.18f else 0.11f).copy(alpha = 1f)
        val onSurface = ColorEngine.ensureTextContrast(baseAccent, colors.surface, minRatio = 4.5, preferDarker = !colors.dark)
        val accent = ColorEngine.ensureTextContrast(onSurface, tint, minRatio = 4.5, preferDarker = !colors.dark)
        accent to tint
    }
}

@Composable
fun agentAccent(engine: EngineKind): Color {
    val colors = G
    val hex = remember(engine.id) { AgentCatalog.find(engine.id)?.accentHex }
    return remember(engine.id, hex, colors) { resolveAgentAccentAndTint(engine.id, hex, colors).first }
}

@Composable
fun agentTint(engine: EngineKind): Color {
    val colors = G
    val hex = remember(engine.id) { AgentCatalog.find(engine.id)?.accentHex }
    return remember(engine.id, hex, colors) { resolveAgentAccentAndTint(engine.id, hex, colors).second }
}

@Composable
fun EngineLabel(engine: EngineKind, modifier: Modifier = Modifier) {
    val fg = agentAccent(engine)
    val bg = agentTint(engine)
    Row(
        modifier = modifier.clip(D.microShape).background(bg).padding(start = 4.dp, end = 7.dp, top = 2.5.dp, bottom = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        AgentAppIcon(engine = engine, size = 15.dp)
        Text(
            engine.label,
            style = SolTheme.typography.labelSmall,
            color = fg,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable @UiComposable
fun TagPill(
    text: String,
    modifier: Modifier = Modifier,
    fg: Color = G.inkMuted,
    bg: Color = G.surfaceSubtle,
    border: Color? = null,
    onClick: (() -> Unit)? = null,
) {
    val edge = border ?: when {
        bg == G.surface -> G.border.copy(alpha = 0.78f)
        onClick != null && bg == G.surfaceSubtle -> G.border.copy(alpha = 0.72f)
        else -> null
    }
    if (onClick == null) {
        SolBadgeLabel(
            text, modifier, fg, bg, edge, tabularNumbers = true,
            weight = FontWeight.Medium, alignment = Alignment.CenterHorizontally,
        )
    } else {
        SolTagAction(text, modifier, fg, bg, edge, onClick)
    }
}

/** 可选中的筛选芯片：与按钮同源圆角与微按压反馈，未选轻盈细边、选中语义高亮。 */
@Composable @UiComposable
fun SelectableChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    warningAccent: Boolean = false,
) {
    val tone = when {
        selected -> SolTone.Accent
        warningAccent -> SolTone.Warning
        else -> SolTone.Neutral
    }
    SolChip(
        text, onClick, modifier, selected = selected, tone = tone,
        enabled = enabled, role = role, tabularNumbers = true, style = SolChipStyle.Filter,
    )
}

@Composable @UiComposable
fun PrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    solid: Boolean = false,
) {
    val tonal = !solid && D.buttonStyle == "tonal_soft"
    SolLabeledButton(
        text, onClick, modifier, if (tonal) SolButtonVariant.Tonal else SolButtonVariant.Solid,
        SolTone.Accent, enabled, icon, SolButtonLayout.Primary,
    )
}

@Composable @UiComposable
fun SecondaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    icon: ImageVector? = null,
) {
    SolLabeledButton(
        text, onClick, modifier, SolButtonVariant.Tonal,
        if (danger) SolTone.Danger else SolTone.Neutral, enabled, icon, SolButtonLayout.Secondary,
    )
}

@Composable @UiComposable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = SolTheme.typography.labelMedium,
        color = G.inkMuted,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.25.sp,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp),
    )
}

/** 自研文本输入框语义色阶（零 Material 3 TextFieldColors 依赖）。 */
@Immutable
data class SolTextFieldColors(
    val focusedTextColor: Color,
    val unfocusedTextColor: Color,
    val disabledTextColor: Color,
    val errorTextColor: Color,
    val focusedContainerColor: Color,
    val unfocusedContainerColor: Color,
    val disabledContainerColor: Color,
    val errorContainerColor: Color,
    val cursorColor: Color,
    val errorCursorColor: Color,
    val focusedIndicatorColor: Color,
    val unfocusedIndicatorColor: Color,
    val disabledIndicatorColor: Color,
    val errorIndicatorColor: Color,
    val focusedLeadingIconColor: Color,
    val unfocusedLeadingIconColor: Color,
    val disabledLeadingIconColor: Color,
    val errorLeadingIconColor: Color,
    val focusedTrailingIconColor: Color,
    val unfocusedTrailingIconColor: Color,
    val disabledTrailingIconColor: Color,
    val errorTrailingIconColor: Color,
    val focusedLabelColor: Color,
    val unfocusedLabelColor: Color,
    val disabledLabelColor: Color,
    val errorLabelColor: Color,
    val focusedPlaceholderColor: Color,
    val unfocusedPlaceholderColor: Color,
    val disabledPlaceholderColor: Color,
    val errorPlaceholderColor: Color,
    val focusedSupportingTextColor: Color,
    val unfocusedSupportingTextColor: Color,
    val disabledSupportingTextColor: Color,
    val errorSupportingTextColor: Color,
    val focusedPrefixColor: Color,
    val unfocusedPrefixColor: Color,
    val disabledPrefixColor: Color,
    val errorPrefixColor: Color,
    val focusedSuffixColor: Color,
    val unfocusedSuffixColor: Color,
    val disabledSuffixColor: Color,
    val errorSuffixColor: Color,
)

@Composable
fun galiaisTextFieldColors(): SolTextFieldColors {
    val g = G
    val idleBorder = g.border.copy(alpha = if (g.dark) 0.90f else 0.92f)
    val disabledBorder = g.border.copy(alpha = 0.45f)
    val idleFill = g.solFieldIdleFill()
    val disabledFill = g.surfaceSubtle.copy(alpha = 0.35f)
    return SolTextFieldColors(
        focusedTextColor = g.ink,
        unfocusedTextColor = g.ink,
        disabledTextColor = g.inkSubtle,
        errorTextColor = g.ink,
        focusedContainerColor = g.surface,
        unfocusedContainerColor = idleFill,
        disabledContainerColor = disabledFill,
        errorContainerColor = idleFill,
        cursorColor = g.accent,
        errorCursorColor = g.danger,
        focusedIndicatorColor = g.accent,
        unfocusedIndicatorColor = idleBorder,
        disabledIndicatorColor = disabledBorder,
        errorIndicatorColor = g.danger,
        focusedLeadingIconColor = g.accent,
        unfocusedLeadingIconColor = g.inkMuted,
        disabledLeadingIconColor = g.inkSubtle,
        errorLeadingIconColor = g.danger,
        focusedTrailingIconColor = g.inkMuted,
        unfocusedTrailingIconColor = g.inkMuted,
        disabledTrailingIconColor = g.inkSubtle,
        errorTrailingIconColor = g.danger,
        focusedLabelColor = g.accent,
        unfocusedLabelColor = g.inkMuted,
        disabledLabelColor = g.inkSubtle,
        errorLabelColor = g.danger,
        focusedPlaceholderColor = g.inkSubtle,
        unfocusedPlaceholderColor = g.inkSubtle,
        disabledPlaceholderColor = g.inkSubtle,
        errorPlaceholderColor = g.inkSubtle,
        focusedSupportingTextColor = g.inkMuted,
        unfocusedSupportingTextColor = g.inkMuted,
        disabledSupportingTextColor = g.inkSubtle,
        errorSupportingTextColor = g.danger,
        focusedPrefixColor = g.inkMuted,
        unfocusedPrefixColor = g.inkMuted,
        disabledPrefixColor = g.inkSubtle,
        errorPrefixColor = g.inkMuted,
        focusedSuffixColor = g.inkMuted,
        unfocusedSuffixColor = g.inkMuted,
        disabledSuffixColor = g.inkSubtle,
        errorSuffixColor = g.inkMuted,
    )
}

/**
 * 统一紧凑扁平色阶文本输入框（自研原子内核，替代 56dp 冗余 Material OutlinedTextField）：
 * - 单行最小高度严格对齐 `SolControlSpec.InputMinHeight`（38dp）；
 * - 带标签时采用现代顶部置顶标签（内置于 `decorationBox` 保留完整合并语义，彻底消除 64dp 缺口割裂感）；
 * - 完整兼容多行拉伸（如 `Modifier.weight(1f)` 源码编辑器）、前后缀图标与校验文案。
 */
@Composable @UiComposable
fun GaliaisTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = SolTextRole.Body.style(),
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    prefix: (@Composable () -> Unit)? = null,
    suffix: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = D.fieldShape,
    colors: SolTextFieldColors = galiaisTextFieldColors(),
) {
    val d = D
    var focused by remember { mutableStateOf(false) }
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, LocalReducedMotion.current)
    val textColor = when {
        !enabled -> colors.disabledTextColor
        isError -> colors.errorTextColor
        focused -> colors.focusedTextColor
        else -> colors.unfocusedTextColor
    }
    val resolvedStyle = textStyle.copy(color = if (textStyle.color != Color.Unspecified) textStyle.color else textColor)
    val labelColor = when {
        !enabled -> colors.disabledLabelColor
        isError -> colors.errorLabelColor
        focused -> colors.focusedLabelColor
        else -> colors.unfocusedLabelColor
    }
    val placeholderColor = when {
        !enabled -> colors.disabledPlaceholderColor
        isError -> colors.errorPlaceholderColor
        focused -> colors.focusedPlaceholderColor
        else -> colors.unfocusedPlaceholderColor
    }
    val supportingColor = when {
        !enabled -> colors.disabledSupportingTextColor
        isError -> colors.errorSupportingTextColor
        focused -> colors.focusedSupportingTextColor
        else -> colors.unfocusedSupportingTextColor
    }
    val leadingColor = when {
        !enabled -> colors.disabledLeadingIconColor
        isError -> colors.errorLeadingIconColor
        focused -> colors.focusedLeadingIconColor
        else -> colors.unfocusedLeadingIconColor
    }
    val trailingColor = when {
        !enabled -> colors.disabledTrailingIconColor
        isError -> colors.errorTrailingIconColor
        focused -> colors.focusedTrailingIconColor
        else -> colors.unfocusedTrailingIconColor
    }
    val prefixColor = when {
        !enabled -> colors.disabledPrefixColor
        isError -> colors.errorPrefixColor
        focused -> colors.focusedPrefixColor
        else -> colors.unfocusedPrefixColor
    }
    val suffixColor = when {
        !enabled -> colors.disabledSuffixColor
        isError -> colors.errorSuffixColor
        focused -> colors.focusedSuffixColor
        else -> colors.unfocusedSuffixColor
    }
    val bgState = animateColorAsState(
        targetValue = when {
            !enabled -> colors.disabledContainerColor
            isError -> colors.errorContainerColor
            focused -> colors.focusedContainerColor
            else -> colors.unfocusedContainerColor
        },
        animationSpec = tween(dur),
        label = "gtfBg",
    )
    val borderState = animateColorAsState(
        targetValue = when {
            !enabled -> colors.disabledIndicatorColor
            isError -> colors.errorIndicatorColor
            focused -> colors.focusedIndicatorColor
            else -> colors.unfocusedIndicatorColor
        },
        animationSpec = tween(dur),
        label = "gtfBorder",
    )
    val strokeW = if (focused || isError) d.borderFocused else d.borderWidth
    val cursorColor = if (isError) colors.errorCursorColor else colors.cursorColor
    val effectiveMinLines = if (singleLine) 1 else minLines.coerceAtLeast(1)
    val effectiveMaxLines = if (singleLine) 1 else maxLines.coerceAtLeast(effectiveMinLines)
    val minFieldHeight = SolControlSpec.InputMinHeight

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .semantics {
                if (isError) error("输入有误")
                if (visualTransformation is PasswordVisualTransformation) password()
            },
        enabled = enabled,
        readOnly = readOnly,
        textStyle = resolvedStyle,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = effectiveMaxLines,
        minLines = effectiveMinLines,
        visualTransformation = visualTransformation,
        cursorBrush = SolidColor(cursorColor),
        decorationBox = { editor ->
            Layout(
                content = {
                    if (label != null) {
                        Box(Modifier.padding(start = 2.dp, bottom = 3.5.dp)) {
                            CompositionLocalProvider(LocalContentColor provides labelColor) {
                                ProvideTextStyle(SolTextRole.Caption.style().copy(color = labelColor, fontWeight = FontWeight.Medium)) {
                                    label()
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (enabled) 1f else 0.62f)
                            .solAnimatedSurface(shape, bgState, borderState, strokeW)
                            .padding(
                                start = if (leadingIcon != null) 8.dp else 11.dp,
                                end = if (trailingIcon != null) 4.dp else 11.dp,
                                top = if (singleLine) 4.dp else 6.dp,
                                bottom = if (singleLine) 4.dp else 6.dp,
                            ),
                        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (leadingIcon != null) {
                            CompositionLocalProvider(LocalContentColor provides leadingColor) {
                                Box(contentAlignment = Alignment.Center) { leadingIcon() }
                            }
                        }
                        if (prefix != null) {
                            CompositionLocalProvider(LocalContentColor provides prefixColor) {
                                ProvideTextStyle(resolvedStyle.copy(color = prefixColor)) { prefix() }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = if (singleLine) 3.dp else 2.5.dp),
                            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
                        ) {
                            if (value.isEmpty() && placeholder != null) {
                                CompositionLocalProvider(LocalContentColor provides placeholderColor) {
                                    ProvideTextStyle(resolvedStyle.copy(color = placeholderColor)) {
                                        placeholder()
                                    }
                                }
                            }
                            editor()
                        }
                        if (suffix != null) {
                            CompositionLocalProvider(LocalContentColor provides suffixColor) {
                                ProvideTextStyle(resolvedStyle.copy(color = suffixColor)) { suffix() }
                            }
                        }
                        if (trailingIcon != null) {
                            CompositionLocalProvider(LocalContentColor provides trailingColor) {
                                Box(contentAlignment = Alignment.Center) { trailingIcon() }
                            }
                        }
                    }
                    if (supportingText != null) {
                        Box(Modifier.padding(start = 2.dp, top = 3.dp)) {
                            CompositionLocalProvider(LocalContentColor provides supportingColor) {
                                ProvideTextStyle(SolTextRole.Caption.style().copy(color = supportingColor)) {
                                    supportingText()
                                }
                            }
                        }
                    }
                },
            ) { measurables, constraints ->
                val minBoxPx = minFieldHeight.roundToPx()
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                var idx = 0
                val labelP = if (label != null) measurables[idx++].measure(loose) else null
                val boxMeasurable = measurables[idx++]
                val supportP = if (supportingText != null) measurables[idx].measure(loose) else null
                val chromeH = (labelP?.height ?: 0) + (supportP?.height ?: 0)
                val boxMaxH = if (constraints.hasBoundedHeight) {
                    (constraints.maxHeight - chromeH).coerceAtLeast(0)
                } else {
                    androidx.compose.ui.unit.Constraints.Infinity
                }
                val floorH = minBoxPx.coerceAtMost(boxMaxH)
                val boxMinH = if (constraints.hasBoundedHeight && constraints.minHeight > 0) {
                    (constraints.minHeight - chromeH).coerceIn(floorH, boxMaxH)
                } else {
                    floorH
                }
                val boxP = boxMeasurable.measure(constraints.copy(minHeight = boxMinH, maxHeight = boxMaxH))
                val width = maxOf(boxP.width, labelP?.width ?: 0, supportP?.width ?: 0)
                    .coerceIn(constraints.minWidth, constraints.maxWidth)
                val height = (chromeH + boxP.height).coerceIn(constraints.minHeight, constraints.maxHeight)
                layout(width, height) {
                    var y = 0
                    labelP?.let { it.placeRelative(0, y); y += it.height }
                    boxP.placeRelative(0, y)
                    y += boxP.height
                    supportP?.placeRelative(0, y)
                }
            }
        },
    )
}

/**
 * 统一分段标签栏：
 * - `fillWidth = true`：零 `BoxWithConstraints` 子组合，采用归一化浮点索引 + GPU `drawBehind` 滑动指示器 + 文本色彩同步过渡，
 *   宽度变化不触发指示器飞入、不抖动、无双项闪烁；
 * - `fillWidth = false`：采用可变宽 `drawBehind` 滑动指示器与纯内禀 `MeasurePolicy`，超宽时按比例压缩且固定字重避免相邻项横移。
 */
@Composable @UiComposable
fun <T> SegmentedPillBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = true,
    compact: Boolean = false,
) {
    if (options.isEmpty()) return
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val outer = D.segmentedShape
    val inner = D.segmentedInnerShape
    val innerRadius = D.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(G, D)
    val trackBg = segTokens.trackBg
    val trackBorder = segTokens.trackBorder
    val activeBg = segTokens.activeBg
    val activeFg = segTokens.activeFg
    val activeBorder = segTokens.activeBorder
    val itemHeight = if (compact) SolControlSpec.SegmentedCompactHeight else SolControlSpec.SegmentedItemHeight
    val gap = SolControlSpec.SegmentedItemGap
    val hasLongFourTabLabel = fillWidth && options.size >= 4 && options.any { it.second.length >= 7 }
    val hPad = when {
        !fillWidth -> if (compact) 11.dp else 14.dp
        options.size >= 5 || hasLongFourTabLabel -> 2.dp
        options.size == 4 -> 4.dp
        else -> 8.dp
    }
    val textSize = when {
        compact -> 11.5.sp
        options.size >= 5 || hasLongFourTabLabel -> 11.sp
        options.size == 4 -> 12.sp
        else -> 12.5.sp
    }
    val labelFontFamily = SolTheme.typography.labelMedium.fontFamily
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)

    if (fillWidth) {
        val selectedIndex = options.indexOfFirst { it.first == selected }
        val animatedIndexState = rememberTabIndicator(selectedIndex, options.size, reducedMotion)
        val count = options.size
        Row(
            modifier = modifier
                .fillMaxWidth()
                .selectableGroup()
                .alpha(if (enabled) 1f else 0.5f)
                .clip(outer)
                .background(trackBg)
                .border(0.75.dp, trackBorder, outer)
                .padding(3.dp)
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeSlidingIndicatorBoundsPx(
                            containerWidthPx = size.width,
                            slotCount = count,
                            gapPx = gap.toPx(),
                            animatedIndex = animatedIndexState.value,
                        )
                        drawSolTabPillIndicator(leftPx, slotW, innerRadius, activeBg, activeBorder, 0.75.dp)
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val itemTextStyle = remember(labelFontFamily, textSize) {
                TextStyle(
                    fontFamily = labelFontFamily,
                    fontSize = textSize,
                    lineHeight = (textSize.value + 3f).sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
            options.forEach { (value, label) ->
                val active = value == selected
                val interaction = remember { MutableInteractionSource() }
                val fgState = animateColorAsState(
                    targetValue = if (active) activeFg else G.inkMuted,
                    animationSpec = tween(colorDur),
                    label = "segFg",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = itemHeight)
                        .clip(inner)
                        .selectable(
                            selected = active,
                            enabled = enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab,
                        ) {
                            if (!active) {
                                if (!reducedMotion) SmartRefreshRateController.boostInteractive()
                                haptics.segmentTick()
                                onSelect(value)
                            }
                        }
                        .padding(horizontal = hPad, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SolAnimatedSingleLineText(
                        text = label,
                        colorState = fgState,
                        style = itemTextStyle,
                    )
                }
            }
        }
        return
    }

    val wrapSelectedIndex = options.indexOfFirst { it.first == selected }
    val wrapAnimatedIndex = rememberTabIndicator(wrapSelectedIndex, options.size, reducedMotion)
    val wrapLefts = remember { SolVariableTabGeometry() }
    val wrapMeasurePolicy = remember(gap) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val gapPx = gap.roundToPx()
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                val count = measurables.size
                val naturalWidths = IntArray(count) { measurables[it].maxIntrinsicWidth(Constraints.Infinity) }
                val totalGap = if (count > 1) gapPx * (count - 1) else 0
                val naturalSum = naturalWidths.sum() + totalGap
                val placeables = when {
                    count > 0 && constraints.minWidth > naturalSum -> {
                        val extra = constraints.minWidth - naturalSum
                        val baseExtra = extra / count
                        val rem = extra % count
                        measurables.mapIndexed { idx, m ->
                            val w = (naturalWidths[idx] + baseExtra + if (idx < rem) 1 else 0).coerceAtMost(constraints.maxWidth)
                            m.measure(loose.copy(minWidth = w, maxWidth = w))
                        }
                    }
                    count > 0 && constraints.hasBoundedWidth && naturalSum > constraints.maxWidth -> {
                        val avail = (constraints.maxWidth - totalGap).coerceAtLeast(0)
                        val natTotal = naturalWidths.sum().coerceAtLeast(1)
                        var accNat = 0
                        var accAlloc = 0
                        measurables.mapIndexed { idx, m ->
                            accNat += naturalWidths[idx]
                            val targetEnd = ((accNat.toLong() * avail.toLong()) / natTotal.toLong()).toInt()
                            val w = (targetEnd - accAlloc).coerceAtLeast(0)
                            accAlloc = targetEnd
                            m.measure(loose.copy(minWidth = w, maxWidth = w))
                        }
                    }
                    else -> measurables.map { it.measure(loose) }
                }
                val rowH = placeables.maxOfOrNull { it.height } ?: 0
                val totalW = wrapLefts.record(placeables, gapPx).coerceIn(constraints.minWidth, constraints.maxWidth)
                return layout(totalW, rowH) {
                    for (i in 0 until count) {
                        val p = placeables[i]
                        p.placeRelative(wrapLefts.lefts[i].roundToInt(), (rowH - p.height) / 2)
                    }
                }
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                return if (count == 0) 0 else measurables.sumOf { it.minIntrinsicWidth(height) } + if (count > 1) gap.roundToPx() * (count - 1) else 0
            }
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                return if (count == 0) 0 else measurables.sumOf { it.maxIntrinsicWidth(height) } + if (count > 1) gap.roundToPx() * (count - 1) else 0
            }
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.minIntrinsicHeight(Constraints.Infinity) } ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.maxIntrinsicHeight(Constraints.Infinity) } ?: 0
        }
    }

    Layout(
        modifier = modifier
            .selectableGroup()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(outer)
            .background(trackBg)
            .border(0.75.dp, trackBorder, outer)
            .padding(3.dp)
            .clip(inner)
            .drawBehind {
                if (wrapSelectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                    val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                        itemLeftsPx = wrapLefts.lefts,
                        itemWidthsPx = wrapLefts.widths,
                        animatedIndex = wrapAnimatedIndex.value,
                    )
                    drawSolTabPillIndicator(leftPx, slotW, innerRadius, activeBg, activeBorder, 0.75.dp)
                }
            },
        measurePolicy = wrapMeasurePolicy,
        content = {
            val wrapTextStyle = remember(labelFontFamily, textSize) {
                TextStyle(
                    fontFamily = labelFontFamily,
                    fontSize = textSize,
                    lineHeight = (textSize.value + 3f).sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
            options.forEach { (value, label) ->
                val active = value == selected
                val interaction = remember { MutableInteractionSource() }
                val fgState = animateColorAsState(if (active) activeFg else G.inkMuted, tween(colorDur), label = "segWrapFg")
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = itemHeight)
                        .clip(inner)
                        .selectable(
                            selected = active,
                            enabled = enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab,
                        ) {
                            if (!active) {
                                if (!reducedMotion) SmartRefreshRateController.boostInteractive()
                                haptics.segmentTick()
                                onSelect(value)
                            }
                        }
                        .padding(horizontal = hPad, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SolAnimatedSingleLineText(
                        text = label,
                        colorState = fgState,
                        style = wrapTextStyle,
                    )
                }
            }
        },
    )
}

/** 宽屏均分标签，窄屏仅滚动到能看清选中项的位置。 */
@Composable @UiComposable
fun <T> GaliaisScrollableTabBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val selectedIndex = remember(options, selected) { options.indexOfFirst { it.first == selected } }
    val animatedIndexState = rememberTabIndicator(selectedIndex, options.size, reducedMotion)
    val geometry = remember { SolVariableTabGeometry() }
    val scrollState = rememberTabScroll(geometry, reducedMotion)
    val outer = D.segmentedShape
    val inner = D.segmentedInnerShape
    val innerRadius = D.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(G, D)
    val trackBg = segTokens.trackBg
    val trackBorder = segTokens.trackBorder
    val activeBg = segTokens.activeBg
    val activeFg = segTokens.activeFg
    val activeBorder = segTokens.activeBorder
    val gap = SolControlSpec.SegmentedItemGap
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val tabTextStyle = SolTextRole.Action.style().copy(
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
    )
    val scrMeasurePolicy = remember(selectedIndex, gap) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val gapPx = gap.roundToPx()
                val loose = constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
                val count = measurables.size
                val minWidths = IntArray(count) { measurables[it].maxIntrinsicWidth(Constraints.Infinity) }
                val plannedWidths = planScrollableTabWidths(
                    minWidthsPx = minWidths,
                    viewportWidthPx = constraints.minWidth,
                    gapPx = gapPx,
                    minSidePadPx = 7.dp.roundToPx(),
                    extraPreferredPerTabPx = 10.dp.roundToPx(),
                    minPeekTextPx = 18.dp.roundToPx(),
                    fillViewport = true,
                    maxFlushExpandPerTabPx = 12.dp.roundToPx(),
                )
                val placeables = measurables.mapIndexed { idx, m ->
                    val w = plannedWidths[idx]
                    m.measure(loose.copy(minWidth = w, maxWidth = w))
                }
                val rowH = placeables.maxOfOrNull { it.height } ?: 0
                val totalW = geometry.record(placeables, gapPx, selectedIndex).coerceAtLeast(constraints.minWidth)
                return layout(totalW, rowH) {
                    for (i in 0 until count) {
                        val p = placeables[i]
                        p.placeRelative(geometry.lefts[i].roundToInt(), (rowH - p.height) / 2)
                    }
                }
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                return if (count == 0) 0 else measurables.sumOf { it.minIntrinsicWidth(height) } + if (count > 1) gap.roundToPx() * (count - 1) else 0
            }
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                if (count == 0) return 0
                val prefExtraPx = 10.dp.roundToPx()
                return measurables.sumOf { it.maxIntrinsicWidth(height) + prefExtraPx } + if (count > 1) gap.roundToPx() * (count - 1) else 0
            }
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.minIntrinsicHeight(Constraints.Infinity) } ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.maxIntrinsicHeight(Constraints.Infinity) } ?: 0
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(outer)
            .background(trackBg)
            .border(0.75.dp, trackBorder, outer)
            .padding(3.dp)
            .clip(inner)
            .solScrollableTabEdgeFade(scrollState = scrollState, trackBg = trackBg),
    ) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .selectableGroup()
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                            itemLeftsPx = geometry.lefts,
                            itemWidthsPx = geometry.widths,
                            animatedIndex = animatedIndexState.value,
                        )
                        drawSolTabPillIndicator(leftPx, slotW, innerRadius, activeBg, activeBorder, 0.75.dp)
                    }
                },
            measurePolicy = scrMeasurePolicy,
            content = {
                options.forEach { (value, label) ->
                    val active = value == selected
                    val interaction = remember { MutableInteractionSource() }
                    val fgState = animateColorAsState(if (active) activeFg else G.inkMuted, tween(colorDur), label = "scrTabFg")
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                            .clip(inner)
                            .selectable(
                                selected = active,
                                enabled = enabled,
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Tab,
                            ) {
                                if (!active) {
                                    if (!reducedMotion) SmartRefreshRateController.boostInteractive()
                                    haptics.segmentTick()
                                    onSelect(value)
                                }
                            }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolAnimatedSingleLineText(
                            text = label,
                            colorState = fgState,
                            style = tabTextStyle,
                        )
                    }
                }
            },
        )
    }
}

/**
 * 全站统一自绘设计系统开关（单一真源代理至 [SolSwitchVisual]，遵循 `SolControlSpec` 42×24dp 轨道 + 18dp 滑块 + 3dp 呼吸边距）。
 */
@Composable
fun GaliaisSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (onCheckedChange == null) {
        SolSwitchVisual(checked = checked, enabled = enabled, modifier = modifier)
    } else {
        SolSwitch(checked, onCheckedChange, modifier = modifier, enabled = enabled)
    }
}

/**
 * 全站统一自绘设计系统复选框（单一真源代理至 [SolCheckboxVisual]，遵循 `SolControlSpec` 18dp 精细框 / 36dp 触控热区）。
 */
@Composable
fun GaliaisCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (onCheckedChange == null) {
        SolCheckboxVisual(checked = checked, enabled = enabled, modifier = modifier)
    } else {
        SolCheckbox(checked, onCheckedChange, modifier = modifier, enabled = enabled)
    }
}

/**
 * 全站统一自绘设计系统单选框（单一真源代理至 [SolRadioVisual]，遵循 `SolControlSpec` 18dp 实心填充环 + 7dp 反白芯 / 36dp 触控热区）。
 */
@Composable
fun GaliaisRadio(
    selected: Boolean,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (onClick == null) {
        SolRadioVisual(selected = selected, enabled = enabled, modifier = modifier)
    } else {
        SolRadio(selected, onClick, modifier = modifier, enabled = enabled)
    }
}

/** 全站统一自绘滑块（代理至 [SolSlider]，替代裸 Material 3 带断层/停止圆点的 `Slider`）。 */
@Composable
fun GaliaisSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = G.accent,
    inactiveTrackColor: Color = G.surfaceSubtle,
) {
    SolSlider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        activeColor = activeColor,
        inactiveTrackColor = inactiveTrackColor,
    )
}

@Composable
fun GaliaisProgressBar(
    modifier: Modifier = Modifier,
    thin: Boolean = true,
    progress: Float? = null,
    color: Color = G.accent,
    trackColor: Color = G.surfaceSubtle,
    shape: Shape = if (thin) RectangleShape else CircleShape,
) {
    SolLinearProgress(
        progress = progress,
        modifier = modifier,
        color = color,
        trackColor = trackColor,
        height = if (thin) 2.dp else 6.dp,
        shape = shape,
    )
}

/** 主操作悬浮按钮：统一自绘表面（含按压微缩放、触觉反馈、高对比主色与清晰边界，全主题零裸 M3 FAB 割裂）。 */
@Composable
fun PrimaryFab(text: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val interaction = remember { MutableInteractionSource() }
    val useContainer = d.buttonStyle == "tonal_soft"
    val container = if (useContainer) g.accentContainer else g.accent
    val contentColor = if (useContainer) g.onAccentContainer else g.onAccent
    val borderColor = if (useContainer) {
        g.accent.copy(alpha = if (g.dark) 0.36f else 0.22f)
    } else {
        g.borderStrong.copy(alpha = if (g.dark) 0.32f else 0.14f)
    }
    Surface(
        onClick = {
            haptics.confirm()
            onClick()
        },
        interactionSource = interaction,
        modifier = modifier
            .solPressScale(interaction, enabled = true, pressedScale = 0.95f)
            .semantics { contentDescription = text },
        shape = d.fabShape,
        color = container,
        contentColor = contentColor,
        border = BorderStroke(if (d.cardStyle == "hardware_tactile") 1.1.dp else 0.75.dp, borderColor),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = 44.dp)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            SolIcon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = text,
                style = SolTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 代码正文：可选行号栏（不随横向滚动），字号随代码字号令牌缩放。 */
@Composable
fun CodeContent(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    baseSize: Float = 12.5f,
    contentPadding: Dp = 12.dp,
    softWrap: Boolean = false,
) {
    val d = D
    val fontSize = d.codeSize(baseSize)
    val lineHeight = d.codeSize(baseSize * 1.52f)
    if (text.length > 8_000 || text.text.count { it == '\n' } >= 80) {
        LazyCodeContent(text, modifier, baseSize, contentPadding, softWrap)
        return
    }
    val totalLines = remember(text.text) { text.text.count { it == '\n' } + 1 }
    val expandedLongState = remember { androidx.compose.runtime.mutableStateOf(false) }
    val expandedLong = expandedLongState.value
    val collapseLimit = 80
    val shouldCollapse = totalLines > collapseLimit && !expandedLong
    val displayText = remember(text, shouldCollapse) {
        if (!shouldCollapse) text
        else {
            var cut = 0
            var seen = 0
            val raw = text.text
            while (cut < raw.length && seen < collapseLimit) {
                val nl = raw.indexOf('\n', cut)
                if (nl < 0) { cut = raw.length; break }
                cut = nl + 1
                seen++
            }
            text.subSequence(0, cut.coerceAtMost(text.length))
        }
    }
    val shownLines = if (shouldCollapse) collapseLimit else totalLines
    val gutterText = remember(shownLines) { (1..shownLines).joinToString("\n") }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            if (d.codeLineNumbers && !softWrap) {
                Text(
                    gutterText,
                    fontFamily = Mono,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = G.codeMuted.copy(alpha = 0.7f),
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(start = contentPadding, top = contentPadding, bottom = contentPadding, end = 4.dp),
                )
            }
            Box(Modifier.weight(1f).let { m -> if (softWrap) m else m.horizontalScroll(rememberScrollState()) }) {
                Text(
                    displayText,
                    fontFamily = Mono,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    softWrap = softWrap,
                    modifier = Modifier.padding(contentPadding),
                )
            }
        }
        if (totalLines > collapseLimit) {
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(G.codeHeader.copy(alpha = 0.55f))
                    .clickable { expandedLongState.value = !expandedLongState.value }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (expandedLong) "收起代码，仅显示前 $collapseLimit 行" else "展开全部 $totalLines 行代码",
                    style = SolTextRole.Action.style(),
                    fontWeight = FontWeight.Medium,
                    color = G.accent,
                )
            }
        }
    }
}

/** 带独立顶栏的二级页面。 */
@Composable
fun SubPageScaffold(
    title: String,
    onBack: () -> Unit,
    snackbar: SnackbarHostState? = null,
    loading: Boolean = false,
    scrollable: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = SolLayoutSpec.PageGutter, vertical = SolSpacing.Md),
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val showTopDivider by remember(scrollable) { derivedStateOf { scrollable && scrollState.value > 0 } }
    Scaffold(
        containerColor = Color.Transparent,
        modifier = Modifier.fillMaxSize().subPageCanvas(),
        snackbarHost = { snackbar?.let { GaliaisSnackbarHost(it) } },
        floatingActionButton = floatingActionButton,
        topBar = {
            Column(Modifier.fillMaxWidth()) {
                GaliaisTopBar(
                    title = title,
                    onBack = onBack,
                    loading = loading,
                    applyStatusBarPadding = true,
                    actions = actions,
                )
                if (showTopDivider) Hairline()
            }
        },
    ) { padding ->
        SolPageFrame(
            padding = padding,
            contentPadding = contentPadding,
            scrollable = scrollable,
            scrollState = scrollState,
            content = content,
        )
    }
}

/** 设置页分类导航行：带着色图标角标、标题、实时状态摘要、可选右侧角标与右箭头。 */
@Composable
fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    iconTint: Color = G.accent,
    iconBg: Color = G.accentContainer,
    badge: String? = null,
    modifier: Modifier = Modifier,
) {
    SolSettingsLink(
        title, subtitle, icon, onClick, modifier = modifier, iconTint = iconTint, iconBackground = iconBg,
        badge = badge?.let { value -> { TagPill(value, fg = iconTint, bg = iconBg) } },
    )
}

/** 整行可点的设置开关行，支持可选左侧图标；内置宽裕图文间距、省略防挤压与触觉反馈。 */
@Composable @UiComposable
fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    SolSettingsToggle(title, subtitle, checked, onCheckedChange, modifier = modifier, enabled = enabled, icon = icon)
}

/** 使用主题描边的搜索栏。 */
@Composable
fun SearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    SolSearchField(value, onValueChange, placeholder, modifier)
}

/** Scroll to the latest message; running turns show animated dots and idle turns show a down arrow with tactile press feedback. */
@Composable
fun ScrollToBottomFab(onClick: () -> Unit, modifier: Modifier = Modifier, running: Boolean = false) {
    val haptics = rememberGaliaisHaptics()
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = {
            haptics.threshold()
            onClick()
        },
        interactionSource = interaction,
        modifier = modifier
            .size(40.dp)
            .solPressScale(interaction, enabled = true, pressedScale = 0.92f)
            .testTag("scroll-to-latest")
            .semantics {
                contentDescription = "回到底部"
                stateDescription = if (running) "任务运行中" else "回到底部"
            },
        shape = CircleShape,
        color = G.surfaceElevated,
        contentColor = G.ink,
        border = BorderStroke(0.85.dp, G.borderStrong.copy(alpha = if (G.dark) 0.72f else 0.56f)),
        shadowElevation = 0.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (running) {
                TypingWaveDots(G.accent, dotSize = 4.5.dp, modifier = Modifier.testTag("scroll-running-dots"))
            } else {
                SolIcon(GaliaisIcons.ArrowDown, contentDescription = null, modifier = Modifier.size(17.dp).testTag("scroll-idle-arrow"))
            }
        }
    }
}


/**
 * 统一主题适配的下拉/上下文悬浮菜单（遵循 Galiais Design System v2.0 Popover 规范）：
 * - 普通上下文菜单（`matchAnchorWidth = false`）按内容自然宽度紧凑包裹（`164..248dp` + `IntrinsicSize.Max`），
 *   零全屏灰罩、自动右缘对齐触发按钮、严格同心圆角（`popupRadius` / `menuRowRadius`）与克制物理影；
 * - 表单下拉选择器（`matchAnchorWidth = true`）严格对齐触发框宽度。
 */
@Composable
fun GaliaisDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 4.dp),
    matchAnchorWidth: Boolean = false,
    preferAbove: Boolean = false,
    alignEnd: Boolean = false,
    minWidth: Dp = SolControlSpec.MenuMinWidth,
    maxWidth: Dp = SolControlSpec.MenuMaxWidth,
    maxHeight: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisAnchoredPopover(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        preferAbove = preferAbove,
        alignEnd = alignEnd,
        matchAnchorWidth = matchAnchorWidth,
        shrinkWrapWidth = !matchAnchorWidth,
        minWidth = minWidth,
        maxWidth = maxWidth,
        contentPadding = PaddingValues(vertical = 3.dp),
        maxHeight = maxHeight,
        content = content,
    )
}

/** 悬浮菜单内缩分割线（左右内缩 10dp，避免分割线顶穿菜单外框）。 */
@Composable
fun MenuDivider(modifier: Modifier = Modifier) {
    Hairline(modifier = modifier.padding(horizontal = 10.dp, vertical = 3.dp))
}

internal data class PopoverVerticalPlacement(val y: Int, val maxHeight: Int)

/** Share the same anchor-side budget between popup measurement and placement. */
internal fun popoverVerticalPlacement(
    anchorBounds: IntRect,
    windowHeight: Int,
    popupHeight: Int,
    maxHeight: Int,
    preferAbove: Boolean,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): PopoverVerticalPlacement {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val heightLimit = maxHeight.coerceAtLeast(0)
    val desiredHeight = if (heightLimit == 0) 0 else popupHeight.coerceIn(1, heightLimit)
    val placeAbove = when {
        preferAbove && above >= desiredHeight -> true
        !preferAbove && below >= desiredHeight -> false
        above >= desiredHeight -> true
        below >= desiredHeight -> false
        above == below -> preferAbove
        else -> above > below
    }
    val budget = minOf(heightLimit, if (placeAbove) above else below)
    // Keep the current measurement visible while a smaller budget triggers remeasurement.
    val height = popupHeight.coerceIn(0, availableHeight)
    val desiredY = if (placeAbove) anchorBounds.top - gapPx - height else anchorBounds.bottom + gapPx
    return PopoverVerticalPlacement(
        y = desiredY.coerceIn(top, (bottom - height).coerceAtLeast(top)),
        maxHeight = budget,
    )
}

internal fun computePopoverSideBudget(
    anchorBounds: IntRect,
    windowHeight: Int,
    maxHeight: Int,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): Int {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val largerSide = maxOf(above, below)
    val effectiveSide = if (largerSide > 0) largerSide else availableHeight
    return minOf(maxHeight.coerceAtLeast(0), effectiveSide)
}

private class PopoverAnchorHolder {
    var parentCoords: LayoutCoordinates? = null
    var lastWindowRect: IntRect? = null
}

private class InWindowPopoverEntry(
    val id: Any,
    val anchorHolder: PopoverAnchorHolder,
    preferAbove: Boolean,
    alignEnd: Boolean,
    matchAnchorWidth: Boolean,
    shrinkWrapWidth: Boolean,
    minWidth: Dp,
    maxWidth: Dp,
    contentPadding: PaddingValues,
    maxHeight: Dp?,
    scrollContent: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var preferAbove by mutableStateOf(preferAbove)
    var alignEnd by mutableStateOf(alignEnd)
    var matchAnchorWidth by mutableStateOf(matchAnchorWidth)
    var shrinkWrapWidth by mutableStateOf(shrinkWrapWidth)
    var minWidth by mutableStateOf(minWidth)
    var maxWidth by mutableStateOf(maxWidth)
    var contentPadding by mutableStateOf(contentPadding)
    var maxHeight by mutableStateOf(maxHeight)
    var scrollContent by mutableStateOf(scrollContent)
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var content by mutableStateOf(content)
    var layoutTick by mutableIntStateOf(0)
}

@Stable
private class InWindowPopoverHostState(val windowView: android.view.View) {
    val entries = mutableStateListOf<InWindowPopoverEntry>()
    var hostCoords: LayoutCoordinates? = null
    var lastHostSize: IntSize = IntSize.Zero
    var hostLayoutTick by mutableIntStateOf(0)

    fun upsert(entry: InWindowPopoverEntry) {
        if (entries.none { it === entry }) entries.add(entry)
    }

    fun remove(entry: InWindowPopoverEntry) {
        entries.remove(entry)
    }
}

private val LocalInWindowPopoverHost = compositionLocalOf<InWindowPopoverHostState?> { null }

/**
 * 同窗口浮层宿主：将锚点悬浮菜单直接渲染在当前 Activity 窗口顶层，
 * 避免独立 focusable PopupWindow 抢占窗口焦点导致软键盘瞬间收起与底部栏跳动割裂。
 */
@Composable
fun InWindowPopoverHost(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val parentModalHost = LocalInWindowModalHost.current
    val host = remember(view) { InWindowPopoverHostState(view) }
    val modalHost = remember(view, parentModalHost) { InWindowModalHostState(view, parent = parentModalHost) }
    CompositionLocalProvider(
        LocalInWindowPopoverHost provides host,
        LocalInWindowModalHost provides modalHost,
    ) {
        Box(
            modifier = modifier.onGloballyPositioned { coords ->
                host.hostCoords = coords
                if (host.entries.isNotEmpty() && coords.size != host.lastHostSize) {
                    host.lastHostSize = coords.size
                    host.hostLayoutTick++
                }
            },
        ) {
            content()
            if (host.entries.isNotEmpty()) {
                val topEntry = host.entries.last()
                val topIndex = host.entries.lastIndex
                BackHandler(enabled = modalHost.entries.isEmpty()) { topEntry.onDismissRequest() }
                host.entries.forEachIndexed { idx, entry ->
                    key(entry.id) {
                        InWindowAnchoredPopoverLayer(
                            host = host,
                            entry = entry,
                            stackDepth = (topIndex - idx).coerceAtLeast(0),
                        )
                    }
                }
            }
            InWindowModalOverlay(modalHost)
        }
    }
}

@Composable
private fun InWindowAnchoredPopoverLayer(
    host: InWindowPopoverHostState,
    entry: InWindowPopoverEntry,
    stackDepth: Int = 0,
) {
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val rightSnapThresholdPx = with(density) { 76.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val requestedMaxHeight = (entry.maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val reducedMotion = LocalReducedMotion.current
    val popProgress = remember(entry.id) { androidx.compose.animation.core.Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(entry.id, reducedMotion) {
        if (reducedMotion) popProgress.snapTo(1f)
        else popProgress.animateTo(1f, tween(durationMillis = SolMotionTokens.MICRO_MS, easing = GaliaisMotion.SnappyEaseOut))
    }
    val liftPx = with(density) { (if (entry.preferAbove) 6.dp else -6.dp).toPx() }
    var resolvedPivotX by remember(entry.id) {
        mutableStateOf(
            when {
                entry.matchAnchorWidth -> 0.5f
                entry.alignEnd -> 0.88f
                else -> 0.12f
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        // 透明点击屏障（规范：锚定轻浮层绝不施加全屏灰罩，仅拦截外部点击且不夺走输入框焦点）。
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(entry.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        entry.onDismissRequest()
                    }
                },
        )
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Box(
                    modifier = Modifier
                        .popupMenuStackDepth(stackDepth)
                        .graphicsLayer {
                            val p = popProgress.value
                            alpha = p
                            val s = 0.94f + 0.06f * p
                            scaleX = s
                            scaleY = s
                            translationY = liftPx * (1f - p)
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                                pivotFractionX = resolvedPivotX,
                                pivotFractionY = if (entry.preferAbove) 1f else 0f,
                            )
                        }
                        .pointerInput(entry.id) {
                            // 阻断浮层内部空白区域向后方透明屏障冒泡，同时不消费事件，内部点击与滚动完全正常。
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                            }
                        },
                ) {
                    GaliaisAnchoredPopoverSurface(
                        minWidth = entry.minWidth,
                        maxWidth = entry.maxWidth,
                        matchAnchorWidth = entry.matchAnchorWidth,
                        shrinkWrapWidth = entry.shrinkWrapWidth,
                        contentPadding = entry.contentPadding,
                        maxScrollHeight = null,
                        inPopupWindow = false,
                        scrollContent = entry.scrollContent,
                        content = entry.content,
                    )
                }
            },
        ) { measurables, constraints ->
            // 读取布局版本以响应 IME 动画或窗口尺寸变化，仅触发布局重算不触发重组。
            entry.layoutTick
            host.hostLayoutTick
            val hostCoords = host.hostCoords
            val anchorCoords = entry.anchorHolder.parentCoords
            val windowWidth = constraints.maxWidth
            val windowHeight = constraints.maxHeight
            if (hostCoords == null || !hostCoords.isAttached || anchorCoords == null || !anchorCoords.isAttached ||
                windowWidth <= 0 || windowHeight <= 0
            ) {
                return@Layout layout(windowWidth.coerceAtLeast(0), windowHeight.coerceAtLeast(0)) {}
            }
            val box = hostCoords.localBoundingBoxOf(anchorCoords, clipBounds = false)
            val anchorBounds = IntRect(
                left = box.left.roundToInt(),
                top = box.top.roundToInt(),
                right = box.right.roundToInt(),
                bottom = box.bottom.roundToInt(),
            )
            val visibleBottomPx = (windowHeight - bottomInsetPx).coerceAtLeast(0)
            val effectiveWindowHeight = minOf(windowHeight, visibleBottomPx)
            val sideBudget = computePopoverSideBudget(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                maxHeight = requestedMaxHeightPx,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            ).coerceAtLeast(1)
            val maxW = (windowWidth - 2 * marginPx).coerceAtLeast(1)
            val minW = with(density) { entry.minWidth.roundToPx() }.coerceIn(0, maxW)
            val matchedW = anchorBounds.width.coerceIn(minW, maxW)
            val measureConstraints = if (entry.matchAnchorWidth && anchorBounds.width > 0) {
                constraints.copy(minWidth = matchedW, maxWidth = matchedW, minHeight = 0, maxHeight = sideBudget)
            } else {
                constraints.copy(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = sideBudget)
            }
            val placeable = measurables.first().measure(measureConstraints)
            val autoAlignEnd = !entry.matchAnchorWidth && !entry.alignEnd &&
                anchorBounds.width < (windowWidth * 0.45f).roundToInt() &&
                ((anchorBounds.left + anchorBounds.right) / 2) > (windowWidth / 2)
            val effectiveAlignEnd = entry.alignEnd || autoAlignEnd
            val targetPivot = when {
                entry.matchAnchorWidth -> 0.5f
                effectiveAlignEnd -> 0.88f
                else -> 0.12f
            }
            if (resolvedPivotX != targetPivot) resolvedPivotX = targetPivot
            val snapToRightEdge = effectiveAlignEnd &&
                placeable.width >= (windowWidth * 0.65f).roundToInt() &&
                (windowWidth - anchorBounds.right) <= rightSnapThresholdPx
            val desiredX = when {
                entry.matchAnchorWidth -> anchorBounds.left
                snapToRightEdge -> windowWidth - placeable.width - marginPx
                effectiveAlignEnd -> anchorBounds.right - placeable.width
                else -> anchorBounds.left
            }
            val maxX = (windowWidth - placeable.width - marginPx).coerceAtLeast(marginPx)
            val x = desiredX.coerceIn(marginPx, maxX)
            val placement = popoverVerticalPlacement(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                popupHeight = placeable.height,
                maxHeight = requestedMaxHeightPx,
                preferAbove = entry.preferAbove,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            )
            layout(windowWidth, windowHeight) {
                placeable.placeRelative(x, placement.y)
            }
        }
    }
}

@Composable
private fun GaliaisAnchoredPopoverSurface(
    minWidth: Dp,
    maxWidth: Dp,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    contentPadding: PaddingValues,
    maxScrollHeight: Dp?,
    inPopupWindow: Boolean,
    scrollContent: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val isHardware = d.cardStyle == "hardware_tactile"
    val tokens = resolveSolPopoverSurfaceTokens(g)

    val widthMod = if (matchAnchorWidth && !inPopupWindow) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.widthIn(min = minWidth, max = maxWidth)
    }
    val outerMod = Modifier
        .then(if (inPopupWindow) Modifier.padding(horizontal = 4.dp, vertical = 4.dp) else Modifier)
        .then(widthMod)
        .analyticalGlassShadow(
            cornerRadius = d.popupRadius,
            blurRadius = 14.dp,
            offsetY = 4.dp,
            color = tokens.shadowColor,
            enabled = !inPopupWindow && !isHardware,
        )

    Surface(
        modifier = outerMod,
        shape = d.popupShape,
        color = tokens.background,
        border = BorderStroke(
            if (isHardware) 1.15.dp else 0.8.dp,
            tokens.border,
        ),
        shadowElevation = if (inPopupWindow) (if (isHardware) 2.dp else 8.dp) else 0.dp,
    ) {
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Box(
                modifier = Modifier
                    .then(if (maxScrollHeight != null) Modifier.heightIn(max = maxScrollHeight) else Modifier)
                    .then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            ) {
                Column(
                    modifier = Modifier
                        .then(
                            when {
                                matchAnchorWidth && !inPopupWindow -> Modifier.fillMaxWidth()
                                shrinkWrapWidth -> Modifier.width(IntrinsicSize.Max)
                                else -> Modifier.fillMaxWidth()
                            },
                        )
                        .padding(contentPadding),
                    verticalArrangement = Arrangement.spacedBy(SolControlSpec.MenuItemGap),
                    content = content,
                )
            }
        }
    }
}

/**
 * 紧贴锚点的主题悬浮卡（用于聊天底部 `+`、权限、模型切换与上下文用量浮窗）：
 * 优先挂载到同窗口 [InWindowPopoverHost]（切换模型/权限时不关闭软键盘、不跳动），
 * 在独立 Dialog/BottomSheet 窗口内自动回退到原生 `Popup`。
 */
@Composable
fun GaliaisAnchoredPopover(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    preferAbove: Boolean = true,
    alignEnd: Boolean = false,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    minWidth: Dp = SolControlSpec.MenuMinWidth,
    maxWidth: Dp = 304.dp,
    contentPadding: PaddingValues = PaddingValues(SolControlSpec.MenuContainerPadding),
    maxHeight: Dp? = null,
    scrollContent: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val host = LocalInWindowPopoverHost.current
    val currentView = LocalView.current
    val useInWindow = host != null && host.windowView === currentView
    if (useInWindow) {
        val anchorHolder = remember { PopoverAnchorHolder() }
        val expandedState = rememberUpdatedState(expanded)
        val entry = remember {
            InWindowPopoverEntry(
                id = Any(),
                anchorHolder = anchorHolder,
                preferAbove = preferAbove,
                alignEnd = alignEnd,
                matchAnchorWidth = matchAnchorWidth,
                shrinkWrapWidth = shrinkWrapWidth,
                minWidth = minWidth,
                maxWidth = maxWidth,
                contentPadding = contentPadding,
                maxHeight = maxHeight,
                scrollContent = scrollContent,
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
        Spacer(
            Modifier
                .size(0.dp)
                .onGloballyPositioned { coords ->
                    val parent = coords.parentLayoutCoordinates
                    anchorHolder.parentCoords = parent
                    if (expandedState.value && parent != null && parent.isAttached) {
                        val rootBox = host.hostCoords?.takeIf { it.isAttached }?.localBoundingBoxOf(parent, clipBounds = false)
                        val rect = rootBox?.let {
                            IntRect(it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt())
                        }
                        if (rect != anchorHolder.lastWindowRect) {
                            anchorHolder.lastWindowRect = rect
                            entry.layoutTick++
                        }
                    }
                },
        )
        if (expanded) {
            SideEffect {
                entry.preferAbove = preferAbove
                entry.alignEnd = alignEnd
                entry.matchAnchorWidth = matchAnchorWidth
                entry.shrinkWrapWidth = shrinkWrapWidth
                entry.minWidth = minWidth
                entry.maxWidth = maxWidth
                entry.contentPadding = contentPadding
                entry.maxHeight = maxHeight
                entry.scrollContent = scrollContent
                entry.onDismissRequest = onDismissRequest
                entry.content = content
            }
            DisposableEffect(host, entry) {
                host.upsert(entry)
                onDispose { host.remove(entry) }
            }
        }
        return
    }
    var fallbackAnchorWidthPx by remember { mutableIntStateOf(0) }
    Spacer(
        Modifier
            .size(0.dp)
            .onGloballyPositioned { coords ->
                val w = coords.parentLayoutCoordinates?.size?.width ?: 0
                if (w > 0 && w != fallbackAnchorWidthPx) fallbackAnchorWidthPx = w
            },
    )
    if (!expanded) return
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val requestedMaxHeight = (maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val windowHeightPx = LocalWindowInfo.current.containerSize.height.takeIf { it > 0 }
        ?: with(density) { screenHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val visibleBottomPx = (windowHeightPx - bottomInsetPx).coerceAtLeast(0)
    val heightBudgetPx = remember(preferAbove, requestedMaxHeightPx, visibleBottomPx, topInsetPx, marginPx) {
        mutableIntStateOf(minOf(requestedMaxHeightPx, (visibleBottomPx - topInsetPx - 2 * marginPx).coerceAtLeast(0)))
    }
    val provider = remember(preferAbove, alignEnd, matchAnchorWidth, gapPx, marginPx, requestedMaxHeightPx, visibleBottomPx, topInsetPx, heightBudgetPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val autoEnd = !matchAnchorWidth && !alignEnd &&
                    anchorBounds.width < (windowSize.width * 0.45f).roundToInt() &&
                    ((anchorBounds.left + anchorBounds.right) / 2) > (windowSize.width / 2)
                val desiredX = when {
                    matchAnchorWidth -> anchorBounds.left
                    alignEnd || autoEnd -> anchorBounds.right - popupContentSize.width
                    else -> anchorBounds.left
                }
                val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
                val x = desiredX.coerceIn(marginPx, maxX)
                val placement = popoverVerticalPlacement(
                    anchorBounds = anchorBounds,
                    // Popup's visible frame may already exclude the IME: intersect, never subtract twice.
                    windowHeight = minOf(windowSize.height, visibleBottomPx),
                    popupHeight = popupContentSize.height,
                    maxHeight = requestedMaxHeightPx,
                    preferAbove = preferAbove,
                    marginPx = marginPx,
                    gapPx = gapPx,
                    topInsetPx = topInsetPx,
                )
                if (heightBudgetPx.intValue != placement.maxHeight) {
                    heightBudgetPx.intValue = placement.maxHeight
                }
                return IntOffset(x, placement.y)
            }
        }
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        val resolvedMaxHeight = with(density) { heightBudgetPx.intValue.toDp() }
        val maxScreenPopupWidth = (screenWidth - 32.dp).coerceAtLeast(1.dp)
        val minScreenPopupWidth = minWidth.coerceAtMost(maxScreenPopupWidth)
        val matchedDp = if (matchAnchorWidth && fallbackAnchorWidthPx > 0) {
            with(density) { fallbackAnchorWidthPx.toDp() }.coerceIn(minScreenPopupWidth, maxScreenPopupWidth)
        } else null
        GaliaisAnchoredPopoverSurface(
            minWidth = matchedDp ?: minScreenPopupWidth,
            maxWidth = matchedDp ?: maxWidth.coerceIn(minScreenPopupWidth, maxScreenPopupWidth),
            matchAnchorWidth = false,
            shrinkWrapWidth = shrinkWrapWidth && matchedDp == null,
            contentPadding = contentPadding,
            maxScrollHeight = (resolvedMaxHeight - 8.dp).coerceAtLeast(1.dp),
            inPopupWindow = true,
            scrollContent = scrollContent,
            content = content,
        )
    }
}

/** 统一规范悬浮菜单项：同心圆角（`D.menuRowShape`）、固定 18dp 图标对齐槽、按压态柔和底色与触觉反馈。 */
@Composable @UiComposable
fun GaliaisMenuRow(
    title: String,
    onClick: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    selected: Boolean = false,
    danger: Boolean = false,
    tintOverride: Color = Color.Unspecified,
    enabled: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rowShape = d.menuRowShape
    val fg = when {
        !enabled -> g.inkSubtle
        tintOverride != Color.Unspecified -> tintOverride
        danger -> g.danger
        selected -> g.onAccentContainer
        else -> g.ink
    }
    val selectedBg = g.accentContainer.copy(alpha = if (g.dark) 0.48f else 0.68f)
    val pressedBg = if (danger) g.dangerTint.copy(alpha = if (g.dark) 0.65f else 0.72f) else g.surfaceSubtle.copy(alpha = if (g.dark) 0.80f else 0.88f)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = when {
            enabled && pressed -> pressedBg
            selected -> selectedBg
            else -> g.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(dur),
        label = "menuRowBg",
    )
    val borderState = animateColorAsState(
        targetValue = if (selected) g.accent.copy(alpha = if (g.dark) 0.34f else 0.24f) else g.accent.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "menuRowBorder",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SolControlSpec.MenuRowMinHeight)
            .solAnimatedSurface(shape = rowShape, backgroundColor = bgState, borderColor = borderState, borderWidth = 0.75.dp)
            .semantics { if (selected) this.selected = true }
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (danger) haptics.reject() else haptics.clockTick()
                    onClick()
                },
            )
            .padding(horizontal = SolControlSpec.MenuRowHorizontalPadding, vertical = SolControlSpec.MenuRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (icon != null) {
            Box(Modifier.size(SolControlSpec.MenuIconSlotSize), contentAlignment = Alignment.Center) {
                SolIcon(
                    icon,
                    contentDescription = null,
                    tint = if (tintOverride != Color.Unspecified || danger || selected) fg else g.inkMuted,
                    modifier = Modifier.size(SolControlSpec.MenuIconSize),
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                title,
                style = SolTextRole.Body.style(),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = SolTheme.typography.labelSmall,
                    color = if (selected) fg else g.inkMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (selected) {
            SolIcon(GaliaisIcons.Check, contentDescription = null, tint = if (tintOverride != Color.Unspecified) fg else g.accent, modifier = Modifier.size(15.dp))
        }
    }
}
