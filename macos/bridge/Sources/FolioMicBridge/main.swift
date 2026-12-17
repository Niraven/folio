import Foundation
import Darwin
import KiriProtocol
import AVFoundation

func hostLog(_ text: String) { print(text); fflush(stdout) }
let idleUs: UInt64 = 500_000
func nowUs() -> UInt64 { DispatchTime.now().uptimeNanoseconds / 1_000 }

// Only exact local port, peer address, and ESTABLISHED are accepted. A changed
// peer port denotes a new session; ambiguous concurrent sessions fail closed.
func sessionID(_ text: String) -> String? {
    var peers = Set<String>()
    for line in text.split(separator: "\n") {
        let f = line.split(whereSeparator: { $0 == " " || $0 == "\t" })
        guard f.count >= 6, f[0] == "tcp4", f[3].hasSuffix(".7710"), f[5] == "ESTABLISHED" else { continue }
        let local = String(f[3].dropLast(5))
        var ip = in_addr()
        // Only bind the local endpoint of the phone session in 100.64.0.0/10.
        guard inet_pton(AF_INET, local, &ip) == 1,
              ip.s_addr.bigEndian & 0xffc00000 == 0x64400000 else { continue }
        let peer = String(f[4]); let prefix = peerIP + "."
        guard peer.hasPrefix(prefix), let port = UInt16(peer.dropFirst(prefix.count)), port > 0 else { continue }
        peers.insert(local + ":" + peer)
    }
    return peers.count == 1 ? peers.first : nil
}
func establishedSession() -> String? {
    let process = Process(); process.executableURL = URL(fileURLWithPath: "/usr/sbin/netstat")
    process.arguments = ["-an", "-p", "tcp"]
    let pipe = Pipe(); process.standardOutput = pipe; process.standardError = FileHandle.nullDevice
    defer { try? pipe.fileHandleForReading.close() }
    do { try process.run() } catch { try? pipe.fileHandleForWriting.close(); return nil }
    let output = pipe.fileHandleForReading.readDataToEndOfFile(); process.waitUntilExit()
    guard process.terminationStatus == 0, let text = String(data: output, encoding: .utf8) else { return nil }
    return sessionID(text)
}
func valid(_ p: MediaPacket) -> Bool {
    p.kind == .audioUp && p.flags.rawValue == 0 && p.layoutRev == 0 && p.sliceIdx == 0 && p.sliceCount == 1 && p.payload.count == 640
}
struct Metrics {
    var frames = 0, nonzero = 0, peak = 0
    mutating func add(_ payload: Data) {
        frames += 1
        payload.withUnsafeBytes { raw in
            let b = raw.bindMemory(to: UInt8.self)
            for i in stride(from: 0, to: b.count, by: 2) {
                let value = Int(Int16(bitPattern: UInt16(b[i]) | UInt16(b[i+1]) << 8))
                if value != 0 { nonzero += 1 }; peak = max(peak, abs(value))
            }
        }
    }
    func report() { if frames > 0 { hostLog("[FolioMicBridge] frames=\(frames) nonzero_samples=\(nonzero) peak_abs=\(peak)") } }
}
func socketOpen(_ localIP: String) -> Int32 {
    let fd = socket(AF_INET, SOCK_DGRAM, 0); guard fd >= 0 else { return -1 }
    var address = sockaddr_in(); address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size); address.sin_family = sa_family_t(AF_INET); address.sin_port = UInt16(7714).bigEndian
    guard inet_pton(AF_INET, localIP, &address.sin_addr) == 1 else { close(fd); return -1 }
    let result = withUnsafePointer(to: &address) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
    guard result == 0, fcntl(fd, F_SETFL, O_NONBLOCK) == 0 else { close(fd); return -1 }
    return fd
}
// Confirm only the audio path, never the state of a receiving application.
// A receipt goes back to the source of a validated packet, not a configured port.
func routeReceipt(_ packet: MediaPacket) -> [UInt8] {
    var words = (UInt32(0x464d4131).bigEndian, packet.frameSeq.bigEndian,
                 UInt32(truncatingIfNeeded: packet.timestampUs).bigEndian)
    return withUnsafeBytes(of: &words) { Array($0) }
}

func selfTest() {
    let probe = MediaPacket(kind: .audioUp, flags: [], layoutRev: 0, frameSeq: 0x0180ff04,
                            sliceIdx: 0, sliceCount: 1, timestampUs: 0x123456789abc, payload: Data())
    precondition(routeReceipt(probe) == [70,77,65,49,1,128,255,4,0x56,0x78,0x9a,0xbc])
    routeTests()
    sessionPollTests()
    playoutTests()
    let yes = "tcp4 0 0 \(peerIP).7710 \(peerIP).12345 ESTABLISHED"
    precondition(sessionID(yes) == "\(peerIP):\(peerIP).12345")
    precondition(sessionID(yes.replacingOccurrences(of: "ESTABLISHED", with: "CLOSE_WAIT")) == nil)
    precondition(sessionID(yes.replacingOccurrences(of: "\(peerIP).12345", with: "other.12345")) == nil)
    precondition(sessionID(yes + "\n" + yes.replacingOccurrences(of: "12345", with: "12346")) == nil)
    var bytes = Data(repeating: 0, count: 640); bytes[0] = 0xff; bytes[1] = 0x7f
    let p = MediaPacket(kind: .audioUp, flags: [], layoutRev: 0, frameSeq: 1, sliceIdx: 0, sliceCount: 1, timestampUs: 100, payload: bytes)
    guard let decoded = MediaPacket.decode(p.encode()) else { fatalError("decode") }
    precondition(valid(decoded)); var metrics = Metrics(); metrics.add(decoded.payload)
    precondition(metrics.frames == 1 && metrics.nonzero == 1 && metrics.peak == 32767)
    var buffer = MicAudioBuffer(); precondition(buffer.accept(decoded, now: 100)); precondition(!buffer.accept(decoded, now: 101))
    precondition(buffer.nextSample() == 0)
    for i in 1...3 {
        var next = decoded; next.frameSeq += UInt32(i); next.timestampUs += UInt64(i * 20_000)
        precondition(buffer.accept(next, now: next.timestampUs))
    }
    precondition(buffer.nextSample() > 0); buffer.expire(now: 200_101); precondition(buffer.nextSample() == 0)
    let state = MicAudioState(); state.arm(); let token = state.accept(decoded, now: 100).setup!; precondition(state.enable(token))
    var left: Float = 0, right: Float = 0
    state.render(count: 1, now: 101, left: &left, right: &right); precondition(left == 0 && right == 0)
    state.stop(); precondition(!state.isCurrent(token)); left = 0; right = 0
    state.render(count: 1, now: 102, left: &left, right: &right); precondition(left == 0 && right == 0)
    state.arm(); let restarted = state.accept(decoded, now: 100).setup!
    precondition(state.enable(restarted))
    for i in 1...4 {
        var next = decoded; next.frameSeq += UInt32(i); next.timestampUs += UInt64(i * 20_000)
        precondition(state.accept(next, now: next.timestampUs).accepted)
    }
    state.render(count: 1, now: 80_100, left: &left, right: &right)
    precondition(!state.ready(80_100))
    state.didStart(restarted)
    state.render(count: 1, now: 80_100, left: &left, right: &right)
    var mono: Float = 1
    state.capture(&mono, count: 1, now: 80_101)
    state.render(count: 1, now: 80_102, left: &left, right: &right)
    precondition(left > 0.9 && left <= 1 && left == right)
    state.capture(&mono, count: 1, now: 80_103)
    state.render(count: 1, now: 230_100, left: &left, right: &right)
    precondition(left == 0 && right == 0)
    precondition(!state.ready(230_100) && state.ready(230_100, holding: true))
    state.stop(); state.arm()
    precondition(!state.failed(1_999_999, since: 0) && state.failed(2_000_000, since: 0))
    for i in 0...35 {
        var silent = decoded; silent.payload = Data(repeating: 0, count: 640)
        silent.frameSeq += UInt32(i); silent.timestampUs += UInt64(i * 20_000)
        let result = state.accept(silent, now: silent.timestampUs)
        precondition(result.accepted)
        if let token = result.setup { precondition(state.enable(token)); state.didStart(token) }
        state.render(count: 1, now: silent.timestampUs, left: &left, right: &right)
        precondition(left == 0 && right == 0 && state.ready(silent.timestampUs) == (i >= 4))
    }
    precondition(!state.failed(1_200_099, since: 0) && state.failed(1_200_100, since: 0))
    var bad = decoded; bad.flags = [.hevc]; precondition(!valid(bad)); bad = decoded; bad.payload.removeLast(); precondition(!valid(bad))
    precondition(MediaPacket.decode(Data([1,2,3])) == nil)
    hostLog("self-test PASS: TCP gate and poll lease, burst playout and refill, codec, metrics, malformed packets, replay, expiry, stop/rearm, sink gating, route receipt, mix, mute, input ownership and recovery; no network or audio devices opened")
}
if CommandLine.arguments.dropFirst() == ["--self-test"] { selfTest(); exit(0) }
if CommandLine.arguments.dropFirst() == ["--request-microphone"], Bundle.main.bundleIdentifier == "dev.folio.micbridge" {
    AVCaptureDevice.requestAccess(for: .audio) { allowed in exit(allowed ? 0 : 1) }
    dispatchMain()
}
if CommandLine.arguments.dropFirst() == ["--recover-on-eof"] {
    signal(SIGINT, SIG_IGN); signal(SIGHUP, SIG_IGN)
    _ = FileHandle.standardInput.readDataToEndOfFile()
    usleep(100_000)
    var recovery = try openRoute(); recovery.update(false); exit(0)
}
if CommandLine.arguments.count != 1 { fputs("usage: FolioMicBridge [--self-test | --request-microphone (bundle only)]\n", stderr); exit(2) }

var route = try openRoute()
route.update(false)
let helper = try watchdog()
var nextRoute: UInt64 = 0, nextReceipt: UInt64 = 0
var armedAt: UInt64 = 0, retryAt: UInt64 = 0

let sink = MicLoopbackSink()
let sessionPoll = SessionPoll(read: { autoreleasepool { establishedSession() } })
var fd: Int32 = -1, session: String? = nil, armed = false
var lastFrame: UInt64 = 0, bindAt: UInt64 = 0, metrics = Metrics()
func stopAudio(recovering: Bool = false) {
    nextReceipt = 0
    if armed { sink.stop() }
    route.update(false)
    if !recovering { route.suppressed = false; route.baseline = nil; retryAt = 0 }
    if armed { armed = false; metrics.report(); metrics = Metrics() }
}
func closeSession() { stopAudio(); if fd >= 0 { close(fd); fd = -1 }; session = nil }
hostLog("[FolioMicBridge] waiting for established Folio TCP session")
while true {
    let now = nowUs()
    let found = sessionPoll.current(at: now)
    if found != session { closeSession(); session = found }
    if let session, fd < 0, now >= bindAt {
        fd = socketOpen(String(session.prefix { $0 != ":" }))
        if fd < 0 { hostLog("[FolioMicBridge] UDP bind failed; retrying"); bindAt = now + 500_000 }
    }
    if armed && nowUs() - lastFrame >= idleUs { stopAudio() }
    if nowUs() >= nextRoute {
        let tick = nowUs()
        if armed && sink.failed(tick, since: armedAt) {
            stopAudio(recovering: true); retryAt = tick + 1_000_000
        }
        let active = armed && sink.ready(tick, holding: route.previous != nil) && helper.isRunning
        if active || route.previous != nil { route.update(active) }
        if armed { sink.mix(active && !route.suppressed && Hardware.current() == folioUID) }
        nextRoute = nowUs() + (armed ? 100_000 : 500_000)
    }
    guard fd >= 0, session != nil else { usleep(20_000); continue }
    var bytes = [UInt8](repeating: 0, count: 665); var sender = sockaddr_in(); var len = socklen_t(MemoryLayout<sockaddr_in>.size)
    let count = withUnsafeMutablePointer(to: &sender) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &bytes, bytes.count, 0, $0, &len) } }
    if count < 0 {
        if errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR { closeSession(); bindAt = now + 500_000 }
        usleep(2_000); continue
    }
    var peer = in_addr(); _ = inet_pton(AF_INET, peerIP, &peer)
    guard sender.sin_family == sa_family_t(AF_INET), sender.sin_addr.s_addr == peer.s_addr, count == 664,
          let packet = MediaPacket.decode(Data(bytes.prefix(Int(count)))), valid(packet) else { continue }
    if !armed {
        guard nowUs() >= retryAt else { continue }
        if route.baseline == nil { route.baseline = Hardware.current() }
        sink.start(); armed = true; armedAt = nowUs(); nextRoute = 0
    }
    let arrival = nowUs()
    guard sink.receive(packet, now: arrival) else { continue }
    lastFrame = arrival
    metrics.add(packet.payload)
    // Use the strict gate, not the longer hold used to smooth OS route changes.
    guard arrival >= nextReceipt, sink.ready(arrival, holding: false), helper.isRunning,
          route.previous != nil, !route.suppressed else { continue }
    nextReceipt = arrival + 95_000
    guard Hardware.current() == folioUID else { continue }
    let reply = routeReceipt(packet)
    reply.withUnsafeBytes { data in
        withUnsafePointer(to: &sender) { addr in
            addr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                _ = sendto(fd, data.baseAddress, data.count, 0, $0, len)
            }
        }
    }
}
