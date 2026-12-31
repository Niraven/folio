import AVFoundation
import Foundation

/// Encoded downlink audio frame ready for `MediaKind.audioDown` transmission.
/// When `isOpus` is `true`, `payload` is a single 20 ms Opus packet (48 kHz mono, 64 kbps)
/// and the wire packet carries `MediaFlags.opus`. When `false`, `payload` is raw little-endian
/// PCM16 (<= 480 samples / 960 B) for zero-downtime fallback.
struct EncodedAudioPacket: Sendable {
    let payload: Data
    let timestampUs: UInt64
    let isOpus: Bool
}

/// Encodes 48 kHz mono PCM16 packets from `SystemAudioPCMConverter` into 20 ms Opus frames
/// (960 samples = 1920 B -> ~160 B @ 64 kbps) using Apple's built-in `AVAudioConverter`.
/// Confine each instance to the serial capture queue. If Opus initialization or encoding fails,
/// gracefully falls back to raw PCM16 chunks so system audio never breaks.
final class SystemAudioOpusEncoder {
    private static let sampleRate: Double = 48_000
    private static let channelCount: AVAudioChannelCount = 1
    private static let bitRate: Int = 64_000
    private static let frameSamples: Int = 960 // 20 ms @ 48 kHz
    private static let frameBytes: Int = frameSamples * 2 // 1920 B PCM16LE
    private static let frameDurationUs: UInt64 = 20_000
    private static let maxPcmFallbackBytes: Int = 960 // 480 samples (10 ms), matches Android PcmDownlinkFormat
    private static let maxOpusPacketBytes: Int = 1275

    private enum OpusEncodeResult {
        case packet(Data)
        case priming
        case failed
    }

    private let inputFormat = AVAudioFormat(
        commonFormat: .pcmFormatInt16,
        sampleRate: sampleRate,
        channels: channelCount,
        interleaved: true
    )!

    private var opusFormat: AVAudioFormat?
    private var converter: AVAudioConverter?
    private var opusUnavailable = false
    private var pcmBuffer = Data()
    private var frameTimestampUs: UInt64?
    private var lastTimestampUs: UInt64?

    /// Discards encoder state and buffered PCM at a capture-session or audio-disable boundary.
    func reset() {
        converter = nil
        opusFormat = nil
        opusUnavailable = false
        pcmBuffer.removeAll(keepingCapacity: true)
        frameTimestampUs = nil
        lastTimestampUs = nil
    }

    func encode(_ packet: SystemAudioPCMConverter.Packet) -> [EncodedAudioPacket] {
        guard !packet.pcm16LE.isEmpty else { return [] }
        guard let (conv, format) = ensureConverter() else {
            return emitPcmFallback(packet.pcm16LE, baseTimestampUs: packet.timestampUs)
        }

        if let baseTs = frameTimestampUs {
            let bufferedUs = UInt64(pcmBuffer.count / 2) * 1_000_000 / UInt64(Self.sampleRate)
            let expectedTs = baseTs &+ bufferedUs
            let gap = packet.timestampUs >= expectedTs
                ? (packet.timestampUs - expectedTs)
                : (expectedTs - packet.timestampUs)
            if gap > 100_000 {
                pcmBuffer.removeAll(keepingCapacity: true)
                frameTimestampUs = packet.timestampUs
            }
        } else {
            frameTimestampUs = packet.timestampUs
        }
        pcmBuffer.append(packet.pcm16LE)

        var output: [EncodedAudioPacket] = []
        while pcmBuffer.count >= Self.frameBytes {
            let frameData = Data(pcmBuffer.prefix(Self.frameBytes))
            pcmBuffer.removeFirst(Self.frameBytes)
            let ts = frameTimestampUs ?? packet.timestampUs
            frameTimestampUs = pcmBuffer.isEmpty ? nil : ts &+ Self.frameDurationUs

            switch encodeOpusFrame(frameData, converter: conv, opusFormat: format) {
            case .packet(let opusPayload):
                output.append(EncodedAudioPacket(
                    payload: opusPayload,
                    timestampUs: monotonicTimestamp(ts),
                    isOpus: true
                ))
            case .priming:
                // CoreAudio Opus encoder buffers the initial priming frame before emitting packet 0.
                continue
            case .failed:
                // Gracefully fall back to raw PCM16 for this frame and any buffered tail.
                converter = nil
                opusFormat = nil
                opusUnavailable = true
                output.append(contentsOf: emitPcmFallback(frameData, baseTimestampUs: ts))
                if !pcmBuffer.isEmpty {
                    let tail = pcmBuffer
                    let tailTs = frameTimestampUs ?? (ts &+ Self.frameDurationUs)
                    pcmBuffer.removeAll(keepingCapacity: true)
                    frameTimestampUs = nil
                    output.append(contentsOf: emitPcmFallback(tail, baseTimestampUs: tailTs))
                }
                return output
            }
        }
        return output
    }

    private func ensureConverter() -> (AVAudioConverter, AVAudioFormat)? {
        if opusUnavailable { return nil }
        if let converter, let opusFormat {
            return (converter, opusFormat)
        }
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatOpus,
            AVSampleRateKey: Self.sampleRate,
            AVNumberOfChannelsKey: Self.channelCount,
            AVEncoderBitRateKey: Self.bitRate,
        ]
        guard let format = AVAudioFormat(settings: settings),
              let created = AVAudioConverter(from: inputFormat, to: format) else {
            hostLog("[KiriHost] Opus AVAudioConverter unavailable, falling back to PCM16")
            opusUnavailable = true
            return nil
        }
        created.bitRate = Self.bitRate
        self.opusFormat = format
        self.converter = created
        return (created, format)
    }

    private func encodeOpusFrame(
        _ pcm16LE: Data,
        converter: AVAudioConverter,
        opusFormat: AVAudioFormat
    ) -> OpusEncodeResult {
        guard let inputBuffer = AVAudioPCMBuffer(
            pcmFormat: inputFormat,
            frameCapacity: AVAudioFrameCount(Self.frameSamples)
        ), let dst = inputBuffer.int16ChannelData?[0] else {
            return .failed
        }
        inputBuffer.frameLength = AVAudioFrameCount(Self.frameSamples)
        pcm16LE.withUnsafeBytes { raw in
            guard let src = raw.baseAddress else { return }
            memcpy(dst, src, Self.frameBytes)
        }

        let maxSize = max(converter.maximumOutputPacketSize, Self.maxOpusPacketBytes)
        let compressed = AVAudioCompressedBuffer(
            format: opusFormat,
            packetCapacity: 1,
            maximumPacketSize: maxSize
        )

        let feeder = OneShotPCMFeeder(inputBuffer)
        var error: NSError?
        let status = converter.convert(to: compressed, error: &error) { _, outStatus in
            feeder.next(outStatus)
        }
        if status == .error || error != nil {
            hostLog("[KiriHost] Opus encode failed (\(error?.localizedDescription ?? "status=\(status.rawValue)")), falling back to PCM16")
            return .failed
        }
        if status == .inputRanDry && (compressed.byteLength == 0 || compressed.packetCount == 0) {
            return .priming
        }
        guard compressed.byteLength > 0, compressed.packetCount > 0 else {
            hostLog("[KiriHost] Opus encode produced empty output (status=\(status.rawValue)), falling back to PCM16")
            return .failed
        }
        if let desc = compressed.packetDescriptions?[0], desc.mDataByteSize > 0 {
            let start = Int(desc.mStartOffset)
            let size = Int(desc.mDataByteSize)
            if start >= 0 && start + size <= Int(compressed.byteLength) {
                return .packet(Data(bytes: compressed.data.advanced(by: start), count: size))
            }
        }
        return .packet(Data(bytes: compressed.data, count: Int(compressed.byteLength)))
    }

    private func emitPcmFallback(_ pcm16LE: Data, baseTimestampUs: UInt64) -> [EncodedAudioPacket] {
        var result: [EncodedAudioPacket] = []
        var offset = 0
        while offset < pcm16LE.count {
            let remaining = pcm16LE.count - offset
            let len = min(Self.maxPcmFallbackBytes, remaining)
            let alignedLen = len - (len % 2)
            guard alignedLen > 0 else { break }
            let start = pcm16LE.startIndex + offset
            let chunk = Data(pcm16LE[start..<(start + alignedLen)])
            let sampleOffset = UInt64(offset / 2)
            let deltaUs = sampleOffset * 1_000_000 / UInt64(Self.sampleRate)
            result.append(EncodedAudioPacket(
                payload: chunk,
                timestampUs: monotonicTimestamp(baseTimestampUs &+ deltaUs),
                isOpus: false
            ))
            offset += alignedLen
        }
        return result
    }

    private func monotonicTimestamp(_ proposed: UInt64) -> UInt64 {
        let ts: UInt64
        if let last = lastTimestampUs {
            ts = max(proposed, last &+ 1)
        } else {
            ts = proposed
        }
        lastTimestampUs = ts
        return ts
    }
}

/// Supplies a single PCM frame once to `AVAudioConverter`, then reports `.noDataNow`.
private final class OneShotPCMFeeder: @unchecked Sendable {
    private let lock = NSLock()
    private let buffer: AVAudioPCMBuffer
    private var supplied = false

    init(_ buffer: AVAudioPCMBuffer) {
        self.buffer = buffer
    }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        lock.lock()
        defer { lock.unlock() }
        if supplied {
            status.pointee = .noDataNow
            return nil
        }
        supplied = true
        status.pointee = .haveData
        return buffer
    }
}
