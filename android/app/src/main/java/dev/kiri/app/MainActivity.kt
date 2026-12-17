package dev.kiri.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.os.Build
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.window.layout.WindowInfoTracker
import dev.kiri.posture.PostureEngine
import dev.kiri.posture.PostureGeometry
import dev.kiri.protocol.*
import dev.kiri.session.KiriSessionService
import dev.kiri.session.ReconnectWindow
import dev.kiri.session.SessionTelemetry
import dev.kiri.ui.*
import dev.kiri.video.Panes
import dev.kiri.video.VideoSize
import dev.kiri.video.panes
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** A connect attempt still unsettled after this long is treated as lost and the ladder continues. */
private const val ATTEMPT_SETTLE_TIMEOUT_MS = 15_000L

class MainActivity : ComponentActivity() {
    private val postureEngine = PostureEngine()
    private var geometry by mutableStateOf<PostureGeometry?>(null)
    private var telemetry by mutableStateOf(SessionTelemetry())
    private var inbound by mutableStateOf<ControlFrame?>(null)
    private var collector: Job? = null
    private var viewport: ResizeRequest? = null
    private var surface: android.view.Surface? = null
    private var session by mutableStateOf<KiriSessionService?>(null)
    private var micMessage by mutableStateOf<String?>(null)

    /**
     * Auto-retry budget for a session we lost without being asked (see [ReconnectWindow]).
     * Owned by the activity rather than by composition so an explicit cancel stops the loop in the
     * same frame and a retry can never fire after the user said no.
     */
    private val reconnectWindow = ReconnectWindow()
    private var reconnectJob: Job? = null
    /** Cleared when the user takes over (cancel); re-armed only by an explicit connect. */
    private var autoReconnect = true
    /** Bumped by every user action that has to invalidate a retry already sitting in the ladder. */
    private var retryGeneration = 0
    /** True while the service reports a live session; losing it is what opens a retry window. */
    private var wasConnected = false
    /** True while a bounded retry window is live: the connect panel renders "Reconnecting…" for it. */
    private var reconnecting by mutableStateOf(false)

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micMessage = if (granted) {
            "Permission granted. Tap Mic, Skydive, or Dictate again."
        } else {
            "Microphone permission denied. Enable it in Android settings to send audio."
        }
    }

    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private var recognizer by mutableStateOf<SpeechRecognizer?>(null)

    private fun cancelDictation() {
        val active = recognizer ?: return
        recognizer = null
        active.cancel()
        active.destroy()
    }

    private fun toggleDictation() {
        if (recognizer != null) return cancelDictation()
        val svc = session ?: return
        val start = telemetry
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!svc.dictationReady(start)) {
            micMessage = "Turn off Mic and wait for a live Mac connection."
            return
        }
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            micMessage = "On-device dictation is unavailable. Use the keyboard instead."
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        micMessage = null
        try {
            val active = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            recognizer = active
            active.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    if (recognizer !== active) return
                    cancelDictation()
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (session === svc && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !text.isNullOrBlank()) {
                        svc.sendDictation(start, text)
                    }
                }

                override fun onError(error: Int) {
                    if (recognizer !== active) return
                    cancelDictation()
                    micMessage = "No text sent. Check the offline speech language and try again."
                }

                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            active.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            })
        } catch (_: RuntimeException) {
            cancelDictation()
            micMessage = "Could not start on-device dictation."
        }
    }

    private fun toggleMic() = useMic(skydive = false)

    private fun useMic(skydive: Boolean) {
        cancelDictation()
        val svc = session ?: return
        if (!skydive && svc.telemetry.value.micTransmitting) {
            svc.stopMicCapture()
            micMessage = null
        } else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !svc.telemetry.value.connected) {
            micMessage = "Connect to your Mac before sending audio."
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            micMessage = null
            svc.startMicCapture()
            if (skydive) svc.requestSkydive()
        }
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    /**
     * Send one connect attempt (launch, manual retry, or the panel's Connect) and arm a fresh
     * bounded retry budget behind it. The attempt itself is immediate; only retries wait.
     */
    private fun startSession(svc: KiriSessionService, host: String) {
        stopRetryLoop()
        retryGeneration++
        reconnectWindow.open(nowMs())
        reconnecting = false
        svc.connect(host)
    }

    /**
     * Single funnel for service state, and the only place that decides whether to retry.
     *
     * - Losing a *live* session opens exactly one fresh bounded window (accidental loss).
     * - A live session ends the budget; an expired or cancelled window is never re-opened here, so
     *   nothing can fire late.
     * - Retries are only scheduled while the activity is resumed, so the window is a *foreground*
     *   reconnect window and nothing fires from the background.
     */
    private fun onSessionState(svc: KiriSessionService, state: SessionTelemetry) {
        if (recognizer != null && !svc.dictationReady(telemetry)) cancelDictation()
        telemetry = state
        if (state.connected) {
            stopRetryLoop()
            // A TCP accept without a pong must not reset the backoff ladder.
            if (state.rttMs > 0f) {
                reconnectWindow.close()
                wasConnected = true
            }
            reconnecting = false
            return
        }
        if (wasConnected) {
            // The session we had is gone: this is the loss the bounded window exists for. The
            // service muted the uplink with it, so a banner describing that uplink is stale.
            wasConnected = false
            micMessage = null
            reconnectWindow.open(nowMs())
        }
        publishReconnecting(state)
        if (state.connecting || !autoReconnect) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        scheduleRetry(svc, state.hostAddress.ifBlank { BuildConfig.MAC_IP })
    }

    /** Panel state: inside a bounded window, and not the first attempt of a session. */
    private fun publishReconnecting(state: SessionTelemetry) {
        reconnecting = autoReconnect && reconnectWindow.isOpen && !state.connected &&
            !(state.connecting && reconnectWindow.attempts == 0)
    }

    /** Walk the retry ladder inside [reconnectWindow], one settled attempt at a time. */
    private fun scheduleRetry(svc: KiriSessionService, host: String) {
        if (host.isBlank() || !autoReconnect) return
        if (reconnectJob?.isActive == true) return
        if (reconnectWindow.delayMs(nowMs()) == null) {
            // Budget spent (or the deadline already passed): stay down until the user connects.
            reconnectWindow.close()
            reconnecting = false
            return
        }
        val generation = retryGeneration
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) {
                    val waitMs = reconnectWindow.delayMs(nowMs()) ?: break
                    if (waitMs > 0) delay(waitMs)
                    val live = svc.telemetry.value
                    // Anything the user or the service did meanwhile cancels this retry.
                    if (session !== svc || !autoReconnect || generation != retryGeneration ||
                        !reconnectWindow.isOpen || live.connected || live.connecting ||
                        (live.hostAddress.isNotBlank() && live.hostAddress != host)) break
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                        reconnectWindow.delayMs(nowMs()) == null) break
                    reconnectWindow.onRetryFired()
                    svc.connect(host)
                    publishReconnecting(svc.telemetry.value)
                    // Let this attempt settle (3 s TCP timeout at worst) before the next slot.
                    withTimeoutOrNull(ATTEMPT_SETTLE_TIMEOUT_MS) { svc.telemetry.first { !it.connecting } }
                }
            } finally {
                // A window that can no longer fund an attempt is finished for good.
                if (reconnectWindow.isOpen && reconnectWindow.delayMs(nowMs()) == null) reconnectWindow.close()
                if (reconnectJob === coroutineContext[Job]) {
                    reconnectJob = null
                    publishReconnecting(telemetry)
                }
            }
        }
        reconnectJob = job
        job.start()
    }

    private fun stopRetryLoop() {
        val job = reconnectJob ?: return
        reconnectJob = null
        job.cancel()
    }

    /**
     * The user took over (cancelled): no automatic retries until they connect
     * themselves. The window closes first so a retry already sitting in the ladder can't slip out.
     */
    private fun stopAutoReconnect() {
        autoReconnect = false
        retryGeneration++
        wasConnected = false
        reconnectWindow.close()
        stopRetryLoop()
        reconnecting = false
    }

    /**
     * The one explicit disconnect path ("Disconnect", which the parent UI exposes as the connect
     * panel's Cancel). The parent owns the UI result — it renders the connect panel — so this only
     * does the machine work: stop the budget for good, mute, drop the wire. The service's
     * `disconnect()` is idempotent and supersedes an attempt that is still connecting.
     */
    private fun disconnectSession() {
        stopAutoReconnect()
        micMessage = null
        val svc = session ?: return
        svc.stopMicCapture() // mute first: no captured audio outlives the session
        svc.disconnect()
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as KiriSessionService.LocalBinder).getService()
            session = svc
            svc.onControlFrame = { frame ->
                if (frame.type == ControlType.WINDOW_LIST_RESP) inbound = frame
            }
            viewport?.let(svc::measureViewport)
            surface?.let(svc::attachSurface)
            collector?.cancel()
            collector = lifecycleScope.launch { svc.telemetry.collect { onSessionState(svc, it) } }
            // The service outlives the activity: adopt its state, and only open a session when it
            // has none. A live session is adopted so its loss still opens a retry window.
            val live = svc.telemetry.value
            wasConnected = live.connected
            if (autoReconnect && !live.connected && !live.connecting) startSession(svc, BuildConfig.MAC_IP)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cancelDictation()
            collector?.cancel()
            stopAutoReconnect()
            session = null
            telemetry = SessionTelemetry()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveMode()
        val intent = Intent(this, KiriSessionService::class.java)
        startForegroundService(intent)
        bindService(intent, serviceConn, Context.BIND_AUTO_CREATE)
        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@MainActivity).windowLayoutInfo(this@MainActivity).collect { info ->
                val bounds = windowManager.currentWindowMetrics.bounds
                postureEngine.evaluate(
                    info, bounds.width(), bounds.height(), resources.displayMetrics.density, isInMultiWindowMode
                )?.let { geometry = it }
            }
        }
        setContent {
            KiriTheme {
                DisposableEffect(telemetry.connected) {
                    if (telemetry.connected) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    onDispose {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                FolioRootScreen(
                    geometry = geometry,
                    telemetry = telemetry,
                    inbound = inbound,
                    defaultHost = BuildConfig.MAC_IP,
                    micMessage = telemetry.micError ?: micMessage,
                    onDismissMicMessage = {
                        micMessage = null
                        session?.dismissMicError()
                    },
                    onMic = ::toggleMic,
                    onSkydive = { useMic(skydive = true) },
                    dictating = recognizer != null,
                    onDictate = ::toggleDictation,
                    onCancelDictation = ::cancelDictation,
                    onAudio = {
                        session?.let { svc ->
                            micMessage = if (svc.setSystemAudio(!svc.telemetry.value.audioPlaying)) null
                                else "Mac audio unavailable. Wait for video and mute the microphone, then try again."
                        }
                    },
                    reconnecting = reconnecting,
                    onCancel = ::disconnectSession,
                    onConnect = { host ->
                        autoReconnect = true
                        session?.let { startSession(it, host) }
                    },
                    onRetry = { session?.retryVideo() },
                    onViewport = {
                        viewport = it
                        session?.measureViewport(it)
                    },
                    onSurface = {
                        surface = it
                        session?.attachSurface(it)
                    },
                    onDestroyed = {
                        if (surface === it) surface = null
                        session?.detachSurface(it)
                    },
                    onPointer = { session?.sendPointer(it) },
                    onControl = { session?.sendControlFrame(it) },
                    onRelease = { session?.releaseAllInput() }
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onPause() {
        cancelDictation()
        session?.onAppBackgrounded() // PRD: mute the microphone and release held keys off-foreground
        stopRetryLoop() // retries only fire in the foreground window
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Re-assess on return: a still-open window resumes with its remaining wait, an expired one
        // stays expired, so nothing fires late after a background trip.
        session?.let { onSessionState(it, it.telemetry.value) }
    }

    override fun onDestroy() {
        stopRetryLoop()
        reconnectWindow.close()
        collector?.cancel()
        session?.let { svc ->
            surface?.let(svc::detachSurface)
            svc.onControlFrame = null
            svc.stopMicCapture() // never leave the uplink hot past the activity
        }
        session = null
        unbindService(serviceConn)
        super.onDestroy()
    }
}

@Composable
private fun FolioRootScreen(
    geometry: PostureGeometry?,
    telemetry: SessionTelemetry,
    inbound: ControlFrame?,
    defaultHost: String,
    micMessage: String?,
    onDismissMicMessage: () -> Unit,
    onMic: () -> Unit,
    onSkydive: () -> Unit,
    dictating: Boolean,
    onDictate: () -> Unit,
    onCancelDictation: () -> Unit,
    onAudio: () -> Unit,
    reconnecting: Boolean,
    onCancel: () -> Unit,
    onConnect: (String) -> Unit,
    onRetry: () -> Unit,
    onViewport: (ResizeRequest) -> Unit,
    onSurface: (android.view.Surface) -> Unit,
    onDestroyed: (android.view.Surface) -> Unit,
    onPointer: (PointerEvent) -> Unit,
    onControl: (ControlFrame) -> Unit,
    onRelease: () -> Unit
) {
    val colors = KiriTheme.colors
    var windowY by remember { mutableIntStateOf(0) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var windowsOpen by remember(telemetry.connected) { mutableStateOf(false) }
    var keyboardOpen by remember(telemetry.connected) { mutableStateOf(false) }
    var inputMode by rememberSaveable { mutableStateOf(SurfaceInputMode.TRACKPAD) }
    var mirror by rememberSaveable { mutableStateOf(true) }
    val posture = geometry?.posture ?: FoldPosture.UNFOLDED
    val hinge = geometry?.hingeBoundsPx?.takeIf { posture == FoldPosture.FLEX_LAPTOP }
    val rev = telemetry.activeLayoutRev
    val scale = geometry?.scaleX100 ?: (androidx.compose.ui.platform.LocalDensity.current.density * 100).toInt().coerceIn(100, 300)
    val ready = telemetry.connected && telemetry.renderedFrames > 0 && !telemetry.videoStalled
    var showWaiting by remember(telemetry.connected) { mutableStateOf(false) }
    LaunchedEffect(telemetry.connected, ready, telemetry.videoStalled) {
        if (!telemetry.connected || ready) {
            showWaiting = false
        } else if (telemetry.videoStalled) {
            showWaiting = true
        } else {
            // Brief grace window avoids flashing the waiting card on fast first-frame arrival.
            delay(350L)
            showWaiting = true
        }
    }
    val pause = { onControl(ControlFrame(ControlType.AGENT_PAUSE, layoutRev = rev)) }
    val stop = { onControl(ControlFrame(ControlType.AGENT_STOP, layoutRev = rev)) }
    val switcher = rememberWindowSwitcherController(onControl) { rev }
    val statusSummary = telemetry.visibleSize?.let {
        "${it.width}×${it.height} · ${telemetry.lostFrames} lost"
    } ?: "Connected"

    LaunchedEffect(inbound) { inbound?.let(switcher::onControlFrame) }
    LaunchedEffect(viewport, posture, scale, mirror) {
        if (viewport.width >= 64 && viewport.height >= 64) {
            // IME and fold animations report intermediate sizes on every frame.
            delay(180L)
            onViewport(ResizeRequest(viewport.width and -2, viewport.height and -2, scale, 120, posture, mirror = mirror))
        }
    }

    Layout(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.void)
            .imePadding()
            .onGloballyPositioned { windowY = it.positionInWindow().y.roundToInt() },
        content = {
            Box(Modifier.fillMaxSize().onSizeChanged { viewport = it }, contentAlignment = Alignment.Center) {
                MacSurface(telemetry.visibleSize, inputMode, onSurface, onDestroyed, onPointer)
                AnimatedVisibility(
                    visible = !telemetry.connected,
                    enter = fadeIn(tween(150, easing = KiriTheme.motion.enter)),
                    exit = fadeOut(tween(160, easing = KiriTheme.motion.exit))
                ) {
                    ConnectPanel(telemetry, defaultHost, reconnecting, onCancel, onConnect)
                }
                if (telemetry.connected) {
                    DisplayModeToggle(
                        mirror = mirror,
                        onSelect = { mirror = it },
                        modifier = Modifier.align(Alignment.TopStart).padding(16.dp)
                    )
                    AnimatedVisibility(
                        visible = showWaiting && !ready,
                        enter = fadeIn(tween(160, easing = KiriTheme.motion.enter)),
                        exit = fadeOut(tween(160, easing = KiriTheme.motion.exit))
                    ) {
                        WaitingPanel(telemetry, onRetry)
                    }
                    SessionControls(
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        statusSummary = statusSummary,
                        streamHealthy = ready,
                        inputMode = inputMode,
                        agentState = telemetry.agentState,
                        micTransmitting = telemetry.micTransmitting,
                        micRoute = telemetry.micRoute,
                        audioPlaying = telemetry.audioPlaying,
                        onAudio = onAudio,
                        onDisconnect = onCancel,
                        onToggleInputMode = {
                            inputMode = if (inputMode == SurfaceInputMode.DIRECT) {
                                SurfaceInputMode.TRACKPAD
                            } else {
                                SurfaceInputMode.DIRECT
                            }
                        },
                        onMic = onMic,
                        onSkydive = onSkydive,
                        onKeyboard = { onCancelDictation(); keyboardOpen = !keyboardOpen },
                        onWindows = { windowsOpen = true },
                        onRefresh = { onControl(ControlFrame(ControlType.REQUEST_IDR, layoutRev = rev)) },
                        onReconnect = { onConnect(telemetry.hostAddress.ifBlank { defaultHost }) },
                        onPause = pause,
                        onStop = stop
                    )
                    if (keyboardOpen) {
                        DisposableEffect(Unit) { onDispose { onCancelDictation() } }
                        RemoteKeyboard(
                            dictating = dictating,
                            onDictate = onDictate,
                            modifier = Modifier.align(Alignment.TopCenter).padding(12.dp),
                            inputEnabled = ready && telemetry.decodedLayoutRev == rev,
                            onKey = { onControl(DeckWire.keyFrame(it, rev, 0)) },
                            onClose = { onCancelDictation(); keyboardOpen = false }
                        )
                    }
                    if (micMessage != null) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(16.dp)
                                .widthIn(max = 420.dp)
                                .border(1.dp, colors.hairline, RoundedCornerShape(10.dp)),
                            shape = RoundedCornerShape(10.dp),
                            color = colors.surface.copy(alpha = 0.96f)
                        ) {
                            Row(
                                Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(micMessage, modifier = Modifier.weight(1f), style = KiriTheme.type.body, color = colors.ink)
                                TextButton(onClick = onDismissMicMessage) {
                                    Text("Dismiss", color = colors.cobalt)
                                }
                            }
                        }
                    }
                }
            }
            if (hinge != null && telemetry.connected) {
                FlexLaptopDeck(
                    state = DeckState(
                        connected = true,
                        agentState = telemetry.agentState,
                        agentRunning = telemetry.agentState == "Running"
                    ),
                    inputEnabled = ready && telemetry.decodedLayoutRev == rev,
                    displayWidthPoints = DeckGeometry.pointsFromPixels(viewport.width, scale),
                    displayHeightPoints = DeckGeometry.pointsFromPixels(viewport.height, scale),
                    onPointer = onPointer,
                    onKey = { onControl(DeckWire.keyFrame(it, rev, 0)) },
                    onReleaseAllInput = onRelease,
                    onAgentPause = pause,
                    onAgentStop = stop
                )
            }
        }
    ) { children, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val split = hinge?.let { panes(h, windowY, it.top, it.bottom) } ?: Panes(h, h)
        val video = children.first().measure(Constraints.fixed(w, split.videoHeight))
        val deck = children.getOrNull(1)?.measure(Constraints.fixed(w, h - split.deckTop))
        layout(w, h) {
            video.place(0, 0)
            if (split.deckTop < h) deck?.place(0, split.deckTop)
        }
    }

    if (telemetry.connected) {
        WindowSwitcherSheet(visible = windowsOpen, controller = switcher, onDismiss = { windowsOpen = false })
    }
}

@Composable
private fun MacSurface(
    crop: VideoSize?,
    inputMode: SurfaceInputMode,
    onSurface: (android.view.Surface) -> Unit,
    onDestroyed: (android.view.Surface) -> Unit,
    onPointer: (PointerEvent) -> Unit
) {
    val latestOnPointer by rememberUpdatedState(onPointer)
    val touchController = remember { SurfaceTouchController { latestOnPointer(it) } }
    SideEffect { touchController.mode = inputMode }

    var touchCue by remember { mutableStateOf<Offset?>(null) }
    val cueColor = KiriTheme.colors.cobalt
    // Fit the rendered surface, while keeping the measured host viewport independent.
    Box(Modifier.layout { measurable, constraints ->
        val viewport = VideoSize(constraints.maxWidth, constraints.maxHeight)
        val fit = crop?.fit(viewport) ?: viewport
        val view = measurable.measure(Constraints.fixed(fit.width, fit.height))
        layout(view.width, view.height) { view.place(0, 0) }
    }) {
        AndroidView(modifier = Modifier.matchParentSize(), factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = onSurface(holder.surface)
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (width > 0 && height > 0) onSurface(holder.surface)
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        touchController.cancel()
                        onDestroyed(holder.surface)
                    }
                })
                setOnTouchListener { view, event ->
                    touchCue = when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> null
                        else -> Offset(event.x.coerceIn(0f, view.width.toFloat()), event.y.coerceIn(0f, view.height.toFloat()))
                    }
                    touchController.onMotionEvent(event, view.width, view.height)
                    true
                }
            }
        })
        Canvas(Modifier.matchParentSize()) {
            if (inputMode == SurfaceInputMode.DIRECT) {
                touchCue?.let { drawCircle(cueColor, radius = 7.dp.toPx(), center = it, alpha = 0.4f) }
            }
        }
    }
}

@Composable
private fun DisplayModeToggle(
    mirror: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = KiriTheme.colors
    val motion = KiriTheme.motion
    Row(
        modifier = modifier
            .clip(KiriTheme.shapes.capsule)
            .background(colors.surface.copy(alpha = 0.94f))
            .border(1.dp, colors.hairline, KiriTheme.shapes.capsule)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        listOf(true to "Mirror Mac", false to "Fold desktop").forEach { (value, label) ->
            val selectedNow = mirror == value
            val active by animateFloatAsState(if (selectedNow) 1f else 0f, tween(120, easing = motion.enter), label = "DisplayMode")
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val pressScale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120, easing = motion.enter), label = "DisplayModePress")
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                    .clip(KiriTheme.shapes.capsule)
                    .background(
                        when {
                            active > 0.01f -> colors.cobalt.copy(alpha = active)
                            pressed -> colors.elevated
                            else -> Color.Transparent
                        }
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.12f * active), KiriTheme.shapes.capsule)
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                        onSelect(value)
                    }
                    .semantics {
                        contentDescription = label
                        selected = selectedNow
                    }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = KiriTheme.type.body.copy(fontWeight = if (selectedNow) FontWeight.Medium else FontWeight.Normal),
                    color = if (selectedNow) colors.ink else colors.ink.copy(alpha = 0.84f),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun ConnectPanel(
    state: SessionTelemetry,
    defaultHost: String,
    reconnecting: Boolean,
    onCancel: () -> Unit,
    onConnect: (String) -> Unit
) {
    val colors = KiriTheme.colors
    val host = defaultHost
    val attempted = host.trim() == state.hostAddress && state.hostAddress.isNotBlank()
    val statusDot = when {
        state.connecting -> colors.cobalt
        reconnecting || attempted -> colors.arm
        else -> colors.inkFaint
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        modifier = Modifier
            .padding(16.dp)
            .widthIn(max = 368.dp)
            .border(1.dp, colors.hairline, RoundedCornerShape(16.dp))
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(statusDot))
                Text("FOLIO", style = KiriTheme.type.label, color = colors.inkDim)
            }
            Text(
                text = when {
                    reconnecting && state.connecting -> "Reconnecting to Mac…"
                    state.connecting -> "Connecting to Mac…"
                    reconnecting -> "Mac unreachable. Reconnecting…"
                    attempted -> "Can’t reach your Mac"
                    else -> "Connect to your Mac"
                },
                style = KiriTheme.type.title,
                color = colors.ink
            )
            Text(
                text = if (attempted && !state.connecting) {
                    "Check the Mac address, network connection, and that Folio is running on your Mac."
                } else {
                    "Open Folio on your Mac with Screen Recording and Accessibility allowed."
                },
                style = KiriTheme.type.body,
                color = colors.inkDim
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(host, modifier = Modifier.weight(1f), color = colors.ink)
                Button(
                    enabled = !state.connecting && host.isNotBlank(),
                    onClick = { onConnect(host.trim()) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.cobalt, contentColor = colors.ink)
                ) {
                    Text(if (attempted) "Retry" else "Connect", maxLines = 1, softWrap = false)
                }
            }
            if (reconnecting || state.connecting) {
                TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)) {
                    Text("Cancel", color = colors.inkDim)
                }
            }
        }
    }
}

@Composable
private fun WaitingPanel(state: SessionTelemetry, onRetry: () -> Unit) {
    val colors = KiriTheme.colors
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface.copy(alpha = 0.96f),
        modifier = Modifier
            .padding(16.dp)
            .widthIn(max = 340.dp)
            .border(1.dp, colors.hairline, RoundedCornerShape(16.dp))
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.renderedFrames == 0L) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = colors.cobalt,
                        strokeWidth = 2.dp
                    )
                }
                Text(
                    text = if (state.renderedFrames == 0L) "Starting Mac video…" else "Video paused",
                    style = KiriTheme.type.title,
                    color = colors.ink
                )
            }
            Text(
                text = when {
                    state.renderedFrames > 0 && state.decodedLayoutRev != 0 &&
                        state.decodedLayoutRev != state.activeLayoutRev -> "Waiting for the Mac display layout to update. Retry if touch stays paused."
                    state.videoPackets == 0L -> "Connected. If video doesn’t appear, check Screen Recording permission for Folio on your Mac."
                    state.assembledFrames == 0L -> "Frames are arriving incomplete. Check the network and retry."
                    else -> "Move a window on your Mac or tap Retry video."
                },
                style = KiriTheme.type.body,
                color = colors.inkDim
            )
            TextButton(onClick = onRetry, modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)) {
                Text("Retry video", color = colors.cobalt)
            }
        }
    }
}