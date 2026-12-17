import AVFoundation
import CoreMedia
import Foundation

func makeBuffer(rate: Double, channels: UInt32, frames: Int, time: CMTime, value: Float = 0.5) throws -> CMSampleBuffer {
    var asbd = AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatLinearPCM,
        mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
        mBytesPerPacket: channels * 4, mFramesPerPacket: 1, mBytesPerFrame: channels * 4,
        mChannelsPerFrame: channels, mBitsPerChannel: 32, mReserved: 0)
    var format: CMAudioFormatDescription?
    precondition(CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &asbd,
        layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil,
        extensions: nil, formatDescriptionOut: &format) == noErr)
    let values = [Float](repeating: value, count: frames * Int(channels))
    let size = values.count * MemoryLayout<Float>.size
    var block: CMBlockBuffer?
    precondition(CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil,
        blockLength: size, blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
        offsetToData: 0, dataLength: size, flags: 0, blockBufferOut: &block) == noErr)
    let status = values.withUnsafeBytes { bytes in
        CMBlockBufferReplaceDataBytes(with: bytes.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: size)
    }
    precondition(status == noErr)
    var sample: CMSampleBuffer?
    precondition(CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault,
        dataBuffer: block!, formatDescription: format!, sampleCount: frames,
        presentationTimeStamp: time, packetDescriptions: nil, sampleBufferOut: &sample) == noErr)
    return sample!
}

let converter = SystemAudioPCMConverter()
let first = try converter.convert(makeBuffer(rate: 48_000, channels: 2, frames: 1200,
                                              time: CMTime(value: 10, timescale: 1)))
precondition(first.map(\.sampleCount) == [480, 480, 240], "packet sizes: \(first.map(\.sampleCount))")
precondition(first.map(\.timestampUs) == [10_000_000, 10_010_000, 10_020_000])
let bytes = [UInt8](first[0].pcm16LE)
let sample = Int16(bitPattern: UInt16(bytes[0]) | UInt16(bytes[1]) << 8)
precondition(sample > 14_000 && sample < 18_000, "unexpected PCM value \(sample)")
let backwards = try converter.convert(makeBuffer(rate: 48_000, channels: 1, frames: 32,
                                                  time: CMTime(value: 9, timescale: 1)))
precondition(!backwards.isEmpty && backwards[0].timestampUs > first.last!.timestampUs)
converter.reset()
let resampled = try converter.convert(makeBuffer(rate: 44_100, channels: 2, frames: 4410,
                                                  time: CMTime(value: 20, timescale: 1)))
let convertedFrames = resampled.reduce(0) { $0 + $1.sampleCount }
precondition((4700...4900).contains(convertedFrames), "resampled \(convertedFrames)")
precondition(resampled.allSatisfy { (1...480).contains($0.sampleCount) })
precondition(zip(resampled, resampled.dropFirst()).allSatisfy { $0.timestampUs < $1.timestampUs })
print("PASS: packet sizes, PCM sample, timestamps, reset, 44.1kHz resampling (\(convertedFrames) frames)")