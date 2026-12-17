import Foundation

precondition(ControlType.systemAudioEnable.rawValue == 0x70)
for value: UInt8 in [0, 1] {
    let frame = ControlFrame(type: .systemAudioEnable, layoutRev: 42, seq: 9, payload: Data([value]))
    var encoded = frame.encode()
    precondition(encoded[4] == 0x70 && encoded.count == 19)
    precondition(ControlFrame.decode(from: &encoded) == frame && encoded.isEmpty)
}
let audio = MediaPacket(kind: .audioDown, flags: [], layoutRev: 42, frameSeq: 7,
                        sliceIdx: 0, sliceCount: 1, timestampUs: 1234567,
                        payload: Data(repeating: 0x34, count: 960))
let wire = audio.encode()
precondition(wire.count == 984 && MediaPacket.decode(wire) == audio)
print("PASS: 0x70 control framing and 480-sample AUDIO_DOWN packet")