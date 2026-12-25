package com.galiais.agent.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import com.galiais.agent.ui.ds.SolMotionTokens
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val BackParallax = 0.12f
// A conversation switch keeps the same chrome. Fade only the upper layer so the canvas
// never shows through both pages at the midpoint.
private const val ChatTravel = 0.07f

/** A physical edge is independent of the reading direction. Keys and toolbar buttons use logical back. */
internal fun backDirection(edge: Int?, layout: LayoutDirection): Int = when (edge) {
    NavigationEvent.EDGE_LEFT -> 1
    NavigationEvent.EDGE_RIGHT -> -1
    else -> if (layout == LayoutDirection.Rtl) -1 else 1
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.betweenChats() =
    initialState.destination.route?.startsWith("chat/") == true &&
        targetState.destination.route?.startsWith("chat/") == true

private fun AnimatedContentTransitionScope<NavBackStackEntry>.betweenPlugins() =
    initialState.destination.route?.startsWith("plugin/") == true &&
        targetState.destination.route?.startsWith("plugin/") == true

private fun AnimatedContentTransitionScope<NavBackStackEntry>.betweenSameChrome() =
    betweenChats() || betweenPlugins()

private class RouteSwipe(val source: NavBackStackEntry, val edge: Int)

/** A quick flick can start and finish before Navigation Compose builds its first transition. */
@Composable
private fun rememberRouteSwipe(navController: NavHostController): (NavBackStackEntry) -> Int? {
    val events = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher?.transitionState
    val pending = remember(navController, events) { mutableStateOf<RouteSwipe?>(null) }
    LaunchedEffect(navController, events) {
        if (events == null) return@LaunchedEffect
        // Capture the physical edge synchronously, even when all callbacks arrive in one frame.
        withContext(Dispatchers.Main.immediate) {
            var dragging = false
            events.collect { state ->
                val back = state is NavigationEventTransitionState.InProgress &&
                    state.direction == NavigationEventTransitionState.TRANSITIONING_BACK
                if (back && !dragging) {
                    val edge = state.latestEvent.swipeEdge
                    pending.value = if (edge == NavigationEvent.EDGE_LEFT || edge == NavigationEvent.EDGE_RIGHT) {
                        navController.currentBackStackEntry?.let { RouteSwipe(it, edge) }
                    } else null
                } else if (!back && dragging) {
                    val released = pending.value
                    if (released != null) launch {
                        // A cancellation stays on the source. A pop keeps its edge until the source leaves.
                        withFrameNanos { }
                        if (navController.currentBackStackEntry !== released.source) {
                            navController.visibleEntries.first { released.source !in it }
                        }
                        if (pending.value === released) pending.value = null
                    }
                }
                dragging = back
            }
        }
    }
    return remember(pending) { { entry -> pending.value?.takeIf { it.source === entry }?.edge } }
}

/** Navigation Compose owns progress, cancellation and the actual stack mutation. */
@Composable
internal fun SolNavHost(
    navController: NavHostController,
    startDestination: String,
    modifier: Modifier = Modifier,
    builder: NavGraphBuilder.() -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val layout = LocalLayoutDirection.current
    val forward = backDirection(null, layout)
    val swipeEdge = rememberRouteSwipe(navController)
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier.clipToBounds(),
        enterTransition = {
            if (reduced) EnterTransition.None
            else if (betweenSameChrome()) fadeIn(tween(SolMotionTokens.TAB_CONTENT_MS)) +
                slideInHorizontally(tween(SolMotionTokens.TAB_CONTENT_MS, easing = GaliaisMotion.NavEasing)) {
                    (forward * it * ChatTravel).roundToInt()
                }
            else slideInHorizontally(tween(GaliaisMotion.NAV_ENTER_DURATION, easing = GaliaisMotion.NavEasing)) { forward * it }
        },
        exitTransition = {
            if (reduced) ExitTransition.None
            else if (betweenSameChrome()) ExitTransition.KeepUntilTransitionsFinished
            else slideOutHorizontally(tween(GaliaisMotion.NAV_ENTER_DURATION, easing = GaliaisMotion.NavEasing)) {
                (-forward * it * BackParallax).roundToInt()
            }
        },
        popEnterTransition = {
            val edge = swipeEdge(initialState)
            val sign = backDirection(edge, layout)
            if (reduced || (edge == null && betweenSameChrome())) EnterTransition.None
            else slideInHorizontally(tween(GaliaisMotion.NAV_EXIT_DURATION,
                easing = if (edge == null) GaliaisMotion.NavEasing else LinearEasing)) {
                (-sign * it * BackParallax).roundToInt()
            }
        },
        popExitTransition = {
            val edge = swipeEdge(initialState)
            val sign = backDirection(edge, layout)
            if (reduced) ExitTransition.None
            else if (edge == null && betweenSameChrome()) fadeOut(tween(SolMotionTokens.TAB_CONTENT_MS)) +
                slideOutHorizontally(tween(SolMotionTokens.TAB_CONTENT_MS, easing = GaliaisMotion.NavEasing)) {
                    (sign * it * ChatTravel).roundToInt()
                }
            else slideOutHorizontally(tween(GaliaisMotion.NAV_EXIT_DURATION,
                easing = if (edge == null) GaliaisMotion.NavEasing else LinearEasing)) { sign * it }
        },
        builder = builder,
    )
}

internal class BackPreview(val direction: Int) {
    val progress = Animatable(0f)
    var committing = false
}

/** Local stacks such as tabs have no NavBackStackEntry. Keep their model unchanged until commit. */
@Composable
internal fun rememberBackPreview(page: Any, enabled: Boolean, onBack: () -> Unit): BackPreview? {
    val reduced = LocalReducedMotion.current
    val layout = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()
    val session = remember(page, enabled, reduced) { mutableStateOf<BackPreview?>(null) }
    val current by rememberUpdatedState(session)
    val commit by rememberUpdatedState(onBack)
    PredictiveBackHandler(enabled = enabled) { events ->
        if (session.value?.committing == true) {
            events.collect {}
            return@PredictiveBackHandler
        }
        var drag: BackPreview? = null
        try {
            events.collect { event ->
                if (session !== current || reduced || !event.progress.isFinite()) return@collect
                val preview = drag ?: BackPreview(backDirection(event.swipeEdge, layout)).also {
                    drag = it
                    session.value = it
                    SmartRefreshRateController.boostInteractive()
                }
                preview.progress.snapTo(event.progress.coerceIn(0f, 1f))
            }
        } catch (cancel: CancellationException) {
            drag?.let { preview ->
                scope.launch {
                    preview.progress.animateTo(0f, tween(130, easing = GaliaisMotion.NavEasing))
                    if (session.value === preview) session.value = null
                }
            }
            throw cancel
        }
        if (session !== current) return@PredictiveBackHandler
        val preview = drag
        if (preview == null) {
            session.value = null
            commit()
        } else {
            preview.committing = true
            scope.launch {
                val remaining = (180 * (1f - preview.progress.value)).roundToInt()
                preview.progress.animateTo(1f, tween(remaining, easing = GaliaisMotion.NavEasing))
                if (session === current && session.value === preview) {
                    session.value = null
                    commit()
                }
            }
        }
    }
    return session.value
}

private fun Modifier.consumePageTouches() = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** Clip the previous page in its own coordinates, leaving the shared canvas stationary. */
internal class BackReveal(width: Int, direction: Int, progress: Float) : Shape {
    val translationX = -direction * width * BackParallax * (1f - progress)
    private val revealed = width * progress
    private val start = (if (direction > 0) 0f else width - revealed) - translationX

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline.Rectangle {
        return Outline.Rectangle(Rect(
            left = start.coerceIn(0f, size.width),
            top = 0f,
            right = (start + revealed).coerceIn(0f, size.width),
            bottom = size.height,
        ))
    }
}

@Composable
private fun rememberCappedPageLifecycleOwner(active: Boolean): LifecycleOwner {
    val parentOwner = LocalLifecycleOwner.current
    val activeState = rememberUpdatedState(active)
    val owner = remember(parentOwner) {
        object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
            fun sync() {
                if (registry.currentState == Lifecycle.State.DESTROYED) return
                val parentState = parentOwner.lifecycle.currentState
                val cap = if (activeState.value) Lifecycle.State.RESUMED else Lifecycle.State.CREATED
                val target = if (parentState.isAtLeast(cap)) cap else parentState
                if (target != Lifecycle.State.INITIALIZED && registry.currentState != target) {
                    registry.currentState = target
                }
            }
        }.also { it.sync() }
    }
    if (active) owner.sync()
    SideEffect { owner.sync() }
    DisposableEffect(parentOwner, owner) {
        owner.sync()
        val observer = LifecycleEventObserver { _, _ -> owner.sync() }
        parentOwner.lifecycle.addObserver(observer)
        onDispose {
            parentOwner.lifecycle.removeObserver(observer)
            if (owner.registry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                owner.registry.currentState = Lifecycle.State.DESTROYED
            }
        }
    }
    return owner
}

/** Only place visible pages. Back gestures take precedence over interrupted tab motion. */
@Composable
internal fun <T : Any> PageLayers(
    pages: List<T>,
    active: T,
    modifier: Modifier,
    previous: T? = null,
    preview: BackPreview? = null,
    change: TabChange<T>? = null,
    inputEnabled: Boolean = true,
    content: @Composable (T) -> Unit,
) {
    val parentActive = LocalPageAnimationsActive.current && inputEnabled
    val activeIndex = pages.indexOf(active)
    val previewIndex = if (preview != null && previous != null && previous != active) pages.indexOf(previous) else -1
    val gesture = preview.takeIf { previewIndex >= 0 }
    val switch = change.takeIf { gesture == null }
    val outgoingIndex = if (switch != null) pages.indexOf(switch.outgoing) else -1
    val trailingIndex = switch?.trailing?.let { pages.indexOf(it.tab) } ?: -1
    // Source-over fades the lower page twice. Sum the weighted pages on a transparent
    // layer so their common pixels keep full coverage, without adding the backdrop.
    val viewport = modifier.graphicsLayer {
        clip = true
        compositingStrategy = if (outgoingIndex >= 0) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    }
    Layout(
        modifier = if (gesture == null) viewport else viewport.consumePageTouches(),
        content = {
            pages.forEach { page ->
                key(page) {
                    val current = page == active
                    val layer = when {
                        page == switch?.outgoing || page == switch?.trailing?.tab || !inputEnabled -> Modifier
                            .clearAndSetSemantics {}.consumePageTouches().onPreviewKeyEvent { true }
                        !current -> Modifier.clearAndSetSemantics {}.onPreviewKeyEvent { true }
                        else -> Modifier
                    }
                    val visibleInTransition = current ||
                        (gesture != null && page == previous) ||
                        page == switch?.outgoing ||
                        page == switch?.trailing?.tab
                    val pageLifecycleOwner = rememberCappedPageLifecycleOwner(parentActive && visibleInTransition)
                    CompositionLocalProvider(
                        LocalPageAnimationsActive provides (parentActive && current),
                        LocalLifecycleOwner provides pageLifecycleOwner,
                    ) {
                        Box(layer, propagateMinConstraints = true) { content(page) }
                    }
                }
            }
        },
    ) { children, constraints ->
        val front = children[activeIndex].measure(constraints)
        val behind = children.getOrNull(if (gesture != null) previewIndex else outgoingIndex)?.measure(constraints)
        val trailing = children.getOrNull(trailingIndex)?.measure(constraints)
        val travel = (front.width * 0.07f).coerceAtMost(24.dp.toPx())
        layout(front.width, front.height) {
            if (gesture != null && behind != null) {
                behind.placeWithLayer(0, 0, zIndex = -1f) {
                    val reveal = BackReveal(front.width, gesture.direction, gesture.progress.value)
                    translationX = reveal.translationX
                    shape = reveal
                    clip = true
                }
                front.placeWithLayer(0, 0) {
                    translationX = gesture.direction * front.width * gesture.progress.value
                }
            } else if (switch != null && behind != null) {
                trailing?.placeWithLayer(0, 0, zIndex = -2f) {
                    translationX = travel * switch.trailingOffset
                    alpha = switch.trailingAlpha
                }
                behind.placeWithLayer(0, 0, zIndex = if (switch.outgoingOnTop) 1f else -1f) {
                    translationX = travel * switch.outgoingOffset
                    alpha = if (trailing != null) switch.outgoingAlpha else 1f - switch.incomingAlpha
                    if (trailing != null || switch.outgoingOnTop) blendMode = BlendMode.Plus
                }
                front.placeWithLayer(0, 0) {
                    translationX = travel * switch.incomingOffset
                    alpha = switch.incomingAlpha
                    if (!switch.outgoingOnTop) blendMode = BlendMode.Plus
                }
            } else {
                front.place(0, 0)
            }
        }
    }
}

// Only the outer stack owns the backdrop. A standalone scaffold still paints its own.
private val LocalStackHasCanvas = staticCompositionLocalOf { false }

/** 全局统一导航回调：让深层设置卡片（如高级设置、原生配置文件编辑）直接走 SolNavHost 推入转场，消除 Dialog 硬切。 */
internal val LocalAppNavigate = staticCompositionLocalOf<((String) -> Unit)?> { null }

@Composable
internal fun Modifier.subPageCanvas(): Modifier =
    if (LocalStackHasCanvas.current) this else galiaisCanvasBackground()

/**
 * 本地子页栈（如主题页 → 组件画廊 → 组件详情）：复用与 SolNavHost 完全一致的 100% 水平推入 + 12% 视差退场与预测返回手势。
 */
@Composable
internal fun <T : Any> LocalPageStack(
    active: T,
    previous: T?,
    onBack: () -> Unit,
    depth: Int = if (previous == null) 0 else 1,
    content: @Composable (T) -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val layout = LocalLayoutDirection.current
    val forwardDir = backDirection(null, layout)
    val preview = rememberBackPreview(active, previous != null && LocalPageAnimationsActive.current, onBack)
    var settledPage by remember { mutableStateOf(active) }
    var settledDepth by remember { mutableStateOf(depth) }
    var outgoingPage by remember { mutableStateOf<T?>(null) }
    var transitionForward by remember { mutableStateOf(true) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(active, depth, reduced) {
        if (active == settledPage) return@LaunchedEffect
        val isForward = depth >= settledDepth
        val prev = settledPage
        settledPage = active
        settledDepth = depth
        if (reduced || preview != null) {
            outgoingPage = null
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        outgoingPage = prev
        transitionForward = isForward
        SmartRefreshRateController.boostInteractive()
        progress.snapTo(0f)
        try {
            progress.animateTo(
                1f,
                tween(
                    durationMillis = if (isForward) GaliaisMotion.NAV_ENTER_DURATION else GaliaisMotion.NAV_EXIT_DURATION,
                    easing = GaliaisMotion.NavEasing,
                ),
            )
        } finally {
            if (settledPage == active) outgoingPage = null
        }
    }
    val behind = when {
        preview != null -> previous
        outgoingPage != null && outgoingPage != active -> outgoingPage
        else -> null
    }
    val pages = if (behind != null && behind != active) listOf(active, behind) else listOf(active)
    val parentActive = LocalPageAnimationsActive.current
    val canvas = Modifier.fillMaxSize().subPageCanvas()
    CompositionLocalProvider(LocalStackHasCanvas provides true) {
        val viewport = canvas.graphicsLayer { clip = true }
        Layout(
            modifier = if (preview == null && outgoingPage == null) viewport else viewport.consumePageTouches(),
            content = {
                pages.forEach { page ->
                    key(page) {
                        val isCurrent = page == active
                        val layer = if (isCurrent) Modifier else Modifier.clearAndSetSemantics {}.consumePageTouches().onPreviewKeyEvent { true }
                        val pageLifecycleOwner = rememberCappedPageLifecycleOwner(parentActive && (isCurrent || page == behind))
                        CompositionLocalProvider(
                            LocalPageAnimationsActive provides (parentActive && isCurrent),
                            LocalLifecycleOwner provides pageLifecycleOwner,
                        ) {
                            Box(layer, propagateMinConstraints = true) { content(page) }
                        }
                    }
                }
            },
        ) { children, constraints ->
            val front = children[0].measure(constraints)
            val back = children.getOrNull(1)?.measure(constraints)
            layout(front.width, front.height) {
                if (preview != null && back != null) {
                    back.placeWithLayer(0, 0, zIndex = -1f) {
                        val reveal = BackReveal(front.width, preview.direction, preview.progress.value)
                        translationX = reveal.translationX
                        shape = reveal
                        clip = true
                    }
                    front.placeWithLayer(0, 0) {
                        translationX = preview.direction * front.width * preview.progress.value
                    }
                } else if (back != null && progress.value < 1f) {
                    val p = progress.value.coerceIn(0f, 1f)
                    if (transitionForward) {
                        back.placeWithLayer(0, 0, zIndex = -1f) {
                            translationX = -forwardDir * front.width * BackParallax * p
                        }
                        front.placeWithLayer(0, 0, zIndex = 1f) {
                            translationX = forwardDir * front.width * (1f - p)
                        }
                    } else {
                        front.placeWithLayer(0, 0, zIndex = -1f) {
                            translationX = -forwardDir * front.width * BackParallax * (1f - p)
                        }
                        back.placeWithLayer(0, 0, zIndex = 1f) {
                            translationX = forwardDir * front.width * p
                        }
                    }
                } else {
                    front.place(0, 0)
                }
            }
        }
    }
}

/**
 * 全屏独立弹窗子页统一进退场容器：消除 Dialog `windowAnimations=0` 带来的硬切，
 * 提供与 SolNavHost 一致的水平推入/滑出动效与边缘预测返回手势。
 */
@Composable
internal fun SolFullscreenPageHost(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    interceptBack: Boolean = true,
    content: @Composable (requestClose: () -> Unit) -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val layout = LocalLayoutDirection.current
    val forwardDir = backDirection(null, layout)
    val scope = rememberCoroutineScope()
    val slideFraction = remember { Animatable(if (reduced) 0f else 1f) }
    var closing by remember { mutableStateOf(false) }
    val latestDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(reduced) {
        if (!reduced && !closing) {
            SmartRefreshRateController.boostInteractive()
            slideFraction.animateTo(0f, tween(GaliaisMotion.NAV_ENTER_DURATION, easing = GaliaisMotion.NavEasing))
        } else if (reduced) {
            slideFraction.snapTo(0f)
        }
    }

    val requestClose: () -> Unit = remember(reduced) {
        {
            if (!closing) {
                closing = true
                if (reduced) {
                    latestDismiss()
                } else {
                    scope.launch {
                        SmartRefreshRateController.boostInteractive()
                        val remaining = (GaliaisMotion.NAV_EXIT_DURATION * (1f - slideFraction.value.coerceIn(0f, 1f))).roundToInt().coerceAtLeast(60)
                        slideFraction.animateTo(1f, tween(remaining, easing = GaliaisMotion.NavEasing))
                        latestDismiss()
                    }
                }
            }
        }
    }

    PredictiveBackHandler(enabled = interceptBack && !closing) { events ->
        var dragged = false
        try {
            events.collect { event ->
                if (reduced || !event.progress.isFinite()) return@collect
                dragged = true
                slideFraction.snapTo(event.progress.coerceIn(0f, 1f))
            }
        } catch (cancel: CancellationException) {
            if (dragged) {
                scope.launch {
                    slideFraction.animateTo(0f, tween(140, easing = GaliaisMotion.NavEasing))
                }
            }
            throw cancel
        }
        requestClose()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = forwardDir * size.width * slideFraction.value
            },
    ) {
        content(requestClose)
    }
}
