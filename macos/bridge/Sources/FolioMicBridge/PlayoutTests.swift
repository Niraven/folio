import Foundation
import KiriProtocol

func playoutTests() {
    func packet(_ seq: Int, at time: UInt64, byte: UInt8? = nil) -> MediaPacket {
        MediaPacket(kind: .audioUp, flags: [], layoutRev: 0, frameSeq: UInt32(seq),
                    sliceIdx: 0, sliceCount: 1, timestampUs: time,
                    payload: Data(repeating: byte ?? UInt8(32 + seq), count: 640))
    }
    let state = MicAudioState()
    func render(_ count: Int, at now: UInt64) -> [Float] {
        var left = [Float](repeating: 0, count: count), right = left
        left.withUnsafeMutableBufferPointer { l in
            right.withUnsafeMutableBufferPointer { r in
                state.render(count: count, now: now, left: l.baseAddress!, right: r.baseAddress!)
            }
        }
        precondition(left == right)
        return left
    }
    state.arm()
    let token = state.accept(packet(0, at: 0), now: 0).setup!
    precondition(state.enable(token))
    state.didStart(token)
    // Three consecutive frames are held 51, 31 and 11 ms and arrive together.
    // Offset callbacks from the 20 ms packet cadence as on a real output unit.
    for ms in stride(from: 5, through: 195, by: 5) {
        let now = UInt64(ms * 1_000)
        if ms % 20 == 0 && !(80...120).contains(ms) {
            precondition(state.accept(packet(ms / 20, at: now), now: now).accepted)
        }
        if ms == 135 {
            for i in 4...6 {
                precondition(state.accept(packet(i, at: UInt64(i * 20_000)), now: 131_000).accepted)
            }
        }
        let samples = render(240, at: now)
        if ms >= 60 {
            precondition(samples.allSatisfy { $0 > 0 }, "dropout at \(ms) ms")
            let expected = Float((32 + (ms - 60) / 20) * 257) / 32768
            precondition(samples[0] == expected, "wrong packet at \(ms) ms")
        } else {
            precondition(samples.allSatisfy { $0 == 0 }, "played before filling")
        }
    }
    state.stop()
    precondition(render(240, at: 196_000).allSatisfy { $0 == 0 }, "audio leaked after stop")

    state.arm()
    let next = state.accept(packet(0, at: 0), now: 0).setup!
    precondition(state.enable(next))
    for i in 1...3 {
        let now = UInt64(i * 20_000)
        precondition(state.accept(packet(i, at: now), now: now).accepted)
    }
    precondition(render(240, at: 60_000).allSatisfy { $0 == 0 }, "played before device start")
    state.didStart(next)
    precondition(render(3_840, at: 61_000).allSatisfy { $0 > 0 }, "lost buffered onset or clipped packet tail")
    precondition(render(240, at: 141_000).allSatisfy { $0 == 0 }, "underrun should render silence")
    precondition(state.accept(packet(8, at: 160_000), now: 160_000).accepted)
    precondition(render(240, at: 161_000).allSatisfy { $0 == 0 }, "played one packet instead of refilling")
    for i in 9...11 {
        let now = UInt64(i * 20_000)
        precondition(state.accept(packet(i, at: now), now: now).accepted)
    }
    precondition(render(240, at: 221_000).allSatisfy { $0 > 0 }, "did not resume after refill")
    // The receiver may drain a burst containing the last pre-mute packet and
    // the first post-mute packet together: sender time still reveals the gap.
    for i in 12...15 {
        precondition(state.accept(packet(i, at: UInt64(i * 20_000)), now: 400_000).accepted)
    }
    precondition(state.accept(packet(16, at: 470_000, byte: 0), now: 470_000).accepted)
    precondition(render(240, at: 471_000).allSatisfy { $0 == 0 }, "played queued pre-mute audio")
    state.stop()
}
