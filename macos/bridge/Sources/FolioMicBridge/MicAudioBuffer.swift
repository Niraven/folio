import Foundation
import KiriProtocol

/// Single externally synchronized owner. Fixed storage; render does not allocate.
struct MicAudioBuffer {
    private static let packetSamples = 320 // 20 ms at 16 kHz
    private static let prefill = packetSamples * 4
    private static let capacity = packetSamples * 6
    private static let expiryUs: UInt64 = 120_000
    private static let timestampMask: UInt64 = (1 << 48) - 1
    private var ring = [Float](repeating: 0, count: capacity)
    private var head = 0
    private(set) var count = 0
    private var phase = 0 // thirds of a 16 kHz sample
    private var playing = false
    private var lastSequence: UInt32?
    private var lastTimestamp: UInt64?
    private var lastArrival: UInt64?
    private var baselineSender: UInt64?
    private var baselineArrival: UInt64?

    mutating func reset() {
        discardPending()
        lastSequence = nil; lastTimestamp = nil; lastArrival = nil
        baselineSender = nil; baselineArrival = nil
    }

    mutating func discardPending() { head = 0; count = 0; phase = 0; playing = false }

    mutating func expire(now: UInt64) {
        if let lastArrival, now >= lastArrival, now - lastArrival > Self.expiryUs { discardPending() }
    }

    mutating func accept(_ packet: MediaPacket, now: UInt64) -> Bool {
        guard packet.kind == .audioUp, packet.flags.rawValue == 0,
              packet.layoutRev == 0, packet.sliceIdx == 0, packet.sliceCount == 1,
              packet.payload.count == 640, packet.timestampUs <= Self.timestampMask else { return false }
        if let previous = lastSequence {
            let delta = packet.frameSeq &- previous
            guard delta != 0, delta < 0x8000_0000 else { return false }
        }
        var senderGap = false
        if let previous = lastTimestamp {
            let delta = (packet.timestampUs &- previous) & Self.timestampMask
            guard delta != 0, delta < (1 << 47) else { return false }
            senderGap = delta > Self.expiryUs
        }
        if let start = baselineSender, let arrival = baselineArrival, now >= arrival {
            let sender = (packet.timestampUs &- start) & Self.timestampMask
            guard sender < (1 << 47) else { return false }
            let local = now - arrival
            if local > sender && local - sender > 250_000 { return false }
        }
        expire(now: now)
        // A burst can hide a mute/capture gap in receiver time, but not sender time.
        if senderGap { discardPending() }
        if baselineSender == nil { baselineSender = packet.timestampUs; baselineArrival = now }
        lastSequence = packet.frameSeq; lastTimestamp = packet.timestampUs; lastArrival = now
        // Drop whole oldest samples on overflow, reset interpolation at discontinuity.
        if count + Self.packetSamples > Self.capacity {
            let drop = count + Self.packetSamples - Self.capacity
            head = (head + drop) % Self.capacity; count -= drop; phase = 0
        }
        packet.payload.withUnsafeBytes { raw in
            let bytes = raw.bindMemory(to: UInt8.self)
            for i in stride(from: 0, to: 640, by: 2) {
                let bits = UInt16(bytes[i]) | UInt16(bytes[i + 1]) << 8
                ring[(head + count) % Self.capacity] = Float(Int16(bitPattern: bits)) / 32768
                count += 1
            }
        }
        return true
    }

    /// Prefill after startup or starvation instead of playing each late packet alone.
    mutating func nextSample() -> Float {
        if !playing {
            guard count >= Self.prefill else { return 0 }
            playing = true
        }
        let a = ring[head], b = count > 1 ? ring[(head + 1) % Self.capacity] : a
        let value = a + (b - a) * (Float(phase) / 3)
        phase += 1
        if phase == 3 {
            phase = 0; head = (head + 1) % Self.capacity; count -= 1
            if count == 0 { playing = false }
        }
        return value
    }
}
