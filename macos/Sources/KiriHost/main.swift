import Foundation
import AppKit
import CoreGraphics
import KiriProtocol
import Synchronization

private let hostLogLock = NSLock()
private let hostLogURL: URL = FileManager.default.homeDirectoryForCurrentUser
    .appendingPathComponent("Library/Logs/Folio/host.log")

// Keep diagnostics visible immediately when stdout is redirected on the Mac,
// and append to ~/Library/Logs/Folio/host.log so LaunchServices launches remain inspectable.
func hostLog(_ message: String) {
    let line = Data((message + "\n").utf8)
    hostLogLock.withLock {
        try? FileHandle.standardOutput.write(contentsOf: line)
        let dir = hostLogURL.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        if !FileManager.default.fileExists(atPath: hostLogURL.path) {
            FileManager.default.createFile(atPath: hostLogURL.path, contents: nil)
        }
        if let fh = try? FileHandle(forWritingTo: hostLogURL) {
            defer { try? fh.close() }
            _ = try? fh.seekToEnd()
            try? fh.write(contentsOf: line)
        }
    }
}

@MainActor
final class KiriHostCoordinator {
    private let display = VirtualDisplayManager()
    private let pipeline = CaptureEncodePipeline()
    private let input = InputInjector()
    private let windows = WindowController()
    private let transport: TransportServer
    private var menuBar: MenuBarController?
    private var currentLayoutRev: UInt32 = 1
    private var clientRevision: UInt32?
    private var generation: UInt64 = 0
    private var pendingLayout: ResizeRequest?
    private var desiredLayout: ResizeRequest?
    private var recoveryAttempts = 0
    private var configuring = false
    private static let maxClipboardBytes = 65_536
    private var captureActive = false
    private var effectiveMirrorActive = false
    private var captureDisplayID: CGDirectDisplayID = kCGNullDirectDisplay
    private var clipboardTimer: DispatchSourceTimer?
    private var lastPasteboardChangeCount: Int = NSPasteboard.general.changeCount
    private var lastClipboardFromPhone: String?
    private var lastIdrRequestUs: UInt64 = 0
    // Drop unauthorized frames on the transport queue, even while the prompt occupies main.
    private nonisolated let screenAuthorized = Atomic(false)
    private nonisolated var isAuthorized: Bool { screenAuthorized.load(ordering: .acquiring) }

    init(transport: TransportServer) {
        self.transport = transport
    }

    func run() {
        let app = NSApplication.shared
        _ = app.setActivationPolicy(.accessory)
        let menu = MenuBarController.installOnMainThread()
        menuBar = menu
        // Private build: no HTTP agent listener or agent resume action.
        menu.setAgentState(.stopped)
        transport.onSystemAudioEnable = { [pipeline] enabled, token in
            pipeline.setSystemAudioEnabled(enabled, token: token)
        }
        pipeline.onSystemAudio = { [transport] packet, generation, revision, token in
            transport.sendSystemAudio(packet, generation: generation, revision: revision, token: token)
        }
        pipeline.onEncodedFrame = { [weak self, transport] unit, completion in
            transport.sendEncodedFrame(unit, completion: completion)
            if unit.isKeyframe {
                DispatchQueue.main.async {
                    guard let self, self.generation == unit.generation else { return }
                    self.recoveryAttempts = 0
                }
            }
        }
        pipeline.onEncoderStatusChange = { status in
            menu.setEncoder(status)
            hostLog("[KiriHost] Encoder status -> \(status)")
        }
        pipeline.onCaptureStopped = { [weak self] epoch in
            DispatchQueue.main.async {
                guard let self, self.generation == epoch else { return }
                guard self.recoveryAttempts < 3, let request = self.desiredLayout else {
                    self.generation &+= 1
                    self.transport.beginLayout(self.generation, revision: self.currentLayoutRev)
                    self.captureActive = false
                    self.input.releaseAll()
                    self.menuBar?.setDisplay(nil)
                    self.menuBar?.setEncoder("Unavailable")
                    return
                }
                self.recoveryAttempts += 1
                self.scheduleLayout(request, revision: self.currentLayoutRev, isRecovery: true)
            }
        }
        transport.onMediaReady = { [weak self, pipeline] in
            guard self?.isAuthorized == true else { return }
            hostLog("[KiriHost] Phone UDP ready, requesting IDR")
            pipeline.requestImmediateKeyframe()
        }
        transport.onClientConnected = { [weak self] in
            DispatchQueue.main.async {
                self?.clientRevision = nil
                self?.menuBar?.setConnection(live: true, peerName: "Paired phone")
                self?.sendHostCapabilities()
                self?.startClipboardMonitor()
            }
        }
        transport.onClientDisconnected = { [weak self] in
            DispatchQueue.main.async {
                self?.stopClipboardMonitor()
                self?.menuBar?.setConnection(live: false)
                self?.pendingLayout = nil
                self?.desiredLayout = nil
                self?.generation &+= 1
                self?.captureActive = false
                self?.effectiveMirrorActive = false
                self?.menuBar?.setDisplay(nil)
                self?.display.reset()
                if let self, !self.configuring {
                    self.configuring = true
                    Task {
                        await self.pipeline.stop()
                        await self.configureLayouts()
                    }
                }
                self?.input.releaseAll()
            }
        }
        transport.onHeartbeatTimeout = { [input] in input.releaseAll() }
        transport.onControlFrame = { [weak self, weak transport] frame in
            // TransportServer already handles heartbeat pings.
            guard let self, let transport, frame.type == .resizeDisplay || self.isAuthorized else { return }
            let epoch = transport.currentInputEpoch
            DispatchQueue.main.async {
                if frame.type == .inputPointer || frame.type == .inputKey {
                    guard epoch == self.transport.currentInputEpoch else { return }
                }
                self.handleControl(frame)
            }
        }

        do {
            try transport.start()
            hostLog("[KiriHost] Paired phone only, TCP \(KiriWire.controlPort) UDP \(KiriWire.mediaPort)")
        } catch {
            hostLog("[KiriHost] Phone transport startup failed: \(error)")
            return
        }
        Task { @MainActor in
            guard await waitForScreenRecording() else { return }
            screenAuthorized.store(true, ordering: .releasing)
            menu.screenRecordingGranted()
            if let pendingLayout {
                scheduleLayout(pendingLayout, revision: currentLayoutRev)
            }
        }
        app.run()
        transport.stop()
    }

    private func sendHostCapabilities() {
        struct HostCaps: Encodable {
            let os: String
            let name: String
            let caps: [String]
        }
        let hostName = Host.current().localizedName ?? "Mac"
        let payload = HostCaps(
            os: "macos",
            name: hostName,
            caps: ["mirror", "virtual_display", "audio_down", "mic_up", "skydive", "clipboard", "windows"]
        )
        if let data = try? JSONEncoder().encode(payload) {
            transport.sendControl(ControlFrame(type: .pairAck, layoutRev: currentLayoutRev, seq: 0, payload: data))
        }
    }

    private func waitForScreenRecording() async -> Bool {
        if CGPreflightScreenCaptureAccess() || CGRequestScreenCaptureAccess() {
            hostLog("[KiriHost] Screen Recording permission granted")
            return true
        }
        hostLog("[KiriHost] Waiting for Screen Recording permission (if rebuilt, remove and re-add Folio in System Settings -> Screen & System Audio Recording)")
        menuBar?.showScreenRecordingSetup()
        while !Task.isCancelled {
            do { try await Task.sleep(for: .seconds(2)) }
            catch { return false }
            if CGPreflightScreenCaptureAccess() {
                hostLog("[KiriHost] Screen Recording permission granted")
                return true
            }
        }
        return false
    }

    // One worker owns startup and all changes. Invalidate outgoing bursts immediately,
    // coalesce pending layouts, and never reuse a capture surface across generations.
    private func scheduleLayout(_ request: ResizeRequest, revision: UInt32, isRecovery: Bool = false) {
        currentLayoutRev = revision
        desiredLayout = request
        if !isRecovery { recoveryAttempts = 0 }
        pendingLayout = request
        guard isAuthorized else { return }
        input.releaseAll()
        captureActive = false
        menuBar?.setDisplay(nil)
        menuBar?.setEncoder("Configuring")
        generation &+= 1
        transport.beginLayout(generation, revision: revision)
        guard !configuring else { return }
        configuring = true
        Task { await configureLayouts() }
    }

    private func configureLayouts() async {
        defer { configuring = false }
        var retryEpoch: UInt64?
        var startupAttempts = 0
        while pendingLayout != nil {
            await pipeline.stop()
            guard let request = pendingLayout else { return }
            pendingLayout = nil
            let epoch = generation, revision = currentLayoutRev
            if retryEpoch != epoch {
                retryEpoch = epoch
                startupAttempts = 0
            }
            startupAttempts += 1
            let width = Int(request.widthPx), height = Int(request.heightPx)
            let fps = max(30, min(120, Int(request.fps)))
            let scale = max(1, min(3, Double(request.scaleX100) / 100))
            do {
                let id: CGDirectDisplayID
                var captureWidth = width, captureHeight = height
                var effectiveMirror = request.mirror
                if request.mirror {
                    display.reset()
                    if let (mirrorID, mode) = Self.resolveMirrorDisplay() {
                        guard width >= 2, height >= 2 else { throw VirtualDisplayManager.Failure.invalidDisplay }
                        id = mirrorID
                        let factor = min(1.0, Double(width) / Double(mode.pixelWidth), Double(height) / Double(mode.pixelHeight))
                        captureWidth = max(2, Int(Double(mode.pixelWidth) * factor) / 2 * 2)
                        captureHeight = max(2, Int(Double(mode.pixelHeight) * factor) / 2 * 2)
                    } else {
                        hostLog("[KiriHost] No active physical display (lid closed?) — falling back to Fold virtual display")
                        effectiveMirror = false
                        id = try display.configure(widthPx: width, heightPx: height, scale: scale, refreshHz: Double(fps))
                    }
                } else {
                    id = try display.configure(widthPx: width, heightPx: height, scale: scale, refreshHz: Double(fps))
                }
                hostLog("[KiriHost] Display id=\(id) mirror=\(effectiveMirror) rev=\(revision) \(captureWidth)x\(captureHeight)@\(fps)")
                try await pipeline.start(displayID: id, width: captureWidth, height: captureHeight, fps: fps,
                                         layoutRev: revision, generation: epoch, mirror: effectiveMirror)
                guard generation == epoch else {
                    await pipeline.stop()
                    continue
                }
                input.updateDisplayBounds(for: id)
                input.updateLayoutRevision(revision)
                captureDisplayID = id
                effectiveMirrorActive = effectiveMirror
                menuBar?.setDisplay(widthPx: captureWidth, heightPx: captureHeight, scale: scale, isVirtual: !effectiveMirror)
                captureActive = true
                transport.markLayoutReady(epoch, revision: revision)
                pipeline.requestImmediateKeyframe()
            } catch {
                hostLog("[KiriHost] Virtual display/capture startup failed rev=\(revision) attempt=\(startupAttempts)/3: \(error)")
                await pipeline.stop()
                guard generation == epoch else { continue }
                menuBar?.setDisplay(nil)
                menuBar?.setEncoder("Unavailable")
                if startupAttempts < 3, generation == epoch, pendingLayout == nil {
                    do { try await Task.sleep(for: .milliseconds(500)) }
                    catch { return }
                    if generation == epoch, pendingLayout == nil {
                        pendingLayout = request
                    }
                }
            }
        }
    }

    private static func resolveMirrorDisplay() -> (CGDirectDisplayID, CGDisplayMode)? {
        let main = CGMainDisplayID()
        if main != kCGNullDirectDisplay, CGDisplayIsActive(main) != 0,
           let mode = CGDisplayCopyDisplayMode(main) {
            return (main, mode)
        }
        var count: UInt32 = 0
        guard CGGetActiveDisplayList(0, nil, &count) == .success, count > 0 else { return nil }
        var ids = [CGDirectDisplayID](repeating: 0, count: Int(count))
        guard CGGetActiveDisplayList(count, &ids, &count) == .success else { return nil }
        let active = ids.prefix(Int(count))
        if let builtIn = active.first(where: { CGDisplayIsBuiltin($0) != 0 }),
           let mode = CGDisplayCopyDisplayMode(builtIn) {
            return (builtIn, mode)
        }
        for candidate in active {
            if let mode = CGDisplayCopyDisplayMode(candidate) {
                return (candidate, mode)
            }
        }
        return nil
    }

    private static func cappedUTF8Data(_ data: Data, maxBytes: Int = maxClipboardBytes) -> Data {
        if data.count <= maxBytes { return data }
        let base = data.startIndex
        var end = maxBytes
        while end > 0 && (data[base + end] & 0xC0) == 0x80 {
            end -= 1
        }
        return Data(data[base..<(base + end)])
    }

    private func startClipboardMonitor() {
        stopClipboardMonitor()
        lastPasteboardChangeCount = NSPasteboard.general.changeCount
        lastClipboardFromPhone = nil
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + .milliseconds(750), repeating: .milliseconds(750), leeway: .milliseconds(100))
        timer.setEventHandler { [weak self] in
            self?.pollPasteboard()
        }
        clipboardTimer = timer
        timer.resume()
    }

    private func stopClipboardMonitor() {
        clipboardTimer?.cancel()
        clipboardTimer = nil
    }

    private func pollPasteboard() {
        let pb = NSPasteboard.general
        let currentCount = pb.changeCount
        guard currentCount != lastPasteboardChangeCount else { return }
        lastPasteboardChangeCount = currentCount
        guard let text = pb.string(forType: .string), !text.isEmpty else { return }
        guard text != lastClipboardFromPhone else { return }
        lastClipboardFromPhone = nil
        let payload = Self.cappedUTF8Data(Data(text.utf8))
        guard !payload.isEmpty else { return }
        transport.sendControl(ControlFrame(type: .clipboardSync, layoutRev: currentLayoutRev, seq: 0, payload: payload))
    }

    private func handleControl(_ frame: ControlFrame) {
        switch frame.type {
        case .resizeDisplay:
            guard let req = ResizeRequest.decode(frame.payload),
                  (1...3840).contains(req.widthPx), (1...3840).contains(req.heightPx) else { return }
            if let clientRevision, frame.layoutRev < clientRevision { return }
            if let clientRevision, frame.layoutRev == clientRevision {
                // A revision identifies one geometry. Ignore duplicates and
                // reject conflicting geometry under the same revision.
                return
            }
            clientRevision = frame.layoutRev
            scheduleLayout(req, revision: frame.layoutRev)

        case .inputPointer:
            // Strict revision-lock: ignore stale positional input from a previous fold layout
            guard captureActive, frame.layoutRev == currentLayoutRev,
                  let ev = PointerEvent.decode(frame.payload) else { return }
            input.injectPointer(ev)

        case .inputKey:
            guard captureActive, frame.layoutRev == currentLayoutRev, frame.payload.count >= 5 else { return }
            let keycode = (UInt16(frame.payload[0]) << 8) | UInt16(frame.payload[1])
            let mods = (UInt16(frame.payload[2]) << 8) | UInt16(frame.payload[3])
            let isDown = (frame.payload[4] & 1) != 0
            let text: String? = frame.payload.count > 5 ? String(data: frame.payload.dropFirst(5), encoding: .utf8) : nil
            input.injectKey(keycode: keycode, modifiers: mods, isDown: isDown, utf8Text: text)

        case .releaseAllInput:
            input.releaseAll()

        case .windowListReq:
            guard captureActive else { return }
            let snap = windows.listWindows(targetDisplayID: captureDisplayID)
            if let data = try? JSONEncoder().encode(snap) {
                transport.sendControl(ControlFrame(type: .windowListResp, layoutRev: currentLayoutRev, seq: frame.seq, payload: data))
            }

        case .bringWindow:
            guard captureActive, frame.layoutRev == currentLayoutRev, frame.payload.count >= 4 else { return }
            let wid = (UInt32(frame.payload[0]) << 24) |
                      (UInt32(frame.payload[1]) << 16) |
                      (UInt32(frame.payload[2]) << 8) |
                      UInt32(frame.payload[3])
            let target = captureDisplayID, mirror = effectiveMirrorActive, revision = currentLayoutRev
            Task {
                let moved = await windows.bringWindowToDisplay(windowID: wid, targetDisplayID: target, mirror: mirror)
                guard captureActive, currentLayoutRev == revision, captureDisplayID == target else { return }
                hostLog("[KiriHost] bring window id=\(wid) success=\(moved)")
                if moved { pipeline.requestImmediateKeyframe() }
                let snap = windows.listWindows(targetDisplayID: target)
                if let data = try? JSONEncoder().encode(snap) {
                    transport.sendControl(ControlFrame(type: .windowListResp, layoutRev: revision, seq: frame.seq, payload: data))
                }
            }

        case .requestIdr:
            let nowUs = CaptureEncodePipeline.monotonicMicros()
            pipeline.notifyPacketLoss()
            transport.notePacketLoss()
            guard nowUs &- lastIdrRequestUs >= 250_000 else { return }
            lastIdrRequestUs = nowUs
            hostLog("[KiriHost] REQUEST_IDR current rev=\(currentLayoutRev)")
            pipeline.requestImmediateKeyframe()

        case .agentStop:
            input.releaseAll()
            transport.sendControl(ControlFrame(type: .agentStopAck, layoutRev: currentLayoutRev, seq: frame.seq))

        case .clipboardSync:
            if frame.flags == 1 {
                let text = NSPasteboard.general.string(forType: .string) ?? ""
                let payload = Self.cappedUTF8Data(Data(text.utf8))
                transport.sendControl(ControlFrame(type: .clipboardSync, layoutRev: currentLayoutRev, seq: frame.seq, payload: payload))
            } else {
                let capped = Self.cappedUTF8Data(frame.payload)
                guard let text = String(data: capped, encoding: .utf8) else { return }
                let pb = NSPasteboard.general
                pb.clearContents()
                pb.setString(text, forType: .string)
                lastClipboardFromPhone = text
                lastPasteboardChangeCount = pb.changeCount
                hostLog("[KiriHost] Synced clipboard from phone (\(text.utf8.count) bytes)")
            }

        case .streamFeedback:
            guard let fb = StreamFeedback.decode(frame.payload) else { return }
            pipeline.applyReceiverFeedback(rttMs: fb.rttMs, lossPermille: fb.lossPermille)
            transport.applyReceiverFeedback(rttMs: fb.rttMs, lossPermille: fb.lossPermille)

        default:
            break
        }
    }
}

@MainActor
private func launchFolio() {
    if CommandLine.arguments.dropFirst().contains("--self-test") {
        pairingSelfTest()
        return
    }
    let app = NSApplication.shared
    _ = app.setActivationPolicy(.accessory)
    guard let phone = PhonePairing.approvedPhone(macIP: macTailscaleHint()) else { return }
    KiriHostCoordinator(transport: TransportServer(peer: phone)).run()
}

launchFolio()