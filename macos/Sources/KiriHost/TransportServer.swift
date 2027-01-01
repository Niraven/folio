import Foundation
import ApplicationServices
import Network
import Synchronization
import KiriProtocol

/// Only the approved phone may connect. Connection state and send continuations run on queue.
public final class TransportServer: @unchecked Sendable {
    private static let maxControlBufferBytes = 1_048_576
    private let queue = DispatchQueue(label: "dev.kiri.transport", qos: .userInteractive)
    private var tcpListener: NWListener?
    private var udpListener: NWListener?
    private var activeControlConn: NWConnection?
    private var activeUdpConn: NWConnection?
    private var controlReady = false
    private var udpReady = false
    private var needsKeyframe = true
    private var generation: UInt64 = 0
    private var rxBuffer = Data()
    private var lastHeartbeatAt: UInt64 = CaptureEncodePipeline.monotonicMicros()
    private var heartbeatWatchdog: DispatchSourceTimer?
    private var heartbeatLate = false
    private let inputEpoch = Atomic<UInt64>(0)
    var currentInputEpoch: UInt64 { inputEpoch.load(ordering: .acquiring) }
    private let micSink = MicLoopbackSink()
    private var layoutRevision: UInt32 = 0
    private var layoutReady = false
    private var audioEnabled = false
    private var audioToken: UInt64 = 0
    private var audioSeq: UInt32 = 0
    private let audioAdmission = NSLock()
    private var audioPending = 0
    private var udpBurstSize = 32
    private var lastPacingDropUs: UInt64 = 0
    var onSystemAudioEnable: (@Sendable (Bool, UInt64) -> Void)?

    public var onClientConnected: (@Sendable () -> Void)?
    public var onControlFrame: (@Sendable (ControlFrame) -> Void)?
    public var onClientDisconnected: (@Sendable () -> Void)?
    public var onHeartbeatTimeout: (@Sendable () -> Void)?
    public var onMediaReady: (@Sendable () -> Void)?

    private let peerIP: String

    init(peer: TailscaleIPv4) {
        self.peerIP = peer.value
    }

    private func allowed(_ conn: NWConnection) -> Bool {
        guard case let .hostPort(host, _) = conn.endpoint,
              let fold = IPv4Address(peerIP) else { return false }
        switch host {
        case .ipv4(let ip): return ip.rawValue == fold.rawValue
        case .ipv6(let ip):
            return ip.rawValue == Data(repeating: 0, count: 10) + Data([255, 255]) + fold.rawValue
        default: return false
        }
    }

    public func start() throws {
        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        let tcpParams = NWParameters(tls: nil, tcp: tcpOpts)
        let tcp = try NWListener(using: tcpParams, on: NWEndpoint.Port(rawValue: KiriWire.controlPort)!)
        let udp = try NWListener(using: .udp, on: NWEndpoint.Port(rawValue: KiriWire.mediaPort)!)
        tcp.newConnectionHandler = { [weak self] conn in self?.acceptControl(conn) }
        udp.newConnectionHandler = { [weak self] conn in self?.acceptUdp(conn) }
        tcpListener = tcp
        udpListener = udp
        for listener in [tcp, udp] {
            listener.stateUpdateHandler = { state in
                if case .failed(let error) = state { hostLog("[KiriHost] Listener failed: \(error)") }
            }
            listener.start(queue: queue)
        }
        startHeartbeatWatchdog()
    }

    public func stop() {
        queue.async {
            self.heartbeatWatchdog?.cancel()
            self.disconnect()
            self.tcpListener?.cancel()
            self.udpListener?.cancel()
        }
    }

    public func sendControl(_ frame: ControlFrame) {
        queue.async { [weak self] in
            self?.activeControlConn?.send(content: frame.encode(), completion: .contentProcessed { error in
                if let error { hostLog("[KiriHost] Control send failed: \(error)") }
            })
        }
    }

    func beginLayout(_ generation: UInt64, revision: UInt32) {
        queue.async {
            self.generation = generation
            self.layoutRevision = revision
            self.layoutReady = false
            self.disableSystemAudio()
            self.needsKeyframe = true
        }
    }

    func markLayoutReady(_ generation: UInt64, revision: UInt32) {
        queue.async {
            guard self.generation == generation, self.layoutRevision == revision else { return }
            self.layoutReady = true
        }
    }

    private func disableSystemAudio() {
        audioEnabled = false
        audioToken &+= 1
        onSystemAudioEnable?(false, audioToken)
    }

    /// Admission happens before dispatch, so a stalled network cannot grow the queue.
    func sendSystemAudio(_ packet: EncodedAudioPacket, generation: UInt64, revision: UInt32, token: UInt64) {
        audioAdmission.lock()
        guard audioPending < 4 else { audioAdmission.unlock(); return }
        audioPending += 1
        audioAdmission.unlock()
        queue.async {
            let release: @Sendable () -> Void = {
                self.audioAdmission.lock(); self.audioPending -= 1; self.audioAdmission.unlock()
            }
            guard self.audioEnabled, self.audioToken == token, self.controlReady, self.udpReady,
                  self.layoutReady, self.generation == generation, self.layoutRevision == revision,
                  let udp = self.activeUdpConn else { release(); return }
            self.audioSeq &+= 1
            let flags: MediaFlags = packet.isOpus ? [.opus] : []
            let media = MediaPacket(kind: .audioDown, flags: flags, layoutRev: revision,
                frameSeq: self.audioSeq, sliceIdx: 0, sliceCount: 1,
                timestampUs: packet.timestampUs, payload: packet.payload)
            udp.send(content: media.encode(), completion: .contentProcessed { _ in release() })
        }
    }

    /// The pipeline waits for completion before encoding another frame. Never put
    /// unframed media on the control stream, even while waiting for the UDP prime.
    func sendEncodedFrame(_ unit: CaptureEncodePipeline.EncodedUnit, completion: @escaping @Sendable (Bool) -> Void) {
        queue.async {
            guard self.controlReady, self.udpReady, let udp = self.activeUdpConn,
                  unit.generation == self.generation,
                  !self.needsKeyframe || unit.isKeyframe else { completion(true); return }
            var flags: MediaFlags = []
            if unit.isHEVC { flags.insert(.hevc) }
            if unit.isKeyframe { flags.insert(.keyframe) }
            if unit.isSettledStill { flags.insert(.settledStill) }
            let packets = KiriFec.sliceFrame(
                frameData: unit.annexB, flags: flags, layoutRev: unit.layoutRev,
                frameSeq: unit.frameSeq, timestampUs: unit.timestampUs,
                includeParity: true, slicePayload: KiriWire.foldVideoSlicePayload
            )
            guard !packets.isEmpty else {
                hostLog("[KiriHost] Video frame exceeds wire slice limit")
                completion(false)
                return
            }
            self.sendBurst(packets, from: 0, over: udp, generation: unit.generation, completion: completion)
        }
    }

    /// Step down UDP burst pacing during WAN/loss bursts so router queues never drop IDR tail slices.
    func notePacketLoss() {
        queue.async {
            self.lastPacingDropUs = CaptureEncodePipeline.monotonicMicros()
            if self.udpBurstSize > 8 {
                self.udpBurstSize = 8
                hostLog("[KiriHost] Adaptive UDP pacing stepped down to 8 pkts/burst")
            } else if self.udpBurstSize > 4 {
                self.udpBurstSize = 4
                hostLog("[KiriHost] Adaptive UDP pacing stepped down to 4 pkts/burst")
            }
        }
    }

    /// Proactive UDP burst pacing driven by receiver STREAM_FEEDBACK telemetry.
    func applyReceiverFeedback(rttMs: UInt16, lossPermille: UInt16) {
        queue.async {
            if lossPermille >= 40 {
                self.lastPacingDropUs = CaptureEncodePipeline.monotonicMicros()
                if self.udpBurstSize != 4 {
                    self.udpBurstSize = 4
                    hostLog("[KiriHost] Feedback UDP pacing stepped down to 4 pkts/burst (rtt=\(rttMs)ms loss=\(lossPermille)‰)")
                }
            } else if lossPermille >= 20 || rttMs >= 35 {
                self.lastPacingDropUs = CaptureEncodePipeline.monotonicMicros()
                if self.udpBurstSize != 8 {
                    self.udpBurstSize = 8
                    hostLog("[KiriHost] Feedback UDP pacing stepped down to 8 pkts/burst (rtt=\(rttMs)ms loss=\(lossPermille)‰)")
                }
            } else if lossPermille == 0 && rttMs > 0 && rttMs <= 15 {
                if self.udpBurstSize < 32 {
                    self.udpBurstSize = 32
                    hostLog("[KiriHost] Feedback UDP pacing raised to 32 pkts/burst (clean LAN rtt=\(rttMs)ms)")
                }
            }
        }
    }

    // Batched UDP pacing: 32 pkts/burst via udp.batch on LAN (0 sleep for P-frames!),
    // stepping down to 8 or 4 pkts/burst on WAN/loss.
    private final class Burst: @unchecked Sendable {
        var remaining = 0
        var failed = false
    }

    private func sendBurst(_ packets: [MediaPacket], from start: Int, over udp: NWConnection,
                           generation: UInt64, completion: @escaping @Sendable (Bool) -> Void) {
        guard activeUdpConn === udp, controlReady, udpReady, self.generation == generation else {
            completion(true)
            return
        }
        if start == 0, udpBurstSize < 32,
           CaptureEncodePipeline.monotonicMicros() &- lastPacingDropUs >= 10_000_000 {
            udpBurstSize = 32
        }
        let end = min(start + udpBurstSize, packets.count)
        let burst = Burst()
        burst.remaining = end - start
        udp.batch {
            for packet in packets[start..<end] {
                udp.send(content: packet.encode(), completion: .contentProcessed { error in
                    if let error, !burst.failed {
                        hostLog("[KiriHost] UDP send failed rev=\(packet.layoutRev) seq=\(packet.frameSeq): \(error)")
                        burst.failed = true
                    }
                    burst.remaining -= 1
                    guard burst.remaining == 0 else { return }
                    guard self.activeUdpConn === udp, self.generation == generation else {
                        completion(true)
                        return
                    }
                    if burst.failed {
                        self.needsKeyframe = true
                        completion(false)
                    } else if end == packets.count {
                        if self.needsKeyframe {
                            hostLog("[KiriHost] First UDP video sent rev=\(packet.layoutRev) seq=\(packet.frameSeq) packets=\(end)")
                            self.needsKeyframe = false
                        }
                        completion(true)
                    } else {
                        let paceUs = self.udpBurstSize >= 32 ? 500 : 1000
                        self.queue.asyncAfter(deadline: .now() + .microseconds(paceUs)) {
                            self.sendBurst(packets, from: end, over: udp, generation: generation, completion: completion)
                        }
                    }
                })
            }
        }
    }

    private func disconnect() {
        _ = inputEpoch.wrappingAdd(1, ordering: .releasing)
        disableSystemAudio()
        layoutRevision = 0
        layoutReady = false
        micSink.stop()
        activeUdpConn?.cancel()
        activeUdpConn = nil
        udpReady = false
        controlReady = false
        udpBurstSize = 8
        lastPacingDropUs = 0
        guard let control = activeControlConn else { return }
        activeControlConn = nil
        control.cancel()
        onClientDisconnected?()
    }

    private func acceptControl(_ conn: NWConnection) {
        guard allowed(conn) else { conn.cancel(); return }
        // A UDP prime can arrive before the first TCP listener callback.
        if activeControlConn != nil { disconnect() }
        activeControlConn = conn
        rxBuffer.removeAll(keepingCapacity: true)
        heartbeatLate = false
        lastHeartbeatAt = CaptureEncodePipeline.monotonicMicros()
        conn.stateUpdateHandler = { [weak self, weak conn] state in
            guard let self, let conn, self.activeControlConn === conn else { return }
            switch state {
            case .ready:
                self.controlReady = true
                self.micSink.start()
                self.onClientConnected?()
                if self.udpReady { self.onMediaReady?() }
            case .failed(let error):
                hostLog("[KiriHost] TCP failed: \(error)")
                self.disconnect()
            case .cancelled: self.disconnect()
            default: break
            }
        }
        conn.start(queue: queue)
        receiveLoop(conn)
    }

    private func acceptUdp(_ conn: NWConnection) {
        guard allowed(conn) else { conn.cancel(); return }
        micSink.reset()
        activeUdpConn?.cancel()
        activeUdpConn = conn
        udpReady = false
        needsKeyframe = true
        conn.stateUpdateHandler = { [weak self, weak conn] state in
            guard let self, let conn, self.activeUdpConn === conn else { return }
            switch state {
            case .ready:
                self.udpReady = true
                if self.controlReady { self.onMediaReady?() }
            case .failed(let error):
                hostLog("[KiriHost] UDP failed: \(error)")
                self.micSink.reset()
                self.activeUdpConn = nil
                self.udpReady = false
                conn.cancel()
            case .cancelled:
                self.micSink.reset()
                self.activeUdpConn = nil
                self.udpReady = false
            default: break
            }
        }
        conn.start(queue: queue)
        receiveUdpLoop(conn)
    }

    private func receiveLoop(_ conn: NWConnection) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self, self.activeControlConn === conn else { return }
            if let data, !data.isEmpty {
                guard data.count <= Self.maxControlBufferBytes - self.rxBuffer.count else {
                    hostLog("[KiriHost] Control buffer limit exceeded; disconnecting")
                    self.disconnect()
                    return
                }
                self.rxBuffer.append(data)
                while let frame = ControlFrame.decode(from: &self.rxBuffer) {
                    if frame.type == .heartbeatPing {
                        self.lastHeartbeatAt = CaptureEncodePipeline.monotonicMicros()
                        self.heartbeatLate = false
                        let pong = ControlFrame(
                            type: .heartbeatPong,
                            flags: AXIsProcessTrusted() ? 0 : 1,
                            layoutRev: frame.layoutRev,
                            seq: frame.seq,
                            payload: frame.payload
                        )
                        conn.send(content: pong.encode(), completion: .idempotent)
                    } else if self.heartbeatLate && (frame.type == .inputKey || frame.type == .inputPointer) {
                        continue
                    } else if frame.type == .systemAudioEnable {
                        guard self.controlReady, self.layoutReady, frame.layoutRev == self.layoutRevision,
                              frame.payload.count == 1, let value = frame.payload.first, value <= 1 else { continue }
                        self.audioToken &+= 1
                        self.audioEnabled = value == 1
                        self.onSystemAudioEnable?(self.audioEnabled, self.audioToken)
                    } else {
                        // Invalidate before a newer layout reaches the main actor;
                        // subsequent coalesced controls must not authorize the old one.
                        if frame.type == .resizeDisplay, frame.layoutRev > self.layoutRevision,
                           let request = ResizeRequest.decode(frame.payload),
                           (1...3840).contains(request.widthPx), (1...3840).contains(request.heightPx) {
                            self.layoutReady = false
                            self.disableSystemAudio()
                        }
                        self.onControlFrame?(frame)
                    }
                }
            }
            if isComplete || error != nil {
                if let error { hostLog("[KiriHost] Control receive failed: \(error)") }
                self.disconnect()
                return
            }
            self.receiveLoop(conn)
        }
    }

    private func receiveUdpLoop(_ conn: NWConnection) {
        conn.receiveMessage { [weak self] data, _, _, error in
            guard let self, self.activeUdpConn === conn else { return }
            if let error {
                hostLog("[KiriHost] UDP receive failed: \(error)")
                conn.cancel()
                return
            }
            if self.controlReady, self.udpReady, let data, !data.isEmpty,
               let packet = MediaPacket.decode(data), packet.kind == .audioUp, !packet.payload.isEmpty {
                self.micSink.receive(packet, now: DispatchTime.now().uptimeNanoseconds / 1_000)
            }
            self.receiveUdpLoop(conn)
        }
    }

    private func startHeartbeatWatchdog() {
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 0.5, repeating: 0.25)
        timer.setEventHandler { [weak self] in
            guard let self, self.activeControlConn != nil else { return }
            let now = CaptureEncodePipeline.monotonicMicros()
            guard now > self.lastHeartbeatAt else { return }
            let silence = now - self.lastHeartbeatAt
            // Release held input promptly, but tolerate a short scheduling stall.
            if silence > 500_000 && !self.heartbeatLate {
                self.heartbeatLate = true
                _ = self.inputEpoch.wrappingAdd(1, ordering: .releasing)
                self.onHeartbeatTimeout?()
            }
            if silence > 2_000_000 {
                hostLog("[KiriHost] Heartbeat timed out; disconnecting phone")
                self.disconnect()
            }
        }
        timer.resume()
        heartbeatWatchdog = timer
    }
}