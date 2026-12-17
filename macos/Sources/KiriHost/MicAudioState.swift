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

    func arm() {
        lock.lock(); defer { lock.unlock() }
        epoch &+= 1; session = true; setupRequested = false; enabled = false; buffer.reset()
    }

    func accept(_ packet: MediaPacket, now: UInt64) -> UInt64? {
        lock.lock(); defer { lock.unlock() }
        guard session, buffer.accept(packet, now: now) else { return nil }
        if !setupRequested { setupRequested = true; return epoch }
        return nil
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
        for i in 0..<count {
            let sample = buffer.nextSample()
            left[i] = sample; right[i] = sample
        }
    }

    #if MIC_AUDIO_TESTS
    func withExclusiveAccess(_ body: () -> Void) {
        lock.lock(); defer { lock.unlock() }; body()
    }
    #endif
}