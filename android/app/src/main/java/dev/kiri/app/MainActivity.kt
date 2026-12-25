package dev.kiri.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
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
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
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
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.kiri.audio.MicRoute
import dev.kiri.posture.PostureEngine
import dev.kiri.posture.PostureGeometry
import dev.kiri.protocol.*
import dev.kiri.session.HostCapabilities
import dev.kiri.session.HostRegistry
import dev.kiri.session.KiriSessionService
import dev.kiri.session.ReconnectWindow
import dev.kiri.session.SavedHost
import dev.kiri.session.SessionTelemetry
import dev.kiri.session.StreamAdaptation
import dev.kiri.session.StreamQualityMode
import dev.kiri.session.StreamStats
import dev.kiri.session.pairingRetryHost
import dev.kiri.session.phoneTailscaleHint
import dev.kiri.session.probeHostReachable
import dev.kiri.session.tailscaleIpv4
import dev.kiri.ui.*
import dev.kiri.video.Panes
import dev.kiri.video.VideoSize
import dev.kiri.video.panes
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** A connect attempt still unsettled after this long is treated as lost and the ladder continues. */
private const val ATTEMPT_SETTLE_TIMEOUT_MS = 15_000L
private const val MOUSE_SCROLL_SCALE = 32f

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
    private val pairingPrefs by lazy { getSharedPreferences("pairing", MODE_PRIVATE) }
    private val hostRegistry by lazy { HostRegistry(pairingPrefs) }
    private var savedHosts by mutableStateOf<List<SavedHost>>(emptyList())
    private var hostReachability by mutableStateOf<Map<String, Boolean>>(emptyMap())
    private var probeJob: Job? = null
    private var switchProbeJob: Job? = null
    private var hostDraft by mutableStateOf("")
    private var phoneHint by mutableStateOf<String?>(null)
    private var scanMessage by mutableStateOf<String?>(null)
    private var scanning by mutableStateOf(false)
    private var addMachineOpen by mutableStateOf(false)
    private var addMachineScanning by mutableStateOf(false)
    private var streamQualityMode by mutableStateOf(StreamQualityMode.AUTO)
    private var localCursorEnabled by mutableStateOf(true)
    private var pendingSharedText: String? = null
    /** Only an explicit Connect or an already active session can arm retries. */
    private var activeHost by mutableStateOf<String?>(null)
    /** Bumped by every user action that has to invalidate a retry already sitting in the ladder. */
    private var retryGeneration = 0
    /** True while the service reports a live session; losing it is what opens a retry window. */
    private var wasConnected = false
    /** True while a bounded retry window is live: the connect panel renders "Reconnecting…" for it. */
    private var reconnecting by mutableStateOf(false)
    /** Set when the user explicitly disconnects/cancels/forgets so launch auto-connect stays off. */
    private var userDisconnected = false
    /** Last clipboard text synced between phone and Mac to prevent echo loops. */
    private var lastSyncedClipboard: String? = null
    private var clipboardToast: Toast? = null

    private enum class PendingAudioAction { MIC, SKYDIVE, DICTATE }
    private var pendingAudioAction: PendingAudioAction? = null

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingAudioAction
        pendingAudioAction = null
        if (granted) {
            micMessage = null
            if (action != null) {
                window.decorView.post {
                    when (action) {
                        PendingAudioAction.MIC -> useMic(skydive = false)
                        PendingAudioAction.SKYDIVE -> useMic(skydive = true)
                        PendingAudioAction.DICTATE -> toggleDictation()
                    }
                }
            } else {
                micMessage = "Permission granted. Tap Mic, Skydive, or Dictate again."
            }
        } else {
            micMessage = "Microphone permission denied. Enable it in Android settings to send audio."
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
            pendingAudioAction = PendingAudioAction.DICTATE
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
            pendingAudioAction = if (skydive) PendingAudioAction.SKYDIVE else PendingAudioAction.MIC
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            micMessage = null
            svc.startMicCapture()
            if (skydive) svc.requestSkydive()
        }
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun probeSavedHosts() {
        val hosts = savedHosts
        if (hosts.isEmpty()) return
        val liveConnected = telemetry.connected
        val liveIp = activeHost
        probeJob?.cancel()
        probeJob = lifecycleScope.launch {
            val results = coroutineScope {
                hosts.map { saved ->
                    async {
                        if (liveConnected && saved.ip == liveIp) {
                            saved.ip to true
                        } else {
                            saved.ip to probeHostReachable(saved.ip, timeoutMs = 400)
                        }
                    }
                }.awaitAll()
            }
            hostReachability = results.toMap()
        }
    }

    /**
     * Send one explicit connect attempt and arm a fresh
     * bounded retry budget behind it. The attempt itself is immediate; only retries wait.
     */
    private fun startSession(svc: KiriSessionService, host: String) {
        if (tailscaleIpv4(host) == null || host != hostDraft) return
        userDisconnected = false
        stopRetryLoop()
        retryGeneration++
        wasConnected = false
        inbound = null
        lastSyncedClipboard = null
        activeHost = host
        hostRegistry.selectHost(host)
        val initialCaps = savedHosts.firstOrNull { it.ip == host }
            ?.let { HostCapabilities.fromOsHint(it.osHint, it.name) }
            ?: HostCapabilities.DEFAULT_MACOS
        reconnectWindow.open(nowMs())
        reconnecting = false
        svc.connect(host, initialCaps)
    }

    /** Switch to a saved host in 1 tap (from ConnectPanel or mid-session Controls dropdown). */
    private fun switchToHost(host: SavedHost) {
        if (tailscaleIpv4(host.ip) == null) return
        val svc = session ?: return
        if (telemetry.connected && host.ip != activeHost) {
            switchProbeJob?.cancel()
            switchProbeJob = lifecycleScope.launch {
                val reachable = probeHostReachable(host.ip, timeoutMs = 450)
                hostReachability = hostReachability + (host.ip to reachable)
                if (!reachable) {
                    showClipboardToast("${host.name.ifBlank { host.ip }} is offline or unreachable")
                    return@launch
                }
                hostDraft = host.ip
                scanMessage = null
                hostRegistry.selectHost(host.ip)
                startSession(svc, host.ip)
            }
            return
        }
        hostDraft = host.ip
        scanMessage = null
        hostRegistry.selectHost(host.ip)
        startSession(svc, host.ip)
    }

    private fun removeSavedHost(host: SavedHost) {
        savedHosts = hostRegistry.removeHost(host.ip)
        hostReachability = hostReachability - host.ip
        if (hostDraft == host.ip) {
            hostDraft = hostRegistry.activeHostIp("")
        }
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
            if (state.hostAddress.isNotBlank()) {
                val existing = savedHosts.firstOrNull { it.ip == state.hostAddress }
                val reportedName = state.hostCaps.name
                val needsInsert = existing == null
                val needsUpdate = existing != null && reportedName.isNotBlank() &&
                    (existing.name != reportedName || !existing.osHint.equals(state.hostCaps.os, ignoreCase = true))
                if (needsInsert || needsUpdate) {
                    savedHosts = hostRegistry.upsertHost(
                        SavedHost(name = reportedName, ip = state.hostAddress, osHint = state.hostCaps.os)
                    )
                }
            }
            stopRetryLoop()
            // A TCP accept without a pong must not reset the backoff ladder.
            if (state.pongReceived || state.rttMs > 0f) {
                reconnectWindow.close()
                wasConnected = true
            }
            reconnecting = false
            pendingSharedText?.let { shared ->
                pendingSharedText = null
                flushSharedText(svc, state, shared)
            }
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
        if (state.connecting) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pairingRetryHost(activeHost, hostDraft)?.let { scheduleRetry(svc, it) }
    }

    /** Panel state: inside a bounded window, and not the first attempt of a session. */
    private fun publishReconnecting(state: SessionTelemetry) {
        reconnecting = activeHost != null && reconnectWindow.isOpen && !state.connected &&
            !(state.connecting && reconnectWindow.attempts == 0)
    }

    /** Walk the retry ladder inside [reconnectWindow], one settled attempt at a time. */
    private fun scheduleRetry(svc: KiriSessionService, host: String) {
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
                    if (session !== svc || pairingRetryHost(activeHost, hostDraft) != host || generation != retryGeneration ||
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
                if (reconnectJob === coroutineContext[Job]) {
                    if (reconnectWindow.isOpen && reconnectWindow.delayMs(nowMs()) == null) reconnectWindow.close()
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
        activeHost = null
        retryGeneration++
        wasConnected = false
        reconnectWindow.close()
        stopRetryLoop()
        reconnecting = false
    }

    /**
     * Stop retries before dropping the wire. The service also closes a pending socket.
     */
    private fun disconnectSession() {
        userDisconnected = true
        switchProbeJob?.cancel()
        stopAutoReconnect()
        inbound = null
        lastSyncedClipboard = null
        micMessage = null
        val svc = session ?: return
        svc.stopMicCapture() // mute first: no captured audio outlives the session
        svc.disconnect()
    }

    private fun showClipboardToast(message: String) {
        clipboardToast?.cancel()
        clipboardToast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun handleShareIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND || incoming.type?.startsWith("text/") != true) return
        val text = incoming.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotEmpty() } ?: return
        incoming.removeExtra(Intent.EXTRA_TEXT)
        val svc = session
        if (telemetry.connected && svc != null) {
            flushSharedText(svc, telemetry, text)
        } else {
            pendingSharedText = text
        }
    }

    private fun flushSharedText(svc: KiriSessionService, state: SessionTelemetry, text: String) {
        lastSyncedClipboard = text
        svc.sendClipboard(text)
        val label = state.hostCaps.name.ifBlank { if (state.hostCaps.isLinux) "Linux" else "Mac" }
        showClipboardToast("Sent to $label clipboard")
    }

    private fun readPhoneClipboard(): String? {
        val cm = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0)?.coerceToText(this)?.toString()?.takeIf { it.isNotEmpty() }
    }

    private fun syncPhoneClipboardToMac() {
        val text = readPhoneClipboard() ?: return
        if (text != lastSyncedClipboard) {
            lastSyncedClipboard = text
            session?.sendClipboard(text)
        }
    }

    private fun sendMacShortcut(keycode: Int, modifiers: Int = DeckModifier.NONE) {
        val svc = session ?: return
        val rev = telemetry.activeLayoutRev
        lifecycleScope.launch {
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(keycode, modifiers, isDown = true), rev, 0))
            delay(25L)
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(keycode, modifiers, isDown = false), rev, 0))
        }
    }

    private fun pastePhoneToMac() {
        val svc = session ?: return
        val text = readPhoneClipboard()
        val mod = if (telemetry.hostCaps.isLinux) DeckModifier.CTRL else DeckModifier.CMD
        lifecycleScope.launch {
            if (text != null) {
                lastSyncedClipboard = text
                svc.sendClipboard(text)
                delay(60L)
            }
            val rev = telemetry.activeLayoutRev
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(DeckKeycode.V, mod, isDown = true), rev, 0))
            delay(25L)
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(DeckKeycode.V, mod, isDown = false), rev, 0))
        }
    }

    private fun copyFromMac() {
        val svc = session ?: return
        val mod = if (telemetry.hostCaps.isLinux) DeckModifier.CTRL else DeckModifier.CMD
        lifecycleScope.launch {
            val rev = telemetry.activeLayoutRev
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(DeckKeycode.C, mod, isDown = true), rev, 0))
            delay(25L)
            svc.sendControlFrame(DeckWire.keyFrame(DeckKey(DeckKeycode.C, mod, isDown = false), rev, 0))
            delay(180L)
            svc.pullMacClipboard()
        }
    }

    private fun editHost(host: String) {
        if (host != hostDraft) {
            if (activeHost != null) disconnectSession()
            hostDraft = host
        }
        scanMessage = null
    }

    private fun forgetHost() {
        disconnectSession()
        hostDraft = ""
        scanMessage = null
        // An empty saved value suppresses the private build preset too.
        hostRegistry.selectHost("")
    }

    private fun scanHost() {
        if (scanning) return
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) != ConnectionResult.SUCCESS) {
            scanMessage = "QR scanning needs Google Play Services. Type or paste the Mac address instead."
            return
        }
        disconnectSession()
        val generation = retryGeneration
        scanning = true
        scanMessage = null
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                if (!isDestroyed && generation == retryGeneration) {
                    val value = code.rawValue
                    if (value != null && tailscaleIpv4(value) != null) {
                        editHost(value)
                        scanMessage = "Address filled. Verify it in Tailscale before connecting."
                    } else {
                        scanMessage = "Invalid QR. Scan the Folio code containing only the Mac’s Tailscale IPv4."
                    }
                }
            }
            .addOnFailureListener {
                if (!isDestroyed && generation == retryGeneration) {
                    scanMessage = "QR scanning is unavailable. Type or paste the Mac address instead."
                }
            }
            .addOnCompleteListener { if (!isDestroyed) scanning = false }
    }

    private fun scanQrForAddMachine(
        onScanned: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (addMachineScanning) return
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) != ConnectionResult.SUCCESS) {
            onError("QR scanning needs Google Play Services. Type or paste the Tailscale IPv4 instead.")
            return
        }
        addMachineScanning = true
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                if (!isDestroyed) {
                    val value = code.rawValue?.trim()
                    if (value != null && tailscaleIpv4(value) != null) {
                        onScanned(value)
                    } else {
                        onError("Invalid QR. Scan the Folio code containing only the host's Tailscale IPv4.")
                    }
                }
            }
            .addOnFailureListener {
                if (!isDestroyed) {
                    onError("QR scanning is unavailable. Type or paste the Tailscale IPv4 instead.")
                }
            }
            .addOnCompleteListener { if (!isDestroyed) addMachineScanning = false }
    }

    private fun saveAndConnectAddedMachine(name: String, ip: String) {
        val cleanIp = ip.trim()
        if (tailscaleIpv4(cleanIp) == null) return
        val displayName = name.trim().ifBlank { cleanIp }
        savedHosts = hostRegistry.upsertHost(SavedHost(displayName, cleanIp, "macos"))
        hostReachability = hostReachability + (cleanIp to true)
        addMachineOpen = false
        hostDraft = cleanIp
        scanMessage = null
        hostRegistry.selectHost(cleanIp)
        session?.let { startSession(it, cleanIp) }
    }

    private fun saveAddedMachineOnly(name: String, ip: String) {
        val cleanIp = ip.trim()
        if (tailscaleIpv4(cleanIp) == null) return
        val displayName = name.trim().ifBlank { cleanIp }
        savedHosts = hostRegistry.upsertHost(SavedHost(displayName, cleanIp, "macos"))
        hostReachability = hostReachability + (cleanIp to false)
        addMachineOpen = false
        showClipboardToast("Saved $displayName")
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as KiriSessionService.LocalBinder).getService()
            session = svc
            svc.onControlFrame = { frame ->
                if (frame.type == ControlType.WINDOW_LIST_RESP) inbound = frame
            }
            svc.onClipboardFromMac = { text ->
                runOnUiThread {
                    if (!isDestroyed && text != lastSyncedClipboard) {
                        lastSyncedClipboard = text
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("Host clipboard", text))
                        val label = telemetry.hostCaps.name.ifBlank { if (telemetry.hostCaps.isLinux) "Linux" else "Mac" }
                        showClipboardToast("Copied from $label")
                    }
                }
            }
            viewport?.let(svc::measureViewport)
            surface?.let(svc::attachSurface)
            collector?.cancel()
            val live = svc.telemetry.value
            if (live.connected || live.connecting) {
                activeHost = pairingRetryHost(live.hostAddress, hostDraft)
                if (activeHost == null) svc.disconnect()
                else if (live.connecting) reconnectWindow.open(nowMs())
            } else if (!userDisconnected && tailscaleIpv4(hostDraft) != null) {
                startSession(svc, hostDraft)
            }
            collector = lifecycleScope.launch { svc.telemetry.collect { onSessionState(svc, it) } }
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
        userDisconnected = savedInstanceState?.getBoolean("user_disconnected", false) ?: false
        savedHosts = hostRegistry.loadHosts()
        hostDraft = hostRegistry.activeHostIp(BuildConfig.MAC_IP)
        streamQualityMode = StreamQualityMode.fromId(pairingPrefs.getString("stream_quality_mode", null))
        localCursorEnabled = pairingPrefs.getBoolean("local_cursor_enabled", true)
        handleShareIntent(intent)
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

                Box(Modifier.fillMaxSize()) {
                    FolioRootScreen(
                        geometry = geometry,
                        telemetry = telemetry,
                        streamStatsFlow = session?.streamStats,
                        savedHosts = savedHosts,
                        hostReachability = hostReachability,
                        activeHostIp = activeHost ?: hostDraft,
                        inbound = inbound,
                        onProbeHosts = ::probeSavedHosts,
                        pairingPanel = {
                            ConnectPanel(
                                state = telemetry,
                                host = hostDraft,
                                savedHosts = savedHosts,
                                hostReachability = hostReachability,
                                phoneHint = phoneHint,
                                reconnecting = reconnecting,
                                attempted = activeHost != null,
                                canConnect = session != null,
                                scanning = scanning,
                                scanMessage = scanMessage,
                                onProbeHosts = ::probeSavedHosts,
                                onSelectHost = ::switchToHost,
                                onRemoveHost = ::removeSavedHost,
                                onEdit = ::editHost,
                                onForget = ::forgetHost,
                                onScan = ::scanHost,
                                onCancel = ::disconnectSession,
                                onConnect = { session?.let { startSession(it, hostDraft) } }
                            )
                        },
                        micMessage = telemetry.micError ?: micMessage,
                        onDismissMicMessage = {
                            micMessage = null
                            session?.dismissMicError()
                        },
                        onMic = ::toggleMic,
                        onSkydive = { useMic(skydive = true) },
                        onVoiceVoxtype = { sendMacShortcut(DeckKeycode.RIGHT_OPT_KEY, DeckModifier.OPT) },
                        onSwitchHost = ::switchToHost,
                        onAddMachine = { addMachineOpen = true },
                        dictating = recognizer != null,
                        onDictate = ::toggleDictation,
                        onCancelDictation = ::cancelDictation,
                        onAudio = {
                            session?.let { svc ->
                                micMessage = if (svc.setSystemAudio(!svc.telemetry.value.audioPlaying)) null
                                    else "Host audio unavailable. Wait for video and mute the microphone, then try again."
                            }
                        },
                        onCancel = ::disconnectSession,
                        onReconnect = { session?.let { startSession(it, hostDraft) } },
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
                        onRelease = { session?.releaseAllInput() },
                        onSpotlight = {
                            if (telemetry.hostCaps.isLinux) {
                                sendMacShortcut(DeckKeycode.CMD_KEY, DeckModifier.CMD)
                            } else {
                                sendMacShortcut(DeckKeycode.SPACE, DeckModifier.CMD)
                            }
                        },
                        onAppSwitch = {
                            if (telemetry.hostCaps.isLinux) {
                                sendMacShortcut(DeckKeycode.TAB, DeckModifier.OPT)
                            } else {
                                sendMacShortcut(DeckKeycode.TAB, DeckModifier.CMD)
                            }
                        },
                        onToggleStreamQuality = {
                            val next = streamQualityMode.next()
                            streamQualityMode = next
                            pairingPrefs.edit().putString("stream_quality_mode", next.id).apply()
                            showClipboardToast("Stream quality: ${next.label}")
                        },
                        streamQualityMode = streamQualityMode,
                        localCursorEnabled = localCursorEnabled,
                        onToggleLocalCursor = {
                            localCursorEnabled = !localCursorEnabled
                            pairingPrefs.edit().putBoolean("local_cursor_enabled", localCursorEnabled).apply()
                        },
                        onEsc = { sendMacShortcut(DeckKeycode.ESC, DeckModifier.NONE) },
                        onPasteToMac = ::pastePhoneToMac,
                        onCopyFromMac = ::copyFromMac
                    )

                    AddMachineSheet(
                        visible = addMachineOpen,
                        scanning = addMachineScanning,
                        onScanQr = ::scanQrForAddMachine,
                        onConnectAndSave = ::saveAndConnectAddedMachine,
                        onSaveAnyway = ::saveAddedMachineOnly,
                        onDismiss = { addMachineOpen = false }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (telemetry.connected && telemetry.renderedFrames > 0L && !addMachineOpen &&
            event.deviceId > 0 && !event.isSystem
        ) {
            val action = event.action
            if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
                val mapped = HardwareInputBridge.mapAndroidKeyEvent(
                    keyCode = event.keyCode,
                    metaState = event.metaState,
                    unicodeChar = event.unicodeChar,
                    isDown = action == KeyEvent.ACTION_DOWN
                )
                if (mapped != null) {
                    session?.sendControlFrame(DeckWire.keyFrame(mapped, telemetry.activeLayoutRev, 0))
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (telemetry.connected && telemetry.renderedFrames > 0L && !addMachineOpen &&
            event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) &&
            event.actionMasked == MotionEvent.ACTION_SCROLL
        ) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (vScroll != 0f || hScroll != 0f) {
                session?.sendPointer(
                    PointerEvent(
                        kind = PointerKind.SCROLL,
                        xNorm = -1f,
                        yNorm = -1f,
                        dx = -hScroll * MOUSE_SCROLL_SCALE,
                        dy = vScroll * MOUSE_SCROLL_SCALE
                    )
                )
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("user_disconnected", userDisconnected)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
            if (telemetry.connected) {
                syncPhoneClipboardToMac()
            }
        }
    }

    override fun onPause() {
        cancelDictation()
        session?.onAppBackgrounded() // PRD: mute the microphone and release held keys off-foreground
        stopRetryLoop() // retries only fire in the foreground window
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { phoneHint = withContext(Dispatchers.IO) { phoneTailscaleHint() } }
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
            svc.onClipboardFromMac = null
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
    streamStatsFlow: StateFlow<StreamStats>?,
    savedHosts: List<SavedHost>,
    hostReachability: Map<String, Boolean>,
    activeHostIp: String,
    inbound: ControlFrame?,
    onProbeHosts: () -> Unit,
    pairingPanel: @Composable () -> Unit,
    micMessage: String?,
    onDismissMicMessage: () -> Unit,
    onMic: () -> Unit,
    onSkydive: () -> Unit,
    onVoiceVoxtype: () -> Unit,
    onSwitchHost: (SavedHost) -> Unit,
    onAddMachine: () -> Unit,
    dictating: Boolean,
    onDictate: () -> Unit,
    onCancelDictation: () -> Unit,
    onAudio: () -> Unit,
    onCancel: () -> Unit,
    onReconnect: () -> Unit,
    onRetry: () -> Unit,
    onViewport: (ResizeRequest) -> Unit,
    onSurface: (android.view.Surface) -> Unit,
    onDestroyed: (android.view.Surface) -> Unit,
    onPointer: (PointerEvent) -> Unit,
    onControl: (ControlFrame) -> Unit,
    onRelease: () -> Unit,
    onSpotlight: () -> Unit,
    onAppSwitch: () -> Unit,
    streamQualityMode: StreamQualityMode,
    onToggleStreamQuality: () -> Unit,
    localCursorEnabled: Boolean,
    onToggleLocalCursor: () -> Unit,
    onEsc: () -> Unit,
    onPasteToMac: () -> Unit,
    onCopyFromMac: () -> Unit
) {
    val colors = KiriTheme.colors
    var windowY by remember { mutableIntStateOf(0) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var windowsOpen by remember(telemetry.connected) { mutableStateOf(false) }
    var keyboardOpen by remember(telemetry.connected) { mutableStateOf(false) }
    var inputMode by rememberSaveable { mutableStateOf(SurfaceInputMode.TRACKPAD) }
    var mirror by rememberSaveable { mutableStateOf(true) }
    var zoom by remember { mutableStateOf(ViewportTransform.Identity) }
    val posture = geometry?.posture ?: FoldPosture.UNFOLDED
    val hinge = geometry?.hingeBoundsPx?.takeIf { posture == FoldPosture.FLEX_LAPTOP }
    val rev = telemetry.activeLayoutRev
    val scale = geometry?.scaleX100 ?: (androidx.compose.ui.platform.LocalDensity.current.density * 100).toInt().coerceIn(100, 300)
    val ready = telemetry.connected && telemetry.renderedFrames > 0 && !telemetry.videoStalled
    val viewportSize = VideoSize(viewport.width.coerceAtLeast(1), viewport.height.coerceAtLeast(1))
    val fitSize = telemetry.visibleSize?.fit(viewportSize) ?: viewportSize
    val fillScale = ViewportTransform.fillScale(
        viewportSize.width.toFloat(),
        viewportSize.height.toFloat(),
        fitSize.width.toFloat(),
        fitSize.height.toFloat()
    )
    val canFill = fillScale > ViewportTransform.ZOOMED_THRESHOLD
    LaunchedEffect(telemetry.connected, mirror) {
        zoom = ViewportTransform.Identity
    }
    LaunchedEffect(viewport, fitSize) {
        zoom = zoom.clamp(
            viewportSize.width.toFloat(),
            viewportSize.height.toFloat(),
            fitSize.width.toFloat(),
            fitSize.height.toFloat()
        )
    }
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
    val switcher = rememberWindowSwitcherController(onControl, key = telemetry.connectionId) { rev }
    val resolvedHostName = telemetry.hostCaps.name.ifBlank {
        savedHosts.firstOrNull { it.ip == activeHostIp }?.name
            ?: if (telemetry.hostCaps.isLinux) "Linux" else "Mac"
    }
    var axBannerDismissed by remember(telemetry.connected, telemetry.macAccessibilityMissing) { mutableStateOf(false) }

    LaunchedEffect(inbound) { inbound?.let(switcher::onControlFrame) }
    LaunchedEffect(
        viewport,
        posture,
        scale,
        mirror,
        streamQualityMode,
        telemetry.wanRttBucket,
        telemetry.lan120Bucket,
        telemetry.wanConstrained
    ) {
        if (viewport.width >= 64 && viewport.height >= 64) {
            // IME and fold animations report intermediate sizes on every frame.
            delay(180L)
            val effectiveRtt = when {
                telemetry.wanRttBucket -> StreamAdaptation.WAN_RTT_THRESHOLD_MS + 10f
                telemetry.lan120Bucket -> 5f
                else -> 20f
            }
            onViewport(
                StreamAdaptation.effectiveResizeRequest(
                    viewportWidth = viewport.width,
                    viewportHeight = viewport.height,
                    scaleX100 = scale,
                    posture = posture,
                    mirror = mirror,
                    mode = streamQualityMode,
                    rttMs = effectiveRtt,
                    wanConstrained = telemetry.wanConstrained
                )
            )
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
                MacSurface(
                    crop = telemetry.visibleSize,
                    viewport = viewportSize,
                    fitSize = fitSize,
                    zoom = zoom,
                    onZoomChange = { zoom = it },
                    inputMode = inputMode,
                    localCursorActive = inputMode == SurfaceInputMode.TRACKPAD && localCursorEnabled && ready,
                    onSurface = onSurface,
                    onDestroyed = onDestroyed,
                    onPointer = onPointer
                )
                AnimatedVisibility(
                    visible = !telemetry.connected,
                    enter = fadeIn(tween(150, easing = KiriTheme.motion.enter)),
                    exit = fadeOut(tween(160, easing = KiriTheme.motion.exit))
                ) {
                    pairingPanel()
                }
                if (telemetry.connected) {
                    val showListeningPill = telemetry.micTransmitting || telemetry.skydiveArming
                    val showAxBanner = telemetry.macAccessibilityMissing && !axBannerDismissed
                    // Coordinated top overlay stack so ZoomResetChip sits cleanly below any active banner on Cover screens.
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AnimatedVisibility(
                            visible = showListeningPill,
                            enter = fadeIn(tween(130)) +
                                scaleIn(spring(dampingRatio = 0.72f, stiffness = 420f), initialScale = 0.88f) +
                                slideInVertically(spring(dampingRatio = 0.72f, stiffness = 420f)) { -it / 2 },
                            exit = fadeOut(tween(110)) +
                                scaleOut(tween(120), targetScale = 0.90f) +
                                slideOutVertically(tween(120)) { -it / 2 }
                        ) {
                            ListeningAmbientPill(
                                micRoute = telemetry.micRoute,
                                skydiveArming = telemetry.skydiveArming
                            )
                        }
                        if (showAxBanner || micMessage != null) {
                            Column(
                                modifier = Modifier.widthIn(max = 420.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (showAxBanner) {
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(1.dp, colors.hairline, RoundedCornerShape(10.dp)),
                                        shape = RoundedCornerShape(10.dp),
                                        color = colors.surface.copy(alpha = 0.96f)
                                    ) {
                                        Row(
                                            Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "Mac Accessibility needed for mouse, keyboard & Skydive — remove & re-add Folio in Mac System Settings → Accessibility.",
                                                modifier = Modifier.weight(1f),
                                                style = KiriTheme.type.body,
                                                color = colors.inkDim
                                            )
                                            TextButton(onClick = { axBannerDismissed = true }) {
                                                Text("Dismiss", color = colors.cobalt)
                                            }
                                        }
                                    }
                                }
                                if (micMessage != null) {
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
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
                        AnimatedVisibility(
                            visible = zoom.isZoomed,
                            modifier = Modifier.align(Alignment.End),
                            enter = fadeIn(tween(120, easing = KiriTheme.motion.enter)) + scaleIn(tween(140, easing = KiriTheme.motion.enter), initialScale = 0.94f),
                            exit = fadeOut(tween(90, easing = KiriTheme.motion.exit)) + scaleOut(tween(110, easing = KiriTheme.motion.exit), targetScale = 0.96f)
                        ) {
                            ZoomResetChip(
                                scale = zoom.scale,
                                onReset = { zoom = ViewportTransform.Identity }
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = showWaiting && !ready && telemetry.renderedFrames == 0L,
                        enter = fadeIn(tween(160, easing = KiriTheme.motion.enter)),
                        exit = fadeOut(tween(160, easing = KiriTheme.motion.exit))
                    ) {
                        WaitingPanel(
                            state = telemetry,
                            hostLabel = resolvedHostName,
                            streamStatsFlow = streamStatsFlow,
                            onRetry = onRetry
                        )
                    }
                    AnimatedVisibility(
                        visible = telemetry.videoStalled && telemetry.renderedFrames > 0L,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 14.dp),
                        enter = fadeIn(tween(140, easing = KiriTheme.motion.enter)),
                        exit = fadeOut(tween(140, easing = KiriTheme.motion.exit))
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(KiriTheme.shapes.capsule)
                                .background(Color(0xFF0A0D14).copy(alpha = 0.90f))
                                .border(1.dp, colors.arm.copy(alpha = 0.45f), KiriTheme.shapes.capsule)
                                .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(colors.arm)
                            )
                            Text(
                                "Recovering video…",
                                style = KiriTheme.type.body,
                                color = colors.ink
                            )
                            TextButton(onClick = onRetry) {
                                Text("Retry", color = colors.cobalt)
                            }
                        }
                    }
                    if (!keyboardOpen) {
                        SessionControls(
                            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                            hostName = resolvedHostName,
                            hostCaps = telemetry.hostCaps,
                            savedHosts = savedHosts,
                            hostReachability = hostReachability,
                            activeHostIp = activeHostIp,
                            visibleSize = telemetry.visibleSize,
                            streamStatsFlow = streamStatsFlow,
                            onProbeHosts = onProbeHosts,
                            streamHealthy = ready,
                            inputMode = inputMode,
                            mirror = mirror,
                            isZoomed = zoom.isZoomed,
                            canFill = canFill,
                            agentState = telemetry.agentState,
                            micTransmitting = telemetry.micTransmitting,
                            micRoute = telemetry.micRoute,
                            skydiveArming = telemetry.skydiveArming,
                            audioPlaying = telemetry.audioPlaying,
                            onAudio = onAudio,
                            onToggleMirror = { mirror = !mirror },
                            streamQualityMode = streamQualityMode,
                            onToggleStreamQuality = onToggleStreamQuality,
                            onToggleFill = {
                                zoom = if (zoom.isZoomed) {
                                    ViewportTransform.Identity
                                } else {
                                    ViewportTransform(scale = fillScale).clamp(
                                        viewportSize.width.toFloat(),
                                        viewportSize.height.toFloat(),
                                        fitSize.width.toFloat(),
                                        fitSize.height.toFloat()
                                    )
                                }
                            },
                            onDisconnect = onCancel,
                            onToggleInputMode = {
                                inputMode = if (inputMode == SurfaceInputMode.DIRECT) {
                                    SurfaceInputMode.TRACKPAD
                                } else {
                                    SurfaceInputMode.DIRECT
                                }
                            },
                            localCursorEnabled = localCursorEnabled,
                            onToggleLocalCursor = onToggleLocalCursor,
                            onMic = onMic,
                            onSkydive = onSkydive,
                            onVoiceVoxtype = onVoiceVoxtype,
                            onSwitchHost = onSwitchHost,
                            onAddMachine = onAddMachine,
                            onKeyboard = { onCancelDictation(); keyboardOpen = !keyboardOpen },
                            onWindows = { windowsOpen = true },
                            onRefresh = { onControl(ControlFrame(ControlType.REQUEST_IDR, layoutRev = rev)) },
                            onReconnect = onReconnect,
                            onPause = pause,
                            onStop = stop,
                            onSpotlight = onSpotlight,
                            onAppSwitch = onAppSwitch,
                            onEsc = onEsc,
                            onPasteToMac = onPasteToMac,
                            onCopyFromMac = onCopyFromMac
                        )
                    }
                    if (keyboardOpen) {
                        DisposableEffect(Unit) { onDispose { onCancelDictation() } }
                        RemoteKeyboard(
                            dictating = dictating,
                            isLinux = telemetry.hostCaps.isLinux,
                            onDictate = onDictate,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                            inputEnabled = ready && telemetry.decodedLayoutRev == rev,
                            onKey = { onControl(DeckWire.keyFrame(it, rev, 0)) },
                            onClose = { onCancelDictation(); keyboardOpen = false }
                        )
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
        WindowSwitcherSheet(
            visible = windowsOpen,
            controller = switcher,
            onDismiss = { windowsOpen = false },
            hostLabel = resolvedHostName,
            isLinux = telemetry.hostCaps.isLinux,
            onLaunchCommand = onSpotlight
        )
    }
}

@Composable
private fun MacSurface(
    crop: VideoSize?,
    viewport: VideoSize,
    fitSize: VideoSize,
    zoom: ViewportTransform,
    onZoomChange: (ViewportTransform) -> Unit,
    inputMode: SurfaceInputMode,
    localCursorActive: Boolean,
    onSurface: (android.view.Surface) -> Unit,
    onDestroyed: (android.view.Surface) -> Unit,
    onPointer: (PointerEvent) -> Unit
) {
    val latestOnPointer by rememberUpdatedState(onPointer)
    val latestZoom by rememberUpdatedState(zoom)
    val latestOnZoomChange by rememberUpdatedState(onZoomChange)
    val latestViewport by rememberUpdatedState(viewport)
    val latestFitSize by rememberUpdatedState(fitSize)
    val localCursorState = remember { LocalCursorState() }
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val touchController = remember(density) {
        SurfaceTouchController(
            sink = { latestOnPointer(it) },
            coordMapper = { x, y, w, h ->
                latestZoom.viewportToNormalized(
                    x = x,
                    y = y,
                    viewportW = w,
                    viewportH = h,
                    contentW = latestFitSize.width.toFloat(),
                    contentH = latestFitSize.height.toFloat()
                )
            },
            isZoomed = { latestZoom.isZoomed },
            onViewportGesture = { scaleFactor, focusX, focusY, panDx, panDy ->
                latestOnZoomChange(
                    latestZoom.zoomAndPan(
                        scaleFactor = scaleFactor,
                        focusX = focusX,
                        focusY = focusY,
                        panDx = panDx,
                        panDy = panDy,
                        viewportW = latestViewport.width.toFloat(),
                        viewportH = latestViewport.height.toFloat(),
                        contentW = latestFitSize.width.toFloat(),
                        contentH = latestFitSize.height.toFloat()
                    )
                )
            },
            density = density,
            onLocalCursorMove = { nx, ny -> localCursorState.onMove(nx, ny) }
        )
    }
    val latestTouchController by rememberUpdatedState(touchController)
    val latestInputMode by rememberUpdatedState(inputMode)
    SideEffect { touchController.mode = inputMode }

    var touchCue by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(inputMode) {
        if (inputMode == SurfaceInputMode.TRACKPAD) touchCue = null
    }
    val cueColor = KiriTheme.colors.cobalt
    // Clip zoomed video to the viewport, while keeping touch input active across the full viewport
    // (including letterbox margins in Trackpad mode).
    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .layout { measurable, constraints ->
                    val vp = VideoSize(constraints.maxWidth, constraints.maxHeight)
                    val fit = crop?.fit(vp) ?: vp
                    val view = measurable.measure(Constraints.fixed(fit.width, fit.height))
                    layout(view.width, view.height) { view.place(0, 0) }
                }
                .graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.panX
                    translationY = zoom.panY
                }
        ) {
            AndroidView(modifier = Modifier.matchParentSize(), factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = onSurface(holder.surface)
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            if (width > 0 && height > 0) onSurface(holder.surface)
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            latestTouchController.cancel()
                            onDestroyed(holder.surface)
                        }
                    })
                }
            })
        }
        AndroidView(modifier = Modifier.matchParentSize(), factory = { ctx ->
            android.view.View(ctx).apply {
                setOnTouchListener { view, event ->
                    if (latestInputMode == SurfaceInputMode.DIRECT) {
                        touchCue = when (event.actionMasked) {
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> null
                            else -> Offset(event.x.coerceIn(0f, view.width.toFloat()), event.y.coerceIn(0f, view.height.toFloat()))
                        }
                    }
                    latestTouchController.onMotionEvent(event, view.width, view.height)
                    true
                }
            }
        })
        if (inputMode == SurfaceInputMode.DIRECT) {
            Canvas(Modifier.matchParentSize()) {
                touchCue?.let { drawCircle(cueColor, radius = 7.dp.toPx(), center = it, alpha = 0.4f) }
            }
        }
        LocalCursorOverlay(
            state = localCursorState,
            enabled = localCursorActive,
            fitSize = fitSize,
            zoom = zoom,
            modifier = Modifier.matchParentSize()
        )
    }
}

@Composable
private fun ListeningAmbientPill(
    micRoute: MicRoute,
    skydiveArming: Boolean
) {
    val colors = KiriTheme.colors
    val dotColor = when {
        skydiveArming -> colors.cobalt
        micRoute == MicRoute.ROUTED -> colors.live
        micRoute == MicRoute.STARTING -> colors.cobalt
        else -> colors.arm
    }
    val label = when {
        skydiveArming -> "Arming…"
        micRoute == MicRoute.ROUTED -> "Listening"
        micRoute == MicRoute.STARTING -> "Connecting mic…"
        else -> "Mic route lost"
    }
    val pulseTransition = rememberInfiniteTransition(label = "AmbientListeningPulse")
    val pulse = pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ListeningDotPulse"
    )
    Row(
        modifier = Modifier
            .clip(KiriTheme.shapes.capsule)
            .background(Color(0xFF0A0D14).copy(alpha = 0.88f))
            .border(1.dp, dotColor.copy(alpha = 0.42f), KiriTheme.shapes.capsule)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            Modifier
                .size(8.dp)
                .graphicsLayer {
                    val p = pulse.value
                    alpha = p
                    val s = 0.85f + 0.25f * p
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
            color = colors.ink,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun ZoomResetChip(
    scale: Float,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = KiriTheme.colors
    val label = String.format(java.util.Locale.US, "%.1f× · Fit", scale)
    Box(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(KiriTheme.shapes.capsule)
            .background(colors.surface.copy(alpha = 0.90f))
            .border(1.dp, colors.hairline, KiriTheme.shapes.capsule)
            .clickable(role = Role.Button, onClick = onReset)
            .semantics { contentDescription = "Reset zoom to fit screen" }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = KiriTheme.type.numericSmall, color = colors.ink, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun ConnectPanel(
    state: SessionTelemetry,
    host: String,
    savedHosts: List<SavedHost>,
    hostReachability: Map<String, Boolean>,
    phoneHint: String?,
    reconnecting: Boolean,
    attempted: Boolean,
    canConnect: Boolean,
    scanning: Boolean,
    scanMessage: String?,
    onProbeHosts: () -> Unit,
    onSelectHost: (SavedHost) -> Unit,
    onRemoveHost: (SavedHost) -> Unit,
    onEdit: (String) -> Unit,
    onForget: () -> Unit,
    onScan: () -> Unit,
    onCancel: () -> Unit,
    onConnect: () -> Unit
) {
    val colors = KiriTheme.colors
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val valid = tailscaleIpv4(host) != null
    val statusDot = when {
        state.connecting -> colors.cobalt
        reconnecting || attempted -> colors.arm
        else -> colors.inkFaint
    }
    LaunchedEffect(savedHosts) {
        onProbeHosts()
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = colors.surface.copy(alpha = 0.96f),
        modifier = Modifier
            .safeDrawingPadding()
            .padding(16.dp)
            .widthIn(max = 380.dp)
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(20.dp))
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(statusDot))
                Text("FOLIO", style = KiriTheme.type.label, color = colors.inkDim)
            }
            if (savedHosts.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (saved in savedHosts) {
                        val isSelected = saved.ip == host
                        val isOnline = hostReachability[saved.ip] == true
                        val canRemove = savedHosts.size > 1 || !isSelected
                        val interaction = remember { MutableInteractionSource() }
                        val pressed by interaction.collectIsPressedAsState()
                        val pressScale by animateFloatAsState(
                            if (pressed) 0.96f else 1f,
                            spring(dampingRatio = 0.62f, stiffness = 520f),
                            label = "HostChipPress"
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    when {
                                        pressed -> colors.elevated
                                        isSelected -> colors.cobalt.copy(alpha = 0.20f)
                                        else -> colors.elevated.copy(alpha = 0.72f)
                                    }
                                )
                                .border(
                                    1.dp,
                                    if (isSelected) colors.cobalt.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.12f),
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable(
                                    interactionSource = interaction,
                                    indication = null,
                                    enabled = canConnect && !scanning,
                                    role = Role.Button
                                ) {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    keyboard?.hide()
                                    focus.clearFocus()
                                    onSelectHost(saved)
                                }
                                .padding(start = 12.dp, end = if (canRemove) 6.dp else 12.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (isOnline) colors.live else colors.inkFaint.copy(alpha = 0.35f))
                                    .border(1.dp, if (isOnline) colors.live else colors.inkFaint, CircleShape)
                            )
                            Text(
                                text = saved.name,
                                style = KiriTheme.type.body.copy(
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = colors.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                Modifier
                                    .clip(KiriTheme.shapes.capsule)
                                    .background(colors.surface.copy(alpha = 0.7f))
                                    .border(1.dp, Color.White.copy(alpha = 0.10f), KiriTheme.shapes.capsule)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = saved.osLabel,
                                    style = KiriTheme.type.numericTiny,
                                    color = colors.inkDim,
                                    maxLines = 1
                                )
                            }
                            if (canRemove) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button) {
                                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                            onRemoveHost(saved)
                                        }
                                        .semantics { contentDescription = "Remove ${saved.name}" },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("×", style = KiriTheme.type.body, color = colors.inkFaint)
                                }
                            }
                        }
                    }
                }
            }
            Text(
                text = when {
                    reconnecting && state.connecting -> "Reconnecting…"
                    state.connecting -> "Connecting…"
                    reconnecting -> "Host unreachable. Reconnecting…"
                    attempted -> "Can’t reach host"
                    else -> "Connect to a machine"
                },
                style = MaterialTheme.typography.headlineSmall,
                color = colors.ink
            )
            Text(
                text = if (attempted && !state.connecting) {
                    "Check the host address in Tailscale and confirm Folio is running on that machine."
                } else {
                    "Tap a saved machine above for 1-tap connect, or enter a Tailscale IPv4 / scan QR to add a new host."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.inkDim
            )
            if (phoneHint != null) {
                Text("Phone Tailscale IP: $phoneHint", color = colors.ink, style = KiriTheme.type.numeric)
            }
            OutlinedTextField(
                value = host,
                onValueChange = onEdit,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Host Tailscale IPv4") },
                placeholder = { Text("Type or paste the address") },
                textStyle = KiriTheme.type.numeric,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                enabled = !scanning,
                isError = host.isNotEmpty() && !valid,
                supportingText = if (host.isNotEmpty() && !valid) {
                    { Text("Use four numbers in 100.64.0.0–100.127.255.255, with no leading zeros or spaces.") }
                } else if (host.isEmpty()) {
                    { Text("Use the address or QR shown by Folio on your host.") }
                } else null
            )
            if (scanMessage != null) Text(scanMessage, style = MaterialTheme.typography.bodyMedium, color = colors.inkDim)
            Button(
                enabled = canConnect && valid && !state.connecting && !scanning,
                onClick = { keyboard?.hide(); focus.clearFocus(); onConnect() },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text(if (attempted) "Retry" else "Connect")
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = !scanning, onClick = { keyboard?.hide(); focus.clearFocus(); onScan() }) {
                    Text(if (scanning) "Scanning…" else "Scan QR")
                }
                TextButton(onClick = onForget) {
                    Text("Forget host")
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
private fun AddMachineSheet(
    visible: Boolean,
    scanning: Boolean,
    onScanQr: (onScanned: (String) -> Unit, onError: (String) -> Unit) -> Unit,
    onConnectAndSave: (name: String, ip: String) -> Unit,
    onSaveAnyway: (name: String, ip: String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = KiriTheme.colors
    val motion = KiriTheme.motion
    BackHandler(enabled = visible) { onDismiss() }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(140, easing = motion.enter)),
        exit = fadeOut(tween(110, easing = motion.exit))
    ) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val view = LocalView.current
        val scope = rememberCoroutineScope()

        var machineName by remember { mutableStateOf("") }
        var ipDraft by remember { mutableStateOf("") }
        var probing by remember { mutableStateOf(false) }
        var probeOffline by remember { mutableStateOf(false) }
        var qrMessage by remember { mutableStateOf<String?>(null) }

        val cleanIp = ipDraft.trim()
        val valid = tailscaleIpv4(cleanIp) != null

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !probing && !scanning
                ) {
                    keyboard?.hide()
                    focus.clearFocus()
                    onDismiss()
                }
                .safeDrawingPadding()
                .imePadding()
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            val cardShape = RoundedCornerShape(20.dp)
            Surface(
                shape = cardShape,
                color = Color(0xFF0B0F18).copy(alpha = 0.96f),
                modifier = Modifier
                    .animateEnterExit(
                        enter = scaleIn(spring(dampingRatio = 0.78f, stiffness = 460f), initialScale = 0.94f),
                        exit = scaleOut(tween(110, easing = motion.exit), targetScale = 0.96f)
                    )
                    .widthIn(max = 380.dp)
                    .fillMaxWidth()
                    .border(1.dp, Color.White.copy(alpha = 0.14f), cardShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { /* consume backdrop taps inside card */ }
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(colors.cobalt))
                        Text("ADD MACHINE", style = KiriTheme.type.label, color = colors.inkDim)
                        Spacer(Modifier.weight(1f))
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable(enabled = !probing, role = Role.Button) {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    keyboard?.hide()
                                    focus.clearFocus()
                                    onDismiss()
                                }
                                .semantics { contentDescription = "Close add machine sheet" },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("×", style = KiriTheme.type.title, color = colors.inkDim)
                        }
                    }

                    Text(
                        text = "Add a Linux or macOS host",
                        style = KiriTheme.type.title,
                        color = colors.ink
                    )
                    Text(
                        text = "Enter its Tailscale IPv4 or scan the QR code shown by Folio. Your current session stays live until you switch.",
                        style = KiriTheme.type.body,
                        color = colors.inkDim
                    )

                    OutlinedTextField(
                        value = machineName,
                        onValueChange = { machineName = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Machine name (optional)") },
                        placeholder = { Text("e.g. Citadel, Mac Studio") },
                        singleLine = true,
                        enabled = !probing && !scanning
                    )

                    OutlinedTextField(
                        value = ipDraft,
                        onValueChange = {
                            ipDraft = it
                            probeOffline = false
                            qrMessage = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Tailscale IPv4") },
                        placeholder = { Text("100.x.y.z") },
                        textStyle = KiriTheme.type.numeric,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !probing && !scanning,
                        isError = ipDraft.isNotEmpty() && !valid,
                        supportingText = if (ipDraft.isNotEmpty() && !valid) {
                            { Text("Use four numbers in 100.64.0.0–100.127.255.255, with no leading zeros or spaces.") }
                        } else null
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            enabled = !probing && !scanning,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                keyboard?.hide()
                                focus.clearFocus()
                                qrMessage = null
                                onScanQr(
                                    { scannedIp ->
                                        ipDraft = scannedIp
                                        probeOffline = false
                                        qrMessage = "Address filled from QR."
                                    },
                                    { err -> qrMessage = err }
                                )
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = if (scanning) "Scanning…" else "Scan QR",
                                style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
                                color = colors.ink
                            )
                        }
                        if (qrMessage != null) {
                            Text(
                                text = qrMessage!!,
                                style = KiriTheme.type.caption,
                                color = colors.inkDim,
                                modifier = Modifier.padding(start = 10.dp).weight(1f, fill = false)
                            )
                        }
                    }

                    if (probeOffline) {
                        val warnShape = RoundedCornerShape(10.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(warnShape)
                                .background(colors.arm.copy(alpha = 0.12f))
                                .border(1.dp, colors.arm.copy(alpha = 0.42f), warnShape)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Machine didn't respond on port 7710 — check Tailscale & Folio host",
                                style = KiriTheme.type.body,
                                color = colors.arm
                            )
                            OutlinedButton(
                                onClick = {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    onSaveAnyway(machineName, cleanIp)
                                },
                                shape = RoundedCornerShape(8.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, colors.arm.copy(alpha = 0.55f)),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                            ) {
                                Text(
                                    text = "Save anyway",
                                    style = KiriTheme.type.body.copy(fontWeight = FontWeight.Medium),
                                    color = colors.ink
                                )
                            }
                        }
                    }

                    Button(
                        enabled = valid && !probing && !scanning,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            keyboard?.hide()
                            focus.clearFocus()
                            probing = true
                            probeOffline = false
                            qrMessage = null
                            scope.launch {
                                val reachable = probeHostReachable(cleanIp, 500)
                                probing = false
                                if (reachable) {
                                    onConnectAndSave(machineName, cleanIp)
                                } else {
                                    probeOffline = true
                                }
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        if (probing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = colors.ink,
                                strokeWidth = 2.dp
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Checking host…")
                        } else {
                            Text("Connect & Save")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WaitingPanel(
    state: SessionTelemetry,
    hostLabel: String,
    streamStatsFlow: StateFlow<StreamStats>?,
    onRetry: () -> Unit
) {
    val colors = KiriTheme.colors
    val stats = streamStatsFlow?.collectAsState()?.value
    val packets = stats?.videoPackets ?: state.videoPackets
    val assembled = stats?.assembledFrames ?: state.assembledFrames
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
                    text = if (state.renderedFrames == 0L) "Starting $hostLabel video…" else "Video paused",
                    style = KiriTheme.type.title,
                    color = colors.ink
                )
            }
            Text(
                text = when {
                    state.renderedFrames > 0 && state.decodedLayoutRev != 0 &&
                        state.decodedLayoutRev != state.activeLayoutRev ->
                        "Waiting for the $hostLabel display layout to update. Retry if touch stays paused."
                    packets == 0L -> if (state.hostCaps.isLinux) {
                        "Connected. If video doesn’t appear, check that folio-linux-host is capturing the display on $hostLabel."
                    } else {
                        "Connected. If video doesn’t appear, check Screen Recording permission for Folio on your Mac."
                    }
                    assembled == 0L -> "Frames are arriving incomplete. Check the network and retry."
                    else -> "Move a window on $hostLabel or tap Retry video."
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