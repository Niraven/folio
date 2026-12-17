import AVFoundation
import CoreMedia
import Foundation

/// Converts ScreenCaptureKit `.audio` buffers only. Confine each instance to one
/// serial capture queue. Timestamps are presentation times in the source clock,
/// in microseconds; the caller must ensure that clock is monotonic/host based.
final class SystemAudioPCMConverter {
    struct Packet {
        let pcm16LE: Data
        let timestampUs: UInt64
        var sampleCount: Int { pcm16LE.count / 2 }
    }

    enum ConversionError: Error {
        case invalidSampleBuffer, invalidFormat, invalidTimestamp
        case copyFailed(OSStatus), converterUnavailable, conversionFailed(String)
    }

    private let outputFormat = AVAudioFormat(commonFormat: .pcmFormatInt16,
                                              sampleRate: 48_000, channels: 1,
                                              interleaved: true)!
    private var converter: AVAudioConverter?
    private var sourceFormat: AVAudioFormat?
    private var lastTimestampUs: UInt64?

    /// Discards converter history and timestamp state at a capture-session boundary.
    func reset() {
        converter = nil
        sourceFormat = nil
        lastTimestampUs = nil
    }

    func convert(_ sampleBuffer: CMSampleBuffer) throws -> [Packet] {
        guard CMSampleBufferIsValid(sampleBuffer), CMSampleBufferDataIsReady(sampleBuffer),
              let description = CMSampleBufferGetFormatDescription(sampleBuffer),
              CMAudioFormatDescriptionGetStreamBasicDescription(description) != nil
        else { throw ConversionError.invalidFormat }
        let format = AVAudioFormat(cmAudioFormatDescription: description)
        guard
              format.streamDescription.pointee.mFormatID == kAudioFormatLinearPCM,
              format.sampleRate.isFinite, format.sampleRate > 0,
              format.channelCount > 0 else { throw ConversionError.invalidFormat }
        let count = CMSampleBufferGetNumSamples(sampleBuffer)
        guard count > 0, count <= Int(Int32.max),
              let input = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(count))
        else { throw ConversionError.invalidSampleBuffer }
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        guard pts.isValid, pts.isNumeric, pts.seconds.isFinite, pts.seconds >= 0,
              pts.seconds < Double(UInt64.max) / 1_000_000 else { throw ConversionError.invalidTimestamp }
        let baseTime = UInt64((pts.seconds * 1_000_000).rounded(.down))
        input.frameLength = AVAudioFrameCount(count)
        let status = CMSampleBufferCopyPCMDataIntoAudioBufferList(sampleBuffer, at: 0,
                                      frameCount: Int32(count), into: input.mutableAudioBufferList)
        guard status == noErr else { throw ConversionError.copyFailed(status) }
        if sourceFormat != format || converter == nil {
            guard let created = AVAudioConverter(from: format, to: outputFormat) else {
                throw ConversionError.converterUnavailable
            }
            converter = created
            sourceFormat = format
        }
        guard let converter else { throw ConversionError.converterUnavailable }
        let outputFrames = ceil(Double(count) * 48_000 / format.sampleRate) + 1024
        guard outputFrames <= Double(UInt32.max),
              let output = AVAudioPCMBuffer(pcmFormat: outputFormat,
                                            frameCapacity: AVAudioFrameCount(outputFrames))
        else { throw ConversionError.invalidSampleBuffer }
        let feeder = InputFeeder(input)
        var error: NSError?
        let conversionStatus = converter.convert(to: output, error: &error) { requested, inputStatus in
            feeder.next(requested, inputStatus)
        }
        guard conversionStatus != .error, error == nil else {
            self.converter = nil
            throw ConversionError.conversionFailed(error?.localizedDescription ?? "unknown conversion error")
        }
        guard let samples = output.int16ChannelData?[0] else {
            if output.frameLength == 0 { return [] }
            throw ConversionError.conversionFailed("missing output samples")
        }
        var packets: [Packet] = []
        let total = Int(output.frameLength)
        var offset = 0
        while offset < total {
            let n = min(480, total - offset)
            var data = Data(capacity: n * 2)
            for i in offset..<(offset + n) {
                let bits = UInt16(bitPattern: samples[i])
                data.append(UInt8(truncatingIfNeeded: bits))
                data.append(UInt8(truncatingIfNeeded: bits >> 8))
            }
            let delta = UInt64(offset) * 1_000_000 / 48_000
            let proposed = baseTime.addingReportingOverflow(delta)
            guard !proposed.overflow else { throw ConversionError.invalidTimestamp }
            let previous = lastTimestampUs ?? 0
            guard previous < UInt64.max else { throw ConversionError.invalidTimestamp }
            let timestamp = lastTimestampUs == nil ? proposed.partialValue : max(proposed.partialValue, previous + 1)
            packets.append(Packet(pcm16LE: data, timestampUs: timestamp))
            lastTimestampUs = timestamp
            offset += n
        }
        return packets
    }
}

/// Supplies exactly the requested number of frames without discarding a tail.
private final class InputFeeder: @unchecked Sendable {
    private let lock = NSLock()
    private let input: AVAudioPCMBuffer
    private var offset: AVAudioFrameCount = 0
    init(_ input: AVAudioPCMBuffer) { self.input = input }
    func next(_ requested: AVAudioPacketCount, _ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        lock.lock()
        defer { lock.unlock() }
        let count = min(requested, input.frameLength - offset)
        guard count > 0, let buffer = AVAudioPCMBuffer(pcmFormat: input.format, frameCapacity: count) else {
            status.pointee = .noDataNow; return nil
        }
        buffer.frameLength = count
        let sources = UnsafeMutableAudioBufferListPointer(input.mutableAudioBufferList)
        let destinations = UnsafeMutableAudioBufferListPointer(buffer.mutableAudioBufferList)
        let bytesPerFrame = Int(input.format.streamDescription.pointee.mBytesPerFrame)
        for index in sources.indices {
            guard let source = sources[index].mData, let destination = destinations[index].mData else {
                status.pointee = .noDataNow; return nil
            }
            memcpy(destination, source.advanced(by: Int(offset) * bytesPerFrame), Int(count) * bytesPerFrame)
        }
        offset += count
        status.pointee = .haveData
        return buffer
    }
}