import XCTest
import CryptoKit
@testable import KiriProtocol

final class KiriProtocolTests: XCTestCase {
    func testResizeMirrorWireAndLegacy() {
        let legacy = Data([0x07, 0x30, 0x06, 0x94, 0, 200, 60, 0])
        let extended = ResizeRequest.decode(legacy)!
        XCTAssertFalse(extended.mirror)
        var mirror = legacy
        mirror.append(1)
        let mirrored = ResizeRequest.decode(mirror)!
        XCTAssertTrue(mirrored.mirror)
        XCTAssertNotEqual(extended, mirrored)
        XCTAssertEqual(mirrored.encode(), mirror)
        mirror[8] = 0
        XCTAssertFalse(ResizeRequest.decode(mirror)!.mirror)
        mirror[8] = 2
        XCTAssertFalse(ResizeRequest.decode(mirror)!.mirror)
    }

    func testControlFrameRoundTripAndStreamResync() {
        let req = ResizeRequest(widthPx: 1840, heightPx: 1684, scaleX100: 250, fps: 120, posture: .flexLaptop)
        let frame = ControlFrame(type: .resizeDisplay, flags: 1, layoutRev: 7, seq: 42, payload: req.encode())

        // Prepend 3 garbage bytes to test stream resync
        var stream = Data([0xDE, 0xAD, 0xBE])
        stream.append(frame.encode())

        var decoded: ControlFrame?
        while !stream.isEmpty && decoded == nil {
            decoded = ControlFrame.decode(from: &stream)
        }
        XCTAssertEqual(decoded, frame)
        XCTAssertEqual(ResizeRequest.decode(decoded!.payload), req)
    }

    func testFecSinglePacketLossRecovery() {
        // Simulate a 9.5 KB HEVC frame (7 UDP slices + 1 XOR parity slice)
        let original = Data((0..<9500).map { UInt8(($0 &* 31 + 17) & 0xFF) })
        let packets = KiriFec.sliceFrame(
            frameData: original,
            flags: [.hevc, .keyframe],
            layoutRev: 3,
            frameSeq: 99,
            timestampUs: 123_456_789,
            includeParity: true
        )
        XCTAssertEqual(packets.count, 8) // 7 data + 1 parity

        // Verify recovery when ANY single slice (including the short final slice!) is dropped
        for dropIdx in 0..<7 {
            var slices: [UInt16: Data] = [:]
            var parity: Data?
            for pkt in packets {
                let decoded = MediaPacket.decode(pkt.encode())!
                if decoded.kind == .videoFecParity {
                    parity = decoded.payload
                } else if Int(decoded.sliceIdx) != dropIdx {
                    slices[decoded.sliceIdx] = decoded.payload
                }
            }
            let recovered = KiriFec.reassemble(slices: slices, parity: parity, sliceCount: 7)
            XCTAssertEqual(recovered, original, "Failed to recover dropped slice \(dropIdx)")
        }
    }

    func testE2ESessionCipherLatencyAndIntegrity() throws {
        let hostPriv = Curve25519.KeyAgreement.PrivateKey()
        let foldPriv = Curve25519.KeyAgreement.PrivateKey()
        let salt = Data("kiri-pairing-salt".utf8)

        let hostCipher = KiriSessionCipher(sharedSecret: try hostPriv.sharedSecretFromKeyAgreement(with: foldPriv.publicKey), salt: salt)
        let foldCipher = KiriSessionCipher(sharedSecret: try foldPriv.sharedSecretFromKeyAgreement(with: hostPriv.publicKey), salt: salt)

        let sample = Data(repeating: 0xAB, count: 1360)
        let start = DispatchTime.now().uptimeNanoseconds
        for _ in 0..<1000 {
            let ct = try hostCipher.seal(sample)
            let pt = try foldCipher.open(ct)
            XCTAssertEqual(pt.count, sample.count)
        }
        let elapsedMs = Double(DispatchTime.now().uptimeNanoseconds - start) / 1_000_000.0
        // 1000 seal+open cycles of 1360B MTU packets must take well under 100ms on Apple Silicon
        XCTAssertLessThan(elapsedMs, 100.0, "ChaCha20-Poly1305 1000-packet roundtrip took \(elapsedMs)ms")
        print(String(format: "[KiriBench] 1000x ChaCha20-Poly1305 seal+open (1360B): %.2f ms (%.3f ms/pkt)", elapsedMs, elapsedMs / 1000.0))
    }
}