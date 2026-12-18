import Foundation
import CryptoKit

/// Bit-exact Kiri v1 binary wire protocol shared between macOS Swift Host and Android Kotlin Client.
/// Designed for zero-allocation hot-path framing, revision-locked foldable geometry, and single-packet XOR FEC recovery.
public enum KiriWire {
    public static let magic: UInt32 = 0x4B495249 // "KIRI"
    public static let controlPort: UInt16 = 7710
    public static let mediaPort: UInt16 = 7713
    public static let bonjourType = "_kiri._tcp"
    public static let maxUdpSlicePayload = 1360
    // Fold video only. 1152 + 4 (FEC length) + 24 (Kiri) + 48 (IPv6/UDP) = 1228.
    public static let foldVideoSlicePayload = 1152
    public static let controlHeaderSize = 18
    public static let mediaHeaderSize = 24
}

public enum ControlType: UInt8, Sendable {
    case hello = 0x01
    case pairAck = 0x02
    case resizeDisplay = 0x10
    case inputPointer = 0x11
    case inputKey = 0x12
    case releaseAllInput = 0x13
    case windowListReq = 0x20
    case windowListResp = 0x21
    case bringWindow = 0x22
    case heartbeatPing = 0x30
    case heartbeatPong = 0x31
    case requestIdr = 0x32
    case agentState = 0x40
    case agentPause = 0x41
    case agentStop = 0x42
    case agentStopAck = 0x43
    case clipboardSync = 0x50
    case systemAudioEnable = 0x70
}

public enum MediaKind: UInt8, Sendable {
    case videoSlice = 0x01
    case videoFecParity = 0x02
    case audioDown = 0x03
    case audioUp = 0x04
}

public struct MediaFlags: OptionSet, Sendable {
    public let rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }
    public static let hevc         = MediaFlags(rawValue: 1 << 0)
    public static let keyframe     = MediaFlags(rawValue: 1 << 1)
    public static let settledStill = MediaFlags(rawValue: 1 << 2)
}

public enum FoldPosture: UInt8, Sendable {
    case cover = 0
    case unfolded = 1
    case flexLaptop = 2
    case splitScreen = 3
    case externalMonitor = 4
}

public enum PointerKind: UInt8, Sendable {
    case moveAbsolute = 0
    case leftDown = 1
    case leftUp = 2
    case rightDown = 3
    case rightUp = 4
    case scroll = 5
    case pinch = 6
    case moveRelative = 7
}

public struct ControlFrame: Sendable, Equatable {
    public var type: ControlType
    public var flags: UInt8
    public var layoutRev: UInt32
    public var seq: UInt32
    public var payload: Data

    public init(type: ControlType, flags: UInt8 = 0, layoutRev: UInt32 = 0, seq: UInt32 = 0, payload: Data = Data()) {
        self.type = type
        self.flags = flags
        self.layoutRev = layoutRev
        self.seq = seq
        self.payload = payload
    }

    public func encode() -> Data {
        var out = Data(capacity: KiriWire.controlHeaderSize + payload.count)
        out.appendBigEndian(KiriWire.magic)
        out.append(type.rawValue)
        out.append(flags)
        out.appendBigEndian(layoutRev)
        out.appendBigEndian(seq)
        out.appendBigEndian(UInt32(payload.count))
        out.append(payload)
        return out
    }

    public static func decode(from buffer: inout Data) -> ControlFrame? {
        guard buffer.count >= KiriWire.controlHeaderSize else { return nil }
        let magic = buffer.readBigEndianUInt32(at: 0)
        guard magic == KiriWire.magic else {
            // Resync stream by dropping 1 byte
            buffer.removeFirst()
            return nil
        }
        guard let type = ControlType(rawValue: buffer[buffer.startIndex + 4]) else {
            buffer.removeFirst(KiriWire.controlHeaderSize)
            return nil
        }
        let flags = buffer[buffer.startIndex + 5]
        let rev = buffer.readBigEndianUInt32(at: 6)
        let seq = buffer.readBigEndianUInt32(at: 10)
        let len = Int(buffer.readBigEndianUInt32(at: 14))
        guard buffer.count >= KiriWire.controlHeaderSize + len else { return nil }
        let start = buffer.startIndex + KiriWire.controlHeaderSize
        let payload = Data(buffer[start..<(start + len)])
        buffer.removeFirst(KiriWire.controlHeaderSize + len)
        return ControlFrame(type: type, flags: flags, layoutRev: rev, seq: seq, payload: payload)
    }
}

public struct ResizeRequest: Sendable, Equatable {
    public var widthPx: UInt16
    public var heightPx: UInt16
    public var scaleX100: UInt16
    public var fps: UInt8
    public var posture: FoldPosture
    public var mirror: Bool

    public init(widthPx: UInt16, heightPx: UInt16, scaleX100: UInt16, fps: UInt8, posture: FoldPosture, mirror: Bool = false) {
        self.widthPx = widthPx
        self.heightPx = heightPx
        self.scaleX100 = scaleX100
        self.fps = fps
        self.posture = posture
        self.mirror = mirror
    }

    public func encode() -> Data {
        var d = Data(capacity: 9)
        d.appendBigEndian(widthPx)
        d.appendBigEndian(heightPx)
        d.appendBigEndian(scaleX100)
        d.append(fps)
        d.append(posture.rawValue)
        d.append(mirror ? 1 : 0)
        return d
    }

    public static func decode(_ data: Data) -> ResizeRequest? {
        guard data.count >= 8,
              let posture = FoldPosture(rawValue: data[data.startIndex + 7]) else { return nil }
        return ResizeRequest(
            widthPx: data.readBigEndianUInt16(at: 0),
            heightPx: data.readBigEndianUInt16(at: 2),
            scaleX100: data.readBigEndianUInt16(at: 4),
            fps: data[data.startIndex + 6],
            posture: posture,
            mirror: data.count > 8 && data[data.startIndex + 8] == 1
        )
    }
}

public struct PointerEvent: Sendable, Equatable {
    public var kind: PointerKind
    public var xNorm: Float
    public var yNorm: Float
    public var dx: Float
    public var dy: Float
    public var modifiers: UInt16

    public init(kind: PointerKind, xNorm: Float, yNorm: Float, dx: Float = 0, dy: Float = 0, modifiers: UInt16 = 0) {
        self.kind = kind
        self.xNorm = xNorm
        self.yNorm = yNorm
        self.dx = dx
        self.dy = dy
        self.modifiers = modifiers
    }

    public func encode() -> Data {
        var d = Data(capacity: 19)
        d.append(kind.rawValue)
        d.appendBigEndian(xNorm.bitPattern)
        d.appendBigEndian(yNorm.bitPattern)
        d.appendBigEndian(dx.bitPattern)
        d.appendBigEndian(dy.bitPattern)
        d.appendBigEndian(modifiers)
        return d
    }

    public static func decode(_ data: Data) -> PointerEvent? {
        guard data.count >= 19, let kind = PointerKind(rawValue: data[data.startIndex]) else { return nil }
        return PointerEvent(
            kind: kind,
            xNorm: Float(bitPattern: data.readBigEndianUInt32(at: 1)),
            yNorm: Float(bitPattern: data.readBigEndianUInt32(at: 5)),
            dx: Float(bitPattern: data.readBigEndianUInt32(at: 9)),
            dy: Float(bitPattern: data.readBigEndianUInt32(at: 13)),
            modifiers: data.readBigEndianUInt16(at: 17)
        )
    }
}

public struct MediaPacket: Sendable, Equatable {
    public var kind: MediaKind
    public var flags: MediaFlags
    public var layoutRev: UInt32
    public var frameSeq: UInt32
    public var sliceIdx: UInt16
    public var sliceCount: UInt16
    public var timestampUs: UInt64 // encoded as 48-bit big-endian
    public var payload: Data

    public init(
        kind: MediaKind,
        flags: MediaFlags,
        layoutRev: UInt32,
        frameSeq: UInt32,
        sliceIdx: UInt16,
        sliceCount: UInt16,
        timestampUs: UInt64,
        payload: Data
    ) {
        self.kind = kind
        self.flags = flags
        self.layoutRev = layoutRev
        self.frameSeq = frameSeq
        self.sliceIdx = sliceIdx
        self.sliceCount = sliceCount
        self.timestampUs = timestampUs
        self.payload = payload
    }

    public func encode() -> Data {
        var d = Data(capacity: KiriWire.mediaHeaderSize + payload.count)
        d.appendBigEndian(KiriWire.magic)
        d.append(kind.rawValue)
        d.append(flags.rawValue)
        d.appendBigEndian(layoutRev)
        d.appendBigEndian(frameSeq)
        d.appendBigEndian(sliceIdx)
        d.appendBigEndian(sliceCount)
        // 48-bit timestamp
        d.append(UInt8((timestampUs >> 40) & 0xFF))
        d.append(UInt8((timestampUs >> 32) & 0xFF))
        d.append(UInt8((timestampUs >> 24) & 0xFF))
        d.append(UInt8((timestampUs >> 16) & 0xFF))
        d.append(UInt8((timestampUs >> 8) & 0xFF))
        d.append(UInt8(timestampUs & 0xFF))
        d.append(payload)
        return d
    }

    public static func decode(_ data: Data) -> MediaPacket? {
        guard data.count >= KiriWire.mediaHeaderSize else { return nil }
        guard data.readBigEndianUInt32(at: 0) == KiriWire.magic else { return nil }
        guard let kind = MediaKind(rawValue: data[data.startIndex + 4]) else { return nil }
        let flags = MediaFlags(rawValue: data[data.startIndex + 5])
        let rev = data.readBigEndianUInt32(at: 6)
        let seq = data.readBigEndianUInt32(at: 10)
        let idx = data.readBigEndianUInt16(at: 14)
        let count = data.readBigEndianUInt16(at: 16)
        let b = data.startIndex + 18
        let ts: UInt64 =
            (UInt64(data[b]) << 40) |
            (UInt64(data[b + 1]) << 32) |
            (UInt64(data[b + 2]) << 24) |
            (UInt64(data[b + 3]) << 16) |
            (UInt64(data[b + 4]) << 8) |
            UInt64(data[b + 5])
        let payload = Data(data[(data.startIndex + KiriWire.mediaHeaderSize)...])
        return MediaPacket(
            kind: kind,
            flags: flags,
            layoutRev: rev,
            frameSeq: seq,
            sliceIdx: idx,
            sliceCount: count,
            timestampUs: ts,
            payload: payload
        )
    }
}

/// Fast single-packet-loss XOR Forward Error Correction (FEC) slicer & reassembler.
/// Recovers any 1 dropped UDP datagram per video frame with 0ms retransmission delay.
public enum KiriFec {
    public static func sliceFrame(
        frameData: Data,
        flags: MediaFlags,
        layoutRev: UInt32,
        frameSeq: UInt32,
        timestampUs: UInt64,
        includeParity: Bool,
        slicePayload: Int = KiriWire.maxUdpSlicePayload
    ) -> [MediaPacket] {
        let mtu = slicePayload
        guard (1...KiriWire.maxUdpSlicePayload).contains(mtu),
              frameData.count <= mtu * Int(UInt16.max) else { return [] }
        let total = max(1, (frameData.count + mtu - 1) / mtu)
        var packets: [MediaPacket] = []
        packets.reserveCapacity(total + (includeParity ? 1 : 0))

        var parity = [UInt8](repeating: 0, count: min(mtu, frameData.count))
        var maxSliceLen = 0

        for i in 0..<total {
            let start = i * mtu
            let end = min(start + mtu, frameData.count)
            let chunk = Data(frameData[(frameData.startIndex + start)..<(frameData.startIndex + end)])
            if chunk.count > maxSliceLen { maxSliceLen = chunk.count }
            if includeParity {
                chunk.withUnsafeBytes { raw in
                    let ptr = raw.bindMemory(to: UInt8.self)
                    for j in 0..<ptr.count {
                        parity[j] ^= ptr[j]
                    }
                }
            }
            packets.append(MediaPacket(
                kind: .videoSlice,
                flags: flags,
                layoutRev: layoutRev,
                frameSeq: frameSeq,
                sliceIdx: UInt16(i),
                sliceCount: UInt16(total),
                timestampUs: timestampUs,
                payload: chunk
            ))
        }

        if includeParity && total >= 2 {
            // Prefix parity payload with original frame byte length (4B BE) so exact length of recovered last slice is preserved
            var parityPayload = Data(capacity: 4 + maxSliceLen)
            parityPayload.appendBigEndian(UInt32(frameData.count))
            parityPayload.append(contentsOf: parity.prefix(maxSliceLen))
            packets.append(MediaPacket(
                kind: .videoFecParity,
                flags: flags,
                layoutRev: layoutRev,
                frameSeq: frameSeq,
                sliceIdx: UInt16(total),
                sliceCount: UInt16(total),
                timestampUs: timestampUs,
                payload: parityPayload
            ))
        }
        return packets
    }

    public static func reassemble(slices: [UInt16: Data], parity: Data?, sliceCount: Int) -> Data? {
        guard (1...Int(UInt16.max)).contains(sliceCount) else { return nil }
        if slices.count == sliceCount {
            var out = Data()
            for i in 0..<sliceCount {
                guard let s = slices[UInt16(i)] else { return nil }
                out.append(s)
            }
            return out
        }
        // Recover exactly 1 missing slice via XOR parity
        guard slices.count == sliceCount - 1, let parity, parity.count >= 4 else { return nil }
        let origLen = Int(parity.readBigEndianUInt32(at: 0))
        // XOR covers a full slice, so the wire already carries the sender's stride.
        let stride = parity.count - 4
        let tail = origLen - (sliceCount - 1) * stride
        guard stride > 0, stride <= KiriWire.maxUdpSlicePayload, tail > 0, tail <= stride else { return nil }
        let parityBytes = Array(parity.dropFirst(4))
        var missingIdx = -1
        for i in 0..<sliceCount where slices[UInt16(i)] == nil {
            missingIdx = i
            break
        }
        guard missingIdx >= 0 else { return nil }

        var recovered = parityBytes
        for (idx, data) in slices where Int(idx) != missingIdx {
            data.withUnsafeBytes { raw in
                let ptr = raw.bindMemory(to: UInt8.self)
                for j in 0..<min(ptr.count, recovered.count) {
                    recovered[j] ^= ptr[j]
                }
            }
        }

        let expectedLen = missingIdx == sliceCount - 1 ? tail : stride

        var out = Data(capacity: origLen)
        for i in 0..<sliceCount {
            if i == missingIdx {
                out.append(contentsOf: recovered.prefix(expectedLen))
            } else if let s = slices[UInt16(i)] {
                out.append(s)
            }
        }
        return out
    }
}

/// Authenticated E2E session cipher (X25519 + HKDF-SHA256 + ChaCha20-Poly1305)
public struct KiriSessionCipher: Sendable {
    private let key: SymmetricKey

    public init(sharedSecret: SharedSecret, salt: Data) {
        self.key = sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: salt,
            sharedInfo: Data("kiri-v1-session".utf8),
            outputByteCount: 32
        )
    }

    public init(rawKey: Data) {
        self.key = SymmetricKey(data: rawKey)
    }

    public func seal(_ plaintext: Data) throws -> Data {
        let sealed = try ChaChaPoly.seal(plaintext, using: key)
        return sealed.combined
    }

    public func open(_ combined: Data) throws -> Data {
        let box = try ChaChaPoly.SealedBox(combined: combined)
        return try ChaChaPoly.open(box, using: key)
    }
}

extension Data {
    mutating func appendBigEndian(_ v: UInt16) {
        var be = v.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }

    mutating func appendBigEndian(_ v: UInt32) {
        var be = v.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }

    func readBigEndianUInt16(at offset: Int) -> UInt16 {
        let i = startIndex + offset
        return (UInt16(self[i]) << 8) | UInt16(self[i + 1])
    }

    func readBigEndianUInt32(at offset: Int) -> UInt32 {
        let i = startIndex + offset
        return (UInt32(self[i]) << 24) |
               (UInt32(self[i + 1]) << 16) |
               (UInt32(self[i + 2]) << 8) |
               UInt32(self[i + 3])
    }
}
