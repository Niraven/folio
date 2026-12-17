import Foundation
import AudioToolbox
import CoreAudio
import AVFoundation

func pinned(_ unit: AudioUnit, _ id: UInt32) -> Bool {
    var actual: UInt32 = 0, size: UInt32 = 4
    return AudioUnitGetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0, &actual, &size) == noErr && actual == id
}

final class BuiltInMic {
    private var unit: AudioUnit?
    private var device: UInt32 = 0
    private var state: MicAudioState?
    private var scratch = [Float](repeating: 0, count: 4096)
    private var attempted = false

    func stop() {
        if let unit { AudioOutputUnitStop(unit); AudioUnitUninitialize(unit); AudioComponentInstanceDispose(unit) }
        unit = nil; state = nil; attempted = false
    }

    func update(_ active: Bool, state: MicAudioState) {
        guard active, AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else { stop(); return }
        if let unit { if !pinned(unit, device) { stop() }; return }
        guard !attempted else { return }; attempted = true
        guard var id = Hardware.devices().first(where: { candidate in
            guard Hardware.number(candidate, kAudioDevicePropertyTransportType) == kAudioDeviceTransportTypeBuiltIn,
                  Hardware.number(candidate, kAudioDevicePropertyDeviceIsAlive) == 1 else { return false }
            var a = Hardware.address(kAudioDevicePropertyStreams), size: UInt32 = 0
            a.mScope = kAudioDevicePropertyScopeInput
            return AudioObjectGetPropertyDataSize(candidate, &a, 0, nil, &size) == noErr && size >= 4
        }) else { return }
        var desc = AudioComponentDescription(componentType: kAudioUnitType_Output, componentSubType: kAudioUnitSubType_HALOutput,
            componentManufacturer: kAudioUnitManufacturer_Apple, componentFlags: 0, componentFlagsMask: 0)
        var created: AudioUnit?
        guard let component = AudioComponentFindNext(nil, &desc), AudioComponentInstanceNew(component, &created) == noErr,
              let u = created else { return }
        unit = u; device = id; self.state = state
        var on: UInt32 = 1, off: UInt32 = 0
        var format = AudioStreamBasicDescription(mSampleRate: 48000, mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagsNativeFloatPacked, mBytesPerPacket: 4, mFramesPerPacket: 1,
            mBytesPerFrame: 4, mChannelsPerFrame: 1, mBitsPerChannel: 32, mReserved: 0)
        var cb = AURenderCallbackStruct(inputProc: { ref, flags, time, _, n, _ in
            let mic = Unmanaged<BuiltInMic>.fromOpaque(ref).takeUnretainedValue()
            guard let unit = mic.unit, n <= 4096 else { return noErr }
            mic.scratch.withUnsafeMutableBufferPointer { samples in
                var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 1,
                    mDataByteSize: n * 4, mData: samples.baseAddress))
                if AudioUnitRender(unit, flags, time, 1, n, &list) == noErr, list.mBuffers.mDataByteSize == n * 4 {
                    mic.state?.capture(samples.baseAddress!, count: Int(n), now: nowUs())
                }
            }
            return noErr
        }, inputProcRefCon: Unmanaged.passUnretained(self).toOpaque())
        guard AudioUnitSetProperty(u, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Input, 1, &on, 4) == noErr,
              AudioUnitSetProperty(u, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Output, 0, &off, 4) == noErr,
              AudioUnitSetProperty(u, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0, &id, 4) == noErr,
              AudioUnitSetProperty(u, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &format, UInt32(MemoryLayout.size(ofValue: format))) == noErr,
              AudioUnitSetProperty(u, kAudioOutputUnitProperty_SetInputCallback, kAudioUnitScope_Global, 0, &cb, UInt32(MemoryLayout.size(ofValue: cb))) == noErr,
              AudioUnitInitialize(u) == noErr, pinned(u, id), state.ready(nowUs()), AudioOutputUnitStart(u) == noErr else {
            stop(); attempted = true; hostLog("Built-in capture unavailable; phone only"); return
        }
    }
}
