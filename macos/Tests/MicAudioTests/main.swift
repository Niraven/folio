import Foundation
import KiriProtocol
import AudioToolbox

func hostLog(_ message: String) {}

func packet(_ seq: UInt32, _ timestamp: UInt64, _ payload: Data = Data(repeating: 0, count: 640)) -> MediaPacket {
    MediaPacket(kind: .audioUp, flags: [], layoutRev: 0, frameSeq: seq,
                sliceIdx: 0, sliceCount: 1, timestampUs: timestamp, payload: payload)
}
func check(_ condition: @autoclosure () -> Bool, _ message: String) {
    if !condition() { fatalError(message) }
}
func rendered(_ state: MicAudioState, _ count: Int, now: UInt64) -> [Float] {
    var left = [Float](repeating: 0, count: count)
    var right = [Float](repeating: 0, count: count)
    left.withUnsafeMutableBufferPointer { l in right.withUnsafeMutableBufferPointer { r in
        state.render(count: count, now: now, left: l.baseAddress!, right: r.baseAddress!)
    }}
    check(left == right, "stereo output")
    return left
}
// A byte fixture matching folio-next's Kotlin ByteBuffer big-endian header and 48-bit timestamp.
var fixture = Data([0x4b, 0x49, 0x52, 0x49, 0x04, 0x00,
                    0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1,
                    0x01, 0x02, 0x03, 0x04, 0x05, 0x06])
fixture.append(Data(repeating: 0, count: 640))
let wire = MediaPacket.decode(fixture)!
check(wire.kind == .audioUp && wire.flags.rawValue == 0 && wire.layoutRev == 0 && wire.frameSeq == 1 && wire.sliceIdx == 0 && wire.sliceCount == 1 && wire.timestampUs == 0x010203040506 && wire.encode() == fixture, "folio-next wire fixture")
var q = MicAudioBuffer()
check(!q.accept(packet(0, 0, Data()), now: 1), "prime rejected")
check(!q.accept(packet(1, 1, Data(repeating: 0, count: 639)), now: 1), "short frame rejected")
var malformed = packet(1, 1); malformed.sliceCount = 2
check(!q.accept(malformed, now: 1), "slice count rejected")
malformed = packet(1, 1); malformed.flags = MediaFlags(rawValue: 1)
check(!q.accept(malformed, now: 1), "flags rejected")
var pcm = Data(repeating: 0, count: 640)
// A rising ramp, with values representable exactly as PCM16.
for i in 0..<320 {
    let bits = UInt16(i * 64)
    pcm[i * 2] = UInt8(bits & 255); pcm[i * 2 + 1] = UInt8(bits >> 8)
}
check(q.accept(packet(1, 1_000_000, pcm), now: 10_000_000), "valid frame accepted")
check(!q.accept(packet(1, 1_020_000), now: 10_020_000), "duplicate rejected")
check(!q.accept(packet(2, 1_000_000), now: 10_020_000), "old timestamp rejected")
check(q.nextSample() == 0, "first sample")
check(abs(q.nextSample() - Float(64) / 32768 / 3) < 0.000001, "linear interpolation")
q.expire(now: 10_200_001); check(q.nextSample() == 0, "timeout silence")
check(!q.accept(packet(2, 1_020_000), now: 10_400_000), "stale packet rejected")
q.reset()
for i in 0..<8 {
    check(q.accept(packet(UInt32(i), UInt64(1_000_000 + i * 20_000)), now: UInt64(2_000_000 + i * 20_000)), "queue input")
}
check(q.count == 1280, "bounded queue")
q.discardPending()
check(q.count == 0 && !q.accept(packet(7, 1_160_000), now: 2_160_000), "peer replacement retains replay history")
q.reset()
check(q.accept(packet(UInt32.max, (1 << 48) - 10), now: 1_000_000), "wrap first")
check(q.accept(packet(0, 0), now: 1_000_010), "sequence and timestamp wrap")

let a = MicAudioState(), b = MicAudioState()
a.arm(); b.arm()
check(a.accept(packet(0, 0, Data()), now: 1) == nil, "prime does not request startup")
let pending = a.accept(packet(1, 980_000, pcm), now: 1_980_000)!
a.discardPending()
check(!a.enable(pending), "peer replacement cancels pending setup")
let tokenA = a.accept(packet(2, 1_000_000, pcm), now: 2_000_000)!
let tokenB = b.accept(packet(1, 1_000_000, pcm), now: 2_000_000)!
check(rendered(a, 4, now: 2_000_000) == [0,0,0,0], "not enabled until setup")
check(a.enable(tokenA) && b.enable(tokenB), "enable current sessions")
let split = rendered(a, 1, now: 2_000_000) + rendered(a, 5, now: 2_000_000) + rendered(a, 7, now: 2_000_000) + rendered(a, 2, now: 2_000_000)
let whole = rendered(b, 15, now: 2_000_000)
check(split == whole, "phase continuity across nonmultiple callback sizes")
check(split[1] > split[0] && split[2] > split[1], "interpolation is not repetition")
a.withExclusiveAccess { check(rendered(a, 8, now: 2_000_000) == [Float](repeating: 0, count: 8), "contention is nonblocking silence") }
a.stop()
check(rendered(a, 8, now: 2_000_000) == [Float](repeating: 0, count: 8), "stop is silent")
check(!a.enable(tokenA), "old setup cannot enable after stop")
check(rendered(b, 8, now: 2_200_001) == [Float](repeating: 0, count: 8), "timeout is silent")
// Exercise the real CoreAudio callback wrapper without creating an AudioUnit.
let bytes = MemoryLayout<AudioBufferList>.size + MemoryLayout<AudioBuffer>.size
let raw = UnsafeMutableRawPointer.allocate(byteCount: bytes, alignment: MemoryLayout<AudioBufferList>.alignment)
defer { raw.deallocate() }
let abl = raw.assumingMemoryBound(to: AudioBufferList.self)
abl.pointee.mNumberBuffers = 2
var left = [Float](repeating: 1, count: 7), right = [Float](repeating: 1, count: 7)
left.withUnsafeMutableBufferPointer { l in right.withUnsafeMutableBufferPointer { r in
    let list = UnsafeMutableAudioBufferListPointer(abl)
    list[0] = AudioBuffer(mNumberChannels: 1, mDataByteSize: 28, mData: l.baseAddress)
    list[1] = AudioBuffer(mNumberChannels: 1, mDataByteSize: 28, mData: r.baseAddress)
    MicLoopbackSink.render(state: a, count: 7, data: abl)
}}
check(left == [Float](repeating: 0, count: 7) && right == left, "real callback clears both channels after stop")
print("Mic audio offline tests passed")