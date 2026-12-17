import Foundation
import KiriProtocol

/// Control and producer may wait; the audio callback only tries the lock.
final class MicAudioState: @unchecked Sendable {
    private let lock = NSLock()
    private var buffer = MicAudioBuffer()
    private var epoch: UInt64 = 0
    private var session = false
    private var setupRequested = false
    private var enabled = false
    private var live = LiveAudio()
    private var started = false
    private var local = [Float](repeating: 0, count: 8192)
    private var written = 0, consumed = 0

    func didStart(_ token: UInt64) {
        lock.lock(); defer { lock.unlock() }
        if epoch == token && session { started = true }
    }

    func ready(_ now: UInt64, holding: Bool = false) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return started && session && live.ready(now, holding: holding)
    }

    func failed(_ now: UInt64, since start: UInt64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard session else { return true }
        guard started, let rendered = live.rendered else { return now >= start + 2_000_000 }
        return now >= rendered + idleUs
    }

    func capture(_ samples: UnsafePointer<Float>, count: Int, now: UInt64) {
        guard lock.try() else { return }; defer { lock.unlock() }
        guard session && started && live.ready(now) else { consumed = written; return }
        for i in 0..<count { local[written % local.count] = samples[i]; written += 1 }
        consumed = max(consumed, written - local.count)
    }

    func arm() {
        lock.lock(); defer { lock.unlock() }
        epoch &+= 1; session = true; setupRequested = false; enabled = false; buffer.reset()
        live = LiveAudio(); started = false; consumed = written
    }

    func accept(_ packet: MediaPacket, now: UInt64) -> (accepted: Bool, setup: UInt64?) {
        lock.lock(); defer { lock.unlock() }
        guard session, buffer.accept(packet, now: now) else { return (false, nil) }
        live.accept(now)
        if !setupRequested { setupRequested = true; return (true, epoch) }
        return (true, nil)
    }

    func isCurrent(_ token: UInt64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return session && token == epoch
    }

    func enable(_ token: UInt64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard session, epoch == token else { return false }
        enabled = true
        return true
    }

    func invalidate(_ token: UInt64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard session, epoch == token else { return false }
        enabled = false; session = false; buffer.reset()
        return true
    }

    func stop() {
        lock.lock(); defer { lock.unlock() }
        epoch &+= 1; session = false; enabled = false; setupRequested = false; buffer.reset()
    }

    func discardPending() {
        lock.lock(); defer { lock.unlock() }
        buffer.discardPending()
        // A peer can disappear while device discovery is still in flight.
        // Require fresh data from the replacement peer before starting a unit.
        if !enabled { epoch &+= 1; setupRequested = false }
    }

    /// Output must already be zeroed. On contention or teardown, it stays silent.
    func render(count: Int, now: UInt64, left: UnsafeMutablePointer<Float>, right: UnsafeMutablePointer<Float>) {
        guard lock.try() else { return }
        defer { lock.unlock() }
        guard enabled, session else { return }
        buffer.expire(now: now)
        if count > 0 { live.rendered = now }
        if !started || !live.ready(now) { consumed = written }
        if written - consumed > count + 1024 { consumed = written - count }
        for i in 0..<count {
            var sample = buffer.nextSample()
            if consumed < written {
                let mic = local[consumed % local.count]; consumed += 1
                if mic.isFinite { sample = max(-1, min(1, sample * 0.7 + mic * 0.45)) }
            }
            left[i] = sample; right[i] = sample
        }
    }

    #if MIC_AUDIO_TESTS
    func withExclusiveAccess(_ body: () -> Void) {
        lock.lock(); defer { lock.unlock() }; body()
    }
    #endif
}
