package dev.kiri.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.kiri.audio.MicRoute
import dev.kiri.session.HostCapabilities
import dev.kiri.session.SavedHost
import dev.kiri.session.StreamQualityMode
import dev.kiri.session.StreamStats
import dev.kiri.video.VideoSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

enum class SurfaceInputMode { DIRECT, TRACKPAD }

private val TACTILE_SPRING = spring<Float>(dampingRatio = 0.62f, stiffness = 520f)
private val DROPDOWN_SPRING = spring<Float>(dampingRatio = 0.78f, stiffness = 460f)

@Composable
fun SessionControls(
    modifier: Modifier,
    hostName: String = "Mac",
    hostCaps: HostCapabilities = HostCapabilities.DEFAULT_MACOS,
    savedHosts: List<SavedHost> = emptyList(),
    hostReachability: Map<String, Boolean> = emptyMap(),
    activeHostIp: String = "",
    visibleSize: VideoSize? = null,
    streamStatsFlow: StateFlow<StreamStats>? = null,
    onProbeHosts: () -> Unit = {},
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
    streamQualityMode: StreamQualityMode = StreamQualityMode.AUTO,
    onToggleStreamQuality: () -> Unit = {},
    onToggleFill: () -> Unit,
    onDisconnect: () -> Unit,
    onToggleInputMode: () -> Unit,
    onMic: () -> Unit,
    onSkydive: () -> Unit,
    onVoiceVoxtype: () -> Unit = {},
    onSwitchHost: (SavedHost) -> Unit = {},
    onAddMachine: () -> Unit = {},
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
    val dockGlass = Color(0xFF0A0D15).copy(alpha = 0.88f)
    val popoverGlass = Color(0xFF0B0F18).copy(alpha = 0.94f)
    val glassBorder = Color.White.copy(alpha = 0.14f)
    val pad = inputMode == SurfaceInputMode.TRACKPAD
    var hint by remember { mutableStateOf(false) }
    val isLinux = hostCaps.isLinux

    val hapticTap = {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        Unit
    }

    BackHandler(enabled = expanded) { expanded = false }
    LaunchedEffect(interactionTick, expanded, micTransmitting) {
        idleDimmed = false
        delay(4200)
        hint = false
        idleDimmed = !expanded && !micTransmitting
    }
    val opacity by animateFloatAsState(if (idleDimmed) 0.84f else 1f, tween(180), label = "DockOpacity")

    LaunchedEffect(expanded, savedHosts) {
        if (expanded) onProbeHosts()
    }

    BoxWithConstraints(modifier, contentAlignment = Alignment.BottomEnd) {
        val viewportWidth = constraints.maxWidth
        val height = constraints.maxHeight
        val viewportMaxHeight = maxHeight
        val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compact = maxWidth < 480.dp * fontScale
        val ultraCompact = maxWidth < 380.dp * fontScale
        var dock by remember { mutableStateOf(IntSize.Zero) }
        val spanX by rememberUpdatedState((viewportWidth - dock.width).coerceAtLeast(0).toFloat())
        val spanY by rememberUpdatedState((height - dock.height).coerceAtLeast(0).toFloat())

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
            if (expanded) {
                Box(Modifier.matchParentSize().pointerInput(Unit) {
                    detectTapGestures { expanded = false; interactionTick++ }
                })
            }

            val left by remember { derivedStateOf { edge > .5f } }
            val below by remember { derivedStateOf { lift > .5f } }
            val density = LocalDensity.current
            val gap = with(density) { 10.dp.toPx() }
            val room by remember(density, viewportMaxHeight, gap) {
                derivedStateOf {
                    if (!expanded && !hint) return@derivedStateOf 0.dp
                    val availablePx = (if (below) spanY * lift else spanY * (1f - lift)) - gap
                    with(density) { availablePx.coerceAtLeast(0f).toDp() }
                        .coerceAtMost((viewportMaxHeight - 80.dp).coerceAtLeast(0.dp))
                }
            }
            val help = if (pad) {
                "Trackpad: slide to move, tap to click, double-tap & hold to drag. Two fingers: scroll, pinch to zoom, or tap to right-click."
            } else {
                "Touch: tap to click, hold to right-click, drag to move. Two fingers: scroll or pan, pinch to zoom, or tap to right-click."
            }
            val origin = TransformOrigin(if (left) .12f else .88f, if (below) 0f else 1f)

            // Nimvo-style floating glass Controls dropdown (or brief gesture hint)
            AnimatedVisibility(
                visible = expanded || hint,
                modifier = Modifier
                    .heightIn(max = room)
                    .graphicsLayer {
                        val align = if (left) size.width - dock.width else 0f
                        translationX = (-spanX * edge + align).coerceIn((size.width - viewportWidth).coerceAtMost(0f), 0f)
                        translationY = -spanY * lift + if (below) size.height + gap else -dock.height - gap
                    },
                enter = fadeIn(tween(120, easing = motion.enter)) +
                    scaleIn(DROPDOWN_SPRING, initialScale = 0.92f, transformOrigin = origin),
                exit = fadeOut(tween(90, easing = motion.exit)) +
                    scaleOut(tween(100, easing = motion.exit), targetScale = 0.95f, transformOrigin = origin)
            ) {
                val cardShape = RoundedCornerShape(20.dp)
                Column(
                    Modifier
                        .widthIn(min = if (expanded) 280.dp else 220.dp, max = 304.dp)
                        .clip(cardShape)
                        .background(popoverGlass)
                        .border(1.dp, glassBorder, cardShape)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp)
                ) {
                    if (!expanded) {
                        Text(help, style = KiriTheme.type.body, color = colors.inkDim)
                    } else {
                        // Header: Host name + OS pill + live status
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (streamHealthy) colors.live else colors.arm)
                            )
                            Text(
                                text = hostName.ifBlank { if (isLinux) "Linux" else "Mac" },
                                style = KiriTheme.type.title,
                                color = colors.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Box(
                                Modifier
                                    .clip(KiriTheme.shapes.capsule)
                                    .background(colors.elevated.copy(alpha = 0.9f))
                                    .border(1.dp, glassBorder, KiriTheme.shapes.capsule)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = hostCaps.osDisplayLabel,
                                    style = KiriTheme.type.numericTiny,
                                    color = colors.inkDim,
                                    maxLines = 1
                                )
                            }
                        }
                        val stats = streamStatsFlow?.collectAsState()?.value
                        val statusSummary = buildList {
                            visibleSize?.let { add("${it.width}×${it.height}") }
                            if (stats != null) {
                                if (stats.rttMs > 0f) add("${stats.rttMs.roundToInt()}ms")
                                if (stats.fps > 0) add("${stats.fps}fps")
                                if (stats.lostFrames > 0) add("${stats.lostFrames} lost")
                            }
                        }.joinToString(" · ")
                        if (statusSummary.isNotBlank()) {
                            Text(
                                text = statusSummary,
                                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                                style = KiriTheme.type.numericSmall,
                                color = if (streamHealthy) colors.inkDim else colors.arm,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Spacer(Modifier.height(10.dp))
                        }

                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        Spacer(Modifier.height(10.dp))

                        // OS-Aware 1-Tap Quick Action Chips Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            @Composable
                            fun QuickChip(
                                label: String,
                                description: String = label,
                                accent: Boolean = false,
                                action: () -> Unit
                            ) {
                                val interaction = remember { MutableInteractionSource() }
                                val pressed by interaction.collectIsPressedAsState()
                                val pressScale by animateFloatAsState(
                                    if (pressed) 0.91f else 1f,
                                    TACTILE_SPRING,
                                    label = "QuickChipPress"
                                )
                                Box(
                                    Modifier
                                        .height(36.dp)
                                        .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                        .clip(KiriTheme.shapes.chip)
                                        .background(
                                            when {
                                                pressed -> colors.elevated
                                                accent -> colors.cobalt.copy(alpha = 0.22f)
                                                else -> colors.elevated.copy(alpha = 0.72f)
                                            }
                                        )
                                        .border(
                                            1.dp,
                                            if (accent) colors.cobalt.copy(alpha = 0.6f) else glassBorder,
                                            KiriTheme.shapes.chip
                                        )
                                        .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                            hapticTap()
                                            expanded = false
                                            interactionTick++
                                            action()
                                        }
                                        .semantics { contentDescription = description }
                                        .padding(horizontal = 11.dp),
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

                            if (isLinux) {
                                QuickChip("Launcher", "Open Linux launcher", accent = true, action = onSpotlight)
                                QuickChip("Alt+Tab", "Switch Linux windows", action = onAppSwitch)
                            } else {
                                QuickChip("Spotlight", "Open Mac Spotlight", accent = true, action = onSpotlight)
                                QuickChip("⌘Tab", "Switch Mac apps", action = onAppSwitch)
                            }
                            QuickChip("Esc", "Send Escape key", action = onEsc)
                            QuickChip("Paste", "Paste phone clipboard to host", action = onPasteToMac)
                            QuickChip("Copy", "Copy from host to phone clipboard", action = onCopyFromMac)
                        }

                        Spacer(Modifier.height(10.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        Spacer(Modifier.height(6.dp))

                        // Checkmark Toggle Rows (Nimvo style)
                        @Composable
                        fun CheckRow(label: String, checked: Boolean, action: () -> Unit) {
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                if (pressed) 0.96f else 1f,
                                TACTILE_SPRING,
                                label = "CheckRowPress"
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                    .clip(KiriTheme.shapes.chip)
                                    .background(if (pressed) colors.elevated else Color.Transparent)
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Checkbox) {
                                        hapticTap()
                                        expanded = false
                                        interactionTick++
                                        action()
                                    }
                                    .semantics { selected = checked }
                                    .padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(Modifier.width(16.dp), contentAlignment = Alignment.Center) {
                                    if (checked) {
                                        Text(
                                            "✓",
                                            style = KiriTheme.type.body.copy(fontWeight = FontWeight.Bold),
                                            color = colors.cobalt
                                        )
                                    }
                                }
                                Text(
                                    label,
                                    style = KiriTheme.type.body,
                                    color = if (checked) colors.ink else colors.inkDim,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        CheckRow("Screen as trackpad", checked = pad, action = onToggleInputMode)
                        if (canFill || isZoomed) {
                            CheckRow("Fill screen", checked = isZoomed, action = onToggleFill)
                        }
                        if (hostCaps.supportsAudioDown) {
                            CheckRow("Play host audio", checked = audioPlaying, action = onAudio)
                        }
                        if (hostCaps.supportsVirtualDisplay) {
                            CheckRow("Mirror display", checked = mirror, action = onToggleMirror)
                        }
                        CheckRow(
                            "Stream: ${streamQualityMode.label}",
                            checked = streamQualityMode != StreamQualityMode.AUTO,
                            action = onToggleStreamQuality
                        )

                        // Switch Machine & Add Machine Section
                        @Composable
                        fun AddMachineRow(label: String) {
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                if (pressed) 0.96f else 1f,
                                TACTILE_SPRING,
                                label = "AddMachinePress"
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                    .clip(KiriTheme.shapes.chip)
                                    .background(if (pressed) colors.elevated else Color.Transparent)
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                        hapticTap()
                                        expanded = false
                                        interactionTick++
                                        onAddMachine()
                                    }
                                    .padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "+",
                                    style = KiriTheme.type.title.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.cobalt
                                )
                                Text(
                                    text = label,
                                    style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
                                    color = colors.cobalt,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        if (savedHosts.size > 1) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "SWITCH MACHINE",
                                style = KiriTheme.type.label,
                                color = colors.inkFaint,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 176.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                for (saved in savedHosts) {
                                    key(saved.ip) {
                                        val isCurrent = saved.ip == activeHostIp
                                        val isOnline = isCurrent || hostReachability[saved.ip] == true
                                        val interaction = remember { MutableInteractionSource() }
                                        val pressed by interaction.collectIsPressedAsState()
                                        val pressScale by animateFloatAsState(
                                            if (pressed) 0.96f else 1f,
                                            TACTILE_SPRING,
                                            label = "HostSwitchPress"
                                        )
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 42.dp)
                                                .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                                .clip(KiriTheme.shapes.chip)
                                                .background(
                                                    when {
                                                        pressed -> colors.elevated
                                                        isCurrent -> colors.cobalt.copy(alpha = 0.14f)
                                                        else -> Color.Transparent
                                                    }
                                                )
                                                .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                                    hapticTap()
                                                    expanded = false
                                                    interactionTick++
                                                    if (!isCurrent) onSwitchHost(saved)
                                                }
                                                .padding(horizontal = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Box(
                                                Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(if (isOnline) colors.live else colors.inkFaint.copy(alpha = 0.35f))
                                                    .border(
                                                        1.dp,
                                                        if (isOnline) colors.live else colors.inkFaint,
                                                        CircleShape
                                                    )
                                            )
                                            Text(
                                                text = saved.name,
                                                style = KiriTheme.type.body.copy(
                                                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal
                                                ),
                                                color = if (isCurrent) colors.ink else colors.inkDim,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = saved.osLabel,
                                                style = KiriTheme.type.numericTiny,
                                                color = colors.inkFaint,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            AddMachineRow("Add machine")
                        } else {
                            Spacer(Modifier.height(4.dp))
                            AddMachineRow("Add another machine…")
                        }

                        // Session Actions
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                        Spacer(Modifier.height(4.dp))

                        @Composable
                        fun ActionRow(label: String, tint: Color = colors.ink, action: () -> Unit) {
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                if (pressed) 0.96f else 1f,
                                TACTILE_SPRING,
                                label = "ActionRowPress"
                            )
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                    .clip(KiriTheme.shapes.chip)
                                    .background(if (pressed) colors.elevated else Color.Transparent)
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                        hapticTap()
                                        expanded = false
                                        interactionTick++
                                        action()
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(label, style = KiriTheme.type.body, color = tint, maxLines = 1, softWrap = false)
                            }
                        }

                        if (compact) ActionRow("Windows", action = onWindows)
                        ActionRow("Refresh video", action = onRefresh)
                        ActionRow("Reconnect", action = onReconnect)
                        ActionRow("Reset toolbar") { settle?.cancel(); edge = 0f; lift = 0f }
                        if (agentState == "Running") ActionRow("Pause agent", action = onPause)
                        if (agentState == "Running" || agentState == "Paused") {
                            ActionRow("Stop agent", tint = colors.alert, action = onStop)
                        }
                        ActionRow("Disconnect", tint = colors.alert, action = onDisconnect)
                    }
                }
            }

            // Ultra-Slim Icon-First Glass Bottom Rail
            Row(
                Modifier
                    .onSizeChanged { dock = it }
                    .graphicsLayer {
                        translationX = -edge * spanX
                        translationY = -lift * spanY
                        alpha = opacity
                    }
                    .clip(KiriTheme.shapes.capsule)
                    .background(dockGlass)
                    .border(1.dp, glassBorder, KiriTheme.shapes.capsule)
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
                                animate(
                                    start,
                                    end,
                                    initialVelocity = speed,
                                    animationSpec = spring(dampingRatio = .88f, stiffness = 520f)
                                ) { x, _ ->
                                    edge = x.coerceIn(0f, 1f)
                                }
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                        detectDragGestures(
                            onDragStart = {
                                settle?.cancel()
                                interactionTick++
                                hint = false
                                expanded = false
                                tracker.resetTracking()
                                travel = Offset.Zero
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
                    }
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                @Composable
                fun RailIconButton(
                    description: String,
                    selectedNow: Boolean = false,
                    tint: Color = colors.ink.copy(alpha = 0.88f),
                    bgFill: Color = Color.Transparent,
                    borderColor: Color = Color.Transparent,
                    badgeColor: Color? = null,
                    badgePulse: Boolean = false,
                    action: () -> Unit,
                    icon: @Composable (Color) -> Unit
                ) {
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val pressScale by animateFloatAsState(
                        if (pressed) 0.91f else 1f,
                        TACTILE_SPRING,
                        label = "RailIconPress"
                    )
                    val resolvedBg = when {
                        pressed -> colors.elevated
                        selectedNow -> colors.cobalt.copy(alpha = 0.28f)
                        else -> bgFill
                    }
                    val resolvedBorder = when {
                        selectedNow -> colors.cobalt.copy(alpha = 0.6f)
                        else -> borderColor
                    }
                    Box(
                        Modifier
                            .size(42.dp)
                            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                            .clip(CircleShape)
                            .background(resolvedBg)
                            .border(1.dp, resolvedBorder, CircleShape)
                            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                hapticTap()
                                interactionTick++
                                expanded = false
                                hint = false
                                action()
                            }
                            .semantics {
                                contentDescription = description
                                if (selectedNow) selected = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        icon(if (selectedNow) colors.ink else tint)
                        if (badgeColor != null) {
                            if (badgePulse) {
                                PulsingBadgeDot(
                                    color = badgeColor,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 6.dp, end = 6.dp)
                                )
                            } else {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 6.dp, end = 6.dp)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(badgeColor)
                                )
                            }
                        }
                    }
                }

                // 1. Trackpad / Touch toggle icon
                RailIconButton(
                    description = if (pad) "Trackpad mode, tap to switch to Touch" else "Touch mode, tap to switch to Trackpad",
                    selectedNow = pad,
                    action = {
                        onToggleInputMode()
                        hint = true
                    }
                ) { tint ->
                    if (pad) TrackpadIcon(tint) else TouchIcon(tint)
                }

                // 2. Keyboard icon
                RailIconButton(
                    description = "Toggle remote keyboard",
                    action = onKeyboard
                ) { tint ->
                    KeyboardIcon(tint)
                }

                // 2b. Unfolded inline quick controls: Esc + Paste (tucked in ⋯ menu on narrow cover screens)
                if (!compact) {
                    RailIconButton(
                        description = "Send Escape key",
                        action = onEsc
                    ) { tint ->
                        EscKeycapIcon(tint)
                    }
                    RailIconButton(
                        description = "Paste phone clipboard to host",
                        action = onPasteToMac
                    ) { tint ->
                        PasteIcon(tint)
                    }
                }

                // 3. Windows icon (hidden on narrow cover display; available in menu)
                if (!compact) {
                    RailIconButton(
                        description = "Show host windows",
                        action = onWindows
                    ) { tint ->
                        WindowsIcon(tint)
                    }
                }

                // Subtle divider before voice/controls cluster
                Box(
                    Modifier
                        .padding(horizontal = 3.dp)
                        .width(1.dp)
                        .height(20.dp)
                        .background(colors.hairline)
                )

                // 4. Mic icon (only if host supports mic uplink)
                if (hostCaps.supportsMicUp) {
                    val micDotColor = when {
                        !micTransmitting -> null
                        micRoute == MicRoute.ROUTED -> colors.live
                        micRoute == MicRoute.STARTING -> colors.cobalt
                        else -> colors.arm
                    }
                    RailIconButton(
                        description = if (micTransmitting) "Mute microphone" else "Start sending microphone audio",
                        tint = if (micTransmitting) colors.live else colors.ink.copy(alpha = 0.88f),
                        bgFill = if (micTransmitting) colors.live.copy(alpha = 0.14f) else Color.Transparent,
                        borderColor = if (micTransmitting) colors.live.copy(alpha = 0.45f) else Color.Transparent,
                        badgeColor = micDotColor,
                        badgePulse = micTransmitting,
                        action = onMic
                    ) { tint ->
                        MicIcon(tint)
                    }
                }

                // 5. OS-Aware Primary Cobalt Pill: Skydive (macOS) OR Voice (Linux Voxtype)
                val showSkydive = hostCaps.supportsSkydive
                val showVoice = !showSkydive && hostCaps.supportsVoiceVoxtype
                if (showSkydive || showVoice) {
                    val primaryLabel = when {
                        showSkydive && skydiveArming -> "Arming…"
                        showSkydive -> "Skydive"
                        else -> "Voice"
                    }
                    val primaryDesc = if (showSkydive) {
                        "Toggle Skydive voice dictation"
                    } else {
                        "Toggle Linux Voxtype voice input"
                    }
                    val primaryInteraction = remember { MutableInteractionSource() }
                    val primaryPressed by primaryInteraction.collectIsPressedAsState()
                    val primaryScale by animateFloatAsState(
                        if (primaryPressed) 0.91f else 1f,
                        TACTILE_SPRING,
                        label = "PrimaryPillPress"
                    )
                    Row(
                        modifier = Modifier
                            .height(40.dp)
                            .then(if (ultraCompact) Modifier.width(42.dp) else Modifier)
                            .graphicsLayer { scaleX = primaryScale; scaleY = primaryScale }
                            .clip(KiriTheme.shapes.capsule)
                            .background(
                                if (primaryPressed) colors.cobalt.copy(alpha = 0.42f)
                                else colors.cobalt.copy(alpha = 0.24f)
                            )
                            .border(1.dp, colors.cobalt.copy(alpha = 0.65f), KiriTheme.shapes.capsule)
                            .clickable(interactionSource = primaryInteraction, indication = null, role = Role.Button) {
                                hapticTap()
                                interactionTick++
                                expanded = false
                                hint = false
                                if (showSkydive) onSkydive() else onVoiceVoxtype()
                            }
                            .semantics { contentDescription = primaryDesc }
                            .padding(horizontal = if (ultraCompact) 0.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = if (ultraCompact) Arrangement.Center else Arrangement.spacedBy(6.dp)
                    ) {
                        WaveformIcon(colors.ink)
                        if (!ultraCompact) {
                            Text(
                                text = primaryLabel,
                                style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
                                color = colors.ink,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // 6. Controls overflow button (⋯)
                val overflowInteraction = remember { MutableInteractionSource() }
                val overflowPressed by overflowInteraction.collectIsPressedAsState()
                val overflowScale by animateFloatAsState(
                    if (overflowPressed) 0.91f else 1f,
                    TACTILE_SPRING,
                    label = "OverflowPress"
                )
                Box(
                    Modifier
                        .size(42.dp)
                        .graphicsLayer { scaleX = overflowScale; scaleY = overflowScale }
                        .clip(CircleShape)
                        .background(if (expanded || overflowPressed) colors.elevated else Color.Transparent)
                        .border(
                            1.dp,
                            if (expanded) glassBorder else Color.Transparent,
                            CircleShape
                        )
                        .clickable(interactionSource = overflowInteraction, indication = null, role = Role.Button) {
                            hapticTap()
                            interactionTick++
                            hint = false
                            expanded = !expanded
                        }
                        .semantics { contentDescription = "Host controls" },
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(Modifier.size(18.dp)) {
                        for (i in -1..1) {
                            drawCircle(colors.ink, 1.65.dp.toPx(), center + Offset(i * 5.2.dp.toPx(), 0f))
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Leaf pulsing badge (only composed when mic is live; draw-phase alpha only)
// ---------------------------------------------------------------------------

@Composable
private fun PulsingBadgeDot(color: Color, modifier: Modifier = Modifier) {
    val pulseTransition = rememberInfiniteTransition(label = "MicPulse")
    val pulse = pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760),
            repeatMode = RepeatMode.Reverse
        ),
        label = "MicDotAlpha"
    )
    Box(
        modifier
            .size(7.dp)
            .graphicsLayer { alpha = pulse.value }
            .clip(CircleShape)
            .background(color)
    )
}

// ---------------------------------------------------------------------------
// Crisp Compose Canvas Vector Icons (zero external icon pack dependency)
// ---------------------------------------------------------------------------

@Composable
private fun TrackpadIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = 1.5.dp.toPx()
        val w = size.width - inset * 2
        val h = size.height - inset * 2
        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, inset + 1.dp.toPx()),
            size = Size(w, h - 2.dp.toPx()),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = stroke
        )
        // Subtle bottom divider line like a laptop trackpad
        val divY = size.height - inset - 4.5.dp.toPx()
        drawLine(
            color = tint.copy(alpha = 0.65f),
            start = Offset(inset + 2.dp.toPx(), divY),
            end = Offset(size.width - inset - 2.dp.toPx(), divY),
            strokeWidth = 1.1.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun TouchIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(tint.copy(alpha = 0.45f), radius = 6.5.dp.toPx(), center = center, style = stroke)
        drawCircle(tint, radius = 2.6.dp.toPx(), center = center)
    }
}

@Composable
private fun KeyboardIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = 1.dp.toPx()
        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, 3.dp.toPx()),
            size = Size(size.width - inset * 2, size.height - 6.dp.toPx()),
            cornerRadius = CornerRadius(2.8.dp.toPx(), 2.8.dp.toPx()),
            style = stroke
        )
        val dotR = 0.95.dp.toPx()
        val row1Y = 6.6.dp.toPx()
        for (i in 0..3) {
            val x = 4.5.dp.toPx() + i * 3.dp.toPx()
            drawCircle(tint, dotR, Offset(x, row1Y))
        }
        // Spacebar line
        drawLine(
            color = tint,
            start = Offset(5.5.dp.toPx(), 11.4.dp.toPx()),
            end = Offset(size.width - 5.5.dp.toPx(), 11.4.dp.toPx()),
            strokeWidth = 1.4.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun EscKeycapIcon(tint: Color) {
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier = Modifier
            .border(1.dp, tint.copy(alpha = 0.55f), shape)
            .padding(horizontal = 4.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "Esc",
            style = KiriTheme.type.numericTiny.copy(fontWeight = FontWeight.Medium),
            color = tint,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun PasteIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Clipboard board
        drawRoundRect(
            color = tint,
            topLeft = Offset(3.2.dp.toPx(), 3.6.dp.toPx()),
            size = Size(11.6.dp.toPx(), 12.6.dp.toPx()),
            cornerRadius = CornerRadius(2.2.dp.toPx(), 2.2.dp.toPx()),
            style = stroke
        )
        // Top clip
        drawRoundRect(
            color = tint,
            topLeft = Offset(6.2.dp.toPx(), 1.6.dp.toPx()),
            size = Size(5.6.dp.toPx(), 3.dp.toPx()),
            cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx()),
            style = stroke
        )
        // Two crisp content lines
        drawLine(
            color = tint.copy(alpha = 0.78f),
            start = Offset(6.2.dp.toPx(), 9.2.dp.toPx()),
            end = Offset(11.8.dp.toPx(), 9.2.dp.toPx()),
            strokeWidth = 1.3.dp.toPx(),
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint.copy(alpha = 0.78f),
            start = Offset(6.2.dp.toPx(), 12.2.dp.toPx()),
            end = Offset(10.2.dp.toPx(), 12.2.dp.toPx()),
            strokeWidth = 1.3.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun WindowsIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Back window
        drawRoundRect(
            color = tint.copy(alpha = 0.55f),
            topLeft = Offset(5.dp.toPx(), 2.dp.toPx()),
            size = Size(11.dp.toPx(), 9.5.dp.toPx()),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = stroke
        )
        // Front window
        drawRoundRect(
            color = tint,
            topLeft = Offset(2.dp.toPx(), 6.dp.toPx()),
            size = Size(11.dp.toPx(), 9.5.dp.toPx()),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = stroke
        )
    }
}

@Composable
private fun MicIcon(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val cx = size.width / 2f
        // Capsule
        drawRoundRect(
            color = tint,
            topLeft = Offset(cx - 2.6.dp.toPx(), 2.dp.toPx()),
            size = Size(5.2.dp.toPx(), 8.2.dp.toPx()),
            cornerRadius = CornerRadius(2.6.dp.toPx(), 2.6.dp.toPx()),
            style = stroke
        )
        // U-cradle
        val arcPath = Path().apply {
            moveTo(cx - 5.dp.toPx(), 8.5.dp.toPx())
            cubicTo(
                cx - 5.dp.toPx(), 13.5.dp.toPx(),
                cx + 5.dp.toPx(), 13.5.dp.toPx(),
                cx + 5.dp.toPx(), 8.5.dp.toPx()
            )
        }
        drawPath(arcPath, color = tint, style = stroke)
        // Stem + base
        drawLine(tint, Offset(cx, 12.6.dp.toPx()), Offset(cx, 15.6.dp.toPx()), strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
        drawLine(tint, Offset(cx - 3.dp.toPx(), 15.6.dp.toPx()), Offset(cx + 3.dp.toPx(), 15.6.dp.toPx()), strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
    }
}

@Composable
private fun WaveformIcon(tint: Color) {
    Canvas(Modifier.size(15.dp)) {
        val w = 1.5.dp.toPx()
        val cy = size.height / 2f
        val heights = floatArrayOf(0.28f, 0.72f, 0.48f, 0.85f, 0.34f)
        val step = size.width / (heights.size + 1)
        heights.forEachIndexed { idx, frac ->
            val x = step * (idx + 1)
            val half = size.height * frac * 0.45f
            drawLine(
                color = tint,
                start = Offset(x, cy - half),
                end = Offset(x, cy + half),
                strokeWidth = w,
                cap = StrokeCap.Round
            )
        }
    }
}
