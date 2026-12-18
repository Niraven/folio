package dev.kiri.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.kiri.audio.MicRoute
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class SurfaceInputMode { DIRECT, TRACKPAD }

@Composable
fun SessionControls(
    modifier: Modifier,
    statusSummary: String,
    streamHealthy: Boolean,
    inputMode: SurfaceInputMode,
    mirror: Boolean,
    isZoomed: Boolean,
    canFill: Boolean,
    agentState: String,
    micTransmitting: Boolean,
    micRoute: MicRoute,
    skydiveArming: Boolean = false,
    audioPlaying: Boolean,
    onAudio: () -> Unit,
    onToggleMirror: () -> Unit,
    onToggleFill: () -> Unit,
    onDisconnect: () -> Unit,
    onToggleInputMode: () -> Unit,
    onMic: () -> Unit,
    onSkydive: () -> Unit,
    onKeyboard: () -> Unit,
    onWindows: () -> Unit,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onSpotlight: () -> Unit = {},
    onAppSwitch: () -> Unit = {},
    onEsc: () -> Unit = {},
    onPasteToMac: () -> Unit = {},
    onCopyFromMac: () -> Unit = {}
) {
    val colors = KiriTheme.colors
    var expanded by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var idleDimmed by remember { mutableStateOf(false) }
    // Fractions of available travel, measured from the bottom right.
    var edge by rememberSaveable { mutableFloatStateOf(0f) }
    var lift by rememberSaveable { mutableFloatStateOf(0f) }

    val scope = rememberCoroutineScope()
    var settle by remember { mutableStateOf<Job?>(null) }
    val view = LocalView.current
    val motion = KiriTheme.motion
    val dockSurface = colors.surface.copy(alpha = 0.94f)
    val popoverSurface = colors.surface.copy(alpha = 0.96f)
    val dockBorder = colors.hairline
    val pad = inputMode == SurfaceInputMode.TRACKPAD
    var hint by remember { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    LaunchedEffect(interactionTick, expanded, micTransmitting) {
        idleDimmed = false
        delay(4200)
        hint = false
        idleDimmed = !expanded && !micTransmitting
    }
    val opacity by animateFloatAsState(if (idleDimmed) .88f else 1f, tween(160), label = "Dock")
    BoxWithConstraints(modifier, contentAlignment = Alignment.BottomEnd) {
        val viewportWidth = constraints.maxWidth
        val height = constraints.maxHeight
        val viewportMaxHeight = maxHeight
        val compact = maxWidth < 490.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        var dock by remember { mutableStateOf(IntSize.Zero) }
        val spanX by rememberUpdatedState((viewportWidth - dock.width).coerceAtLeast(0).toFloat())
        val spanY by rememberUpdatedState((height - dock.height).coerceAtLeast(0).toFloat())
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
            if (expanded) Box(Modifier.matchParentSize().pointerInput(Unit) {
                detectTapGestures { expanded = false; interactionTick++ }
            })
            val left by remember { derivedStateOf { edge > .5f } }
            val below by remember { derivedStateOf { lift > .5f } }
            val gap = with(LocalDensity.current) { 8.dp.toPx() }
            val availablePx = (if (below) spanY * lift else spanY * (1f - lift)) - gap
            val room = with(LocalDensity.current) {
                availablePx.coerceAtLeast(0f).toDp()
            }.coerceAtMost((viewportMaxHeight - 80.dp).coerceAtLeast(0.dp))
            val help = if (pad) {
                "Slide to move. Tap to click. Double-tap and hold to drag. Two fingers: scroll Mac, pinch to zoom, or tap for right-click."
            } else {
                "Tap to click. Hold for right-click. Drag to move items. Two fingers: scroll (or pan while zoomed), pinch to zoom, or tap for right-click."
            }
            val origin = TransformOrigin(if (left) .12f else .88f, if (below) 0f else 1f)
            AnimatedVisibility(visible = expanded || hint, modifier = Modifier.heightIn(max = room).graphicsLayer {
                    val align = if (left) size.width - dock.width else 0f
                    translationX = (-spanX * edge + align).coerceIn((size.width - viewportWidth).coerceAtMost(0f), 0f)
                    translationY = -spanY * lift + if (below) size.height + gap else -dock.height - gap
                },
                enter = fadeIn(tween(120, easing = motion.enter)) + scaleIn(tween(160, easing = motion.enter), initialScale = .96f, transformOrigin = origin),
                exit = fadeOut(tween(90, easing = motion.exit)) + scaleOut(tween(110, easing = motion.exit), targetScale = .97f, transformOrigin = origin)) {
                Column(Modifier.widthIn(max = 288.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(popoverSurface)
                    .border(1.dp, dockBorder, RoundedCornerShape(16.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp)) {
                    Text(help, style = KiriTheme.type.body, color = colors.inkDim)
                    if (expanded) {
                        Text(statusSummary, Modifier.padding(top = 8.dp, bottom = 10.dp), style = KiriTheme.type.numericSmall,
                            color = if (streamHealthy) colors.inkDim else colors.arm)
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            @Composable fun quickChip(
                                label: String,
                                description: String = label,
                                accent: Boolean = false,
                                action: () -> Unit
                            ) {
                                val interaction = remember { MutableInteractionSource() }
                                val pressed by interaction.collectIsPressedAsState()
                                val pressScale by animateFloatAsState(
                                    if (pressed) 0.97f else 1f,
                                    tween(120, easing = motion.enter),
                                    label = "QuickChipPress"
                                )
                                Box(
                                    Modifier
                                        .height(40.dp)
                                        .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                        .clip(KiriTheme.shapes.chip)
                                        .background(
                                            when {
                                                pressed -> colors.elevated
                                                accent -> colors.cobalt.copy(alpha = 0.16f)
                                                else -> colors.elevated.copy(alpha = 0.65f)
                                            }
                                        )
                                        .border(
                                            1.dp,
                                            if (accent) colors.cobalt.copy(alpha = 0.55f) else colors.hairline,
                                            KiriTheme.shapes.chip
                                        )
                                        .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                            expanded = false; interactionTick++; action()
                                        }
                                        .semantics { contentDescription = description }
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
                                        color = colors.ink,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            quickChip("Spotlight", "Open Mac Spotlight", accent = true, action = onSpotlight)
                            quickChip("⌘Tab", "Switch Mac apps", action = onAppSwitch)
                            quickChip("Esc", "Send Escape key", action = onEsc)
                            quickChip("Paste", "Paste phone clipboard to Mac", action = onPasteToMac)
                            quickChip("Copy", "Copy from Mac to phone clipboard", action = onCopyFromMac)
                        }
                        Spacer(Modifier.height(8.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        Spacer(Modifier.height(4.dp))
                        @Composable fun item(label: String, tint: Color = colors.ink, action: () -> Unit) {
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                if (pressed) 0.97f else 1f,
                                tween(120, easing = motion.enter),
                                label = "MenuItemPress"
                            )
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                .clip(KiriTheme.shapes.chip)
                                .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                    expanded = false; interactionTick++; action()
                                }
                                .background(if (pressed) colors.elevated else Color.Transparent)
                                .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.CenterStart) {
                                Text(label, style = KiriTheme.type.body, color = tint, maxLines = 1, softWrap = false)
                            }
                        }
                        if (compact) item("Windows", action = onWindows)
                        if (canFill || isZoomed) item(if (isZoomed) "Fit Mac screen" else "Fill screen", action = onToggleFill)
                        item(if (mirror) "Switch to Fold desktop" else "Switch to Mirror Mac", action = onToggleMirror)
                        item(if (audioPlaying) "Mute Mac audio" else "Play Mac audio", action = onAudio)
                        item("Refresh video", action = onRefresh)
                        item("Reconnect", action = onReconnect)
                        item("Disconnect", tint = colors.alert, action = onDisconnect)
                        item("Reset toolbar position") { settle?.cancel(); edge = 0f; lift = 0f }
                        if (agentState == "Running") item("Pause agent", action = onPause)
                        if (agentState == "Running" || agentState == "Paused") item("Stop agent", tint = colors.alert, action = onStop)
                    }
                }
            }
            Row(Modifier.onSizeChanged { dock = it }.graphicsLayer {
                translationX = -edge * spanX
                translationY = -lift * spanY
                alpha = opacity
            }.clip(KiriTheme.shapes.capsule)
                .background(dockSurface)
                .border(1.dp, dockBorder, KiriTheme.shapes.capsule)
                .pointerInput(Unit) {
                    val tracker = VelocityTracker()
                    var travel = Offset.Zero
                    fun snap(vx: Float) {
                        if (spanX <= 0f) return
                        val start = edge
                        val speed = -vx / spanX
                        val end = if (start + speed * .12f > .5f) 1f else 0f
                        settle?.cancel()
                        settle = scope.launch {
                            animate(start, end, initialVelocity = speed, animationSpec = spring(dampingRatio = .94f, stiffness = 520f)) { x, _ ->
                                edge = x.coerceIn(0f, 1f)
                            }
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    detectDragGestures(
                        onDragStart = {
                            settle?.cancel(); interactionTick++; hint = false; expanded = false
                            tracker.resetTracking(); travel = Offset.Zero
                        },
                        onDragEnd = { snap(tracker.calculateVelocity().x) },
                        onDragCancel = { snap(0f) }
                    ) { change, delta ->
                        change.consume()
                        travel += delta
                        tracker.addPosition(change.uptimeMillis, travel)
                        if (spanX > 0f) edge = (edge - delta.x / spanX).coerceIn(0f, 1f)
                        if (spanY > 0f) lift = (lift - delta.y / spanY).coerceIn(0f, 1f)
                    }
                }.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                @Composable fun key(label: String, selectedNow: Boolean = false, description: String = label,
                    detail: String? = null, cobalt: Boolean = false, action: () -> Unit) {
                    val active by animateFloatAsState(if (selectedNow) 1f else 0f, tween(120, easing = motion.enter), label = "Input selection")
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val pressScale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120, easing = motion.enter), label = "KeyPress")
                    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                        .clip(KiriTheme.shapes.capsule)
                        .background(
                            when {
                                active > 0.01f -> colors.cobalt.copy(alpha = active)
                                pressed -> colors.elevated
                                cobalt -> colors.cobalt.copy(alpha = .15f)
                                else -> Color.Transparent
                            }
                        )
                        .border(1.dp, if (cobalt) colors.cobalt.copy(alpha = .55f)
                            else Color.White.copy(alpha = .12f * active), KiriTheme.shapes.capsule)
                        .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                            interactionTick++; expanded = false; hint = false; action()
                        }
                        .semantics { contentDescription = description; if (label == "Touch" || label == "Trackpad") selected = selectedNow }
                        .padding(horizontal = if (compact) 10.dp else 13.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                label,
                                style = KiriTheme.type.body.copy(fontWeight = if (selectedNow) FontWeight.Medium else FontWeight.Normal),
                                color = when {
                                    label == "Mute" -> colors.live
                                    selectedNow -> colors.ink
                                    else -> colors.ink.copy(alpha = 0.84f)
                                },
                                maxLines = 1,
                                softWrap = false
                            )
                            if (detail != null) Text(detail, style = KiriTheme.type.numericSmall,
                                color = if (detail == "Routed") colors.live else colors.inkDim,
                                maxLines = 1, softWrap = false)
                        }
                    }
                }
                Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    key(
                        label = if (pad) "Trackpad" else "Touch",
                        selectedNow = pad,
                        description = if (pad) "Trackpad mode, tap to switch to Touch" else "Touch mode, tap to switch to Trackpad"
                    ) {
                        onToggleInputMode()
                        hint = true
                    }
                    Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(20.dp).background(colors.hairline))
                    key("Keyboard", action = onKeyboard)
                    if (!compact) key("Windows", action = onWindows)
                }
                // Keep the mic reachable on the cover display, even when the key row scrolls.
                val routeLabel = when (micRoute) {
                    MicRoute.OFF -> null
                    MicRoute.STARTING -> "Starting"
                    MicRoute.ROUTED -> "Routed"
                    MicRoute.LOST -> "Route lost"
                    MicRoute.TIMEOUT -> "No ACK"
                }
                key(if (micTransmitting) "Mute" else "Mic",
                    description = if (micTransmitting) "Mute microphone. ${routeLabel.orEmpty()}"
                        else "Start sending microphone audio", detail = routeLabel, action = onMic)
                key("Skydive", description = "Toggle Skydive when the microphone is routed",
                    detail = if (skydiveArming) "Arming…" else null,
                    cobalt = true, action = onSkydive)
                val overflowInteraction = remember { MutableInteractionSource() }
                val overflowPressed by overflowInteraction.collectIsPressedAsState()
                val overflowScale by animateFloatAsState(if (overflowPressed) 0.97f else 1f, tween(120, easing = motion.enter), label = "OverflowPress")
                Box(Modifier.size(48.dp)
                    .graphicsLayer { scaleX = overflowScale; scaleY = overflowScale }
                    .clip(CircleShape)
                    .background(if (expanded || overflowPressed) colors.elevated else Color.Transparent)
                    .clickable(interactionSource = overflowInteraction, indication = null, role = Role.Button) {
                        interactionTick++; hint = false; expanded = !expanded
                    }
                    .semantics { contentDescription = "Mac controls" }, contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(20.dp)) {
                        for (i in -1..1) drawCircle(colors.ink, 1.75.dp.toPx(), center + Offset(i * 6.dp.toPx(), 0f))
                    }
                }
            }
        }
    }
}