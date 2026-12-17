import Foundation
import CoreAudio
import AudioToolbox
import KiriProtocol

/// An explicitly bound virtual device only. Never changes system defaults.
final class MicLoopbackSink: @unchecked Sendable {
    private let state = MicAudioState()
    private let workQueue = DispatchQueue(label: "dev.kiri.mic.setup", qos: .userInitiated)
    private var unit: AudioUnit?
    private var device = AudioDeviceID(kAudioObjectUnknown)
    private var unitToken: UInt64?
    private var callbackRef: UnsafeMutableRawPointer?
    private var listener: AudioObjectPropertyListenerBlock?
    private let listenerQueue = DispatchQueue(label: "dev.kiri.mic.route")
    let mic = BuiltInMic()
    func ready(_ now: UInt64, holding: Bool) -> Bool { state.ready(now, holding: holding) }
    func failed(_ now: UInt64, since start: UInt64) -> Bool { state.failed(now, since: start) }
    func receive(_ packet: MediaPacket, now: UInt64) -> Bool {
        let result = state.accept(packet, now: now)
        if let token = result.setup { workQueue.async { self.setup(token: token) } }
        return result.accepted
    }
    func mix(_ active: Bool) {
        workQueue.async { self.mic.update(active && self.state.ready(nowUs()), state: self.state) }
    }

    func reset() { state.discardPending() }

    /// Arms a session only; discovery and unit startup wait for the first valid frame.
    func start() { state.arm() }

    private func setup(token: UInt64) {
        guard state.isCurrent(token) else { return }
        guard let selected = Self.findDevice() else {
            _ = state.invalidate(token)
            hostLog("[KiriHost] Mic sink unavailable: no supported 48 kHz virtual loopback output")
            return
        }
        var desc = AudioComponentDescription(componentType: kAudioUnitType_Output,
            componentSubType: kAudioUnitSubType_HALOutput, componentManufacturer: kAudioUnitManufacturer_Apple,
            componentFlags: 0, componentFlagsMask: 0)
        guard let component = AudioComponentFindNext(nil, &desc) else { _ = state.invalidate(token); return }
        var created: AudioUnit?
        guard AudioComponentInstanceNew(component, &created) == noErr, let output = created else { _ = state.invalidate(token); return }
        var id = selected.id
        let ref = Unmanaged.passRetained(state).toOpaque()
        var callback = AURenderCallbackStruct(inputProc: { ref, _, _, _, count, ioData in
            guard let ioData else { return noErr }
            let state = Unmanaged<MicAudioState>.fromOpaque(ref).takeUnretainedValue()
            MicLoopbackSink.render(state: state, count: Int(count), data: ioData)
            return noErr
        }, inputProcRefCon: ref)
        var format = AudioStreamBasicDescription(mSampleRate: 48000,
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked | kAudioFormatFlagIsNonInterleaved,
            mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4,
            mChannelsPerFrame: 2, mBitsPerChannel: 32, mReserved: 0)
        let ok = AudioUnitSetProperty(output, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0, &id, UInt32(MemoryLayout.size(ofValue: id))) == noErr &&
            AudioUnitSetProperty(output, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Input, 0, &format, UInt32(MemoryLayout.size(ofValue: format))) == noErr &&
            AudioUnitSetProperty(output, kAudioUnitProperty_SetRenderCallback, kAudioUnitScope_Input, 0, &callback, UInt32(MemoryLayout.size(ofValue: callback))) == noErr &&
            AudioUnitInitialize(output) == noErr
        guard ok else {
            AudioComponentInstanceDispose(output)
            Unmanaged<MicAudioState>.fromOpaque(ref).release()
            _ = state.invalidate(token)
            hostLog("[KiriHost] Mic sink initialization failed; closed")
            return
        }
        device = id; unit = output; unitToken = token; callbackRef = ref
        // Unrelated hardware notifications are not sink failures.
        let block: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            guard let self, self.state.isCurrent(token),
                  !Self.deviceStillValid(id: selected.id, name: selected.name), self.state.invalidate(token) else { return }
            hostLog("[KiriHost] Mic route changed; sink closed until next session")
            self.workQueue.async { if self.unitToken == token { self.cleanup() } }
        }
        listener = block
        var addresses = Self.addresses()
        var registered = 0
        for i in addresses.indices {
            let object = i == 0 ? AudioObjectID(kAudioObjectSystemObject) : id
            guard AudioObjectAddPropertyListenerBlock(object, &addresses[i], listenerQueue, block) == noErr else { break }
            registered += 1
        }
        guard registered == addresses.count, Self.deviceStillValid(id: id, name: selected.name) else {
            for i in 0..<registered {
                let object = i == 0 ? AudioObjectID(kAudioObjectSystemObject) : id
                AudioObjectRemovePropertyListenerBlock(object, &addresses[i], listenerQueue, block)
            }
            listener = nil; AudioUnitUninitialize(output); AudioComponentInstanceDispose(output); unit = nil; unitToken = nil
            Unmanaged<MicAudioState>.fromOpaque(ref).release(); callbackRef = nil
            _ = state.invalidate(token)
            hostLog("[KiriHost] Mic route monitoring failed; closed")
            return
        }
        guard state.enable(token) else { cleanup(); return }
        guard AudioOutputUnitStart(output) == noErr else { _ = state.invalidate(token); cleanup(); hostLog("[KiriHost] Mic sink start failed; closed"); return }
        guard pinned(output, id) else { _ = state.invalidate(token); cleanup(); return }
        state.didStart(token)
        guard state.isCurrent(token) else { cleanup(); return }
        hostLog("[KiriHost] Mic sink active: \(selected.name) (48 kHz virtual loopback)")
    }

    func stop() {
        state.stop()
        workQueue.async { self.cleanup() }
    }

    deinit { cleanup() }

    /// Called only on the setup queue, or after its final retaining task ends.
    private func cleanup() {
        mic.stop()
        if let block = listener {
            var addresses = Self.addresses()
            for i in addresses.indices {
                let object = i == 0 ? AudioObjectID(kAudioObjectSystemObject) : device
                AudioObjectRemovePropertyListenerBlock(object, &addresses[i], listenerQueue, block)
            }
            listener = nil
        }
        if let output = unit {
            AudioOutputUnitStop(output); AudioUnitUninitialize(output); AudioComponentInstanceDispose(output)
            unit = nil
        }
        if let ref = callbackRef { Unmanaged<MicAudioState>.fromOpaque(ref).release(); callbackRef = nil }
        unitToken = nil
        device = AudioDeviceID(kAudioObjectUnknown)
    }

    static func render(state: MicAudioState, count: Int, data: UnsafeMutablePointer<AudioBufferList>) {
        let buffers = UnsafeMutableAudioBufferListPointer(data)
        for b in buffers {
            if let p = b.mData { memset(p, 0, Int(b.mDataByteSize)) }
        }
        guard buffers.count == 2, buffers[0].mNumberChannels == 1, buffers[1].mNumberChannels == 1,
              Int(buffers[0].mDataByteSize) >= count * 4, Int(buffers[1].mDataByteSize) >= count * 4,
              let left = buffers[0].mData?.assumingMemoryBound(to: Float.self),
              let right = buffers[1].mData?.assumingMemoryBound(to: Float.self) else { return }
        state.render(count: count, now: DispatchTime.now().uptimeNanoseconds / 1_000, left: left, right: right)
    }

    private static func addresses() -> [AudioObjectPropertyAddress] {
        [kAudioHardwarePropertyDevices, kAudioDevicePropertyDeviceIsAlive, kAudioDevicePropertyNominalSampleRate,
         kAudioDevicePropertyStreamConfiguration, kAudioObjectPropertyName].enumerated().map { i, selector in
            AudioObjectPropertyAddress(mSelector: selector, mScope: i == 3 ? kAudioDevicePropertyScopeOutput : kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        }
    }

    private static func findDevice() -> (id: AudioDeviceID, name: String)? {
        var address = addresses()[0]; var size: UInt32 = 0
        let system = AudioObjectID(kAudioObjectSystemObject)
        guard AudioObjectGetPropertyDataSize(system, &address, 0, nil, &size) == noErr else { return nil }
        var devices = [AudioDeviceID](repeating: 0, count: Int(size) / MemoryLayout<AudioDeviceID>.size)
        guard AudioObjectGetPropertyData(system, &address, 0, nil, &size, &devices) == noErr else { return nil }
        let name = "Folio Microphone"
        for id in devices where deviceStillValid(id: id, name: name) { return (id, name) }
        return nil
    }

    private static func deviceStillValid(id: AudioDeviceID, name: String) -> Bool {
        guard Hardware.uid(id) == folioUID else { return false }
        var nameAddress = AudioObjectPropertyAddress(mSelector: kAudioObjectPropertyName, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var cfName: CFString = "" as CFString; var size = UInt32(MemoryLayout<CFString>.size)
        let nameStatus = withUnsafeMutablePointer(to: &cfName) { pointer in
            AudioObjectGetPropertyData(id, &nameAddress, 0, nil, &size, UnsafeMutableRawPointer(pointer))
        }
        guard nameStatus == noErr, cfName as String == name else { return false }
        var transportAddress = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyTransportType, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var transport: UInt32 = 0; size = UInt32(MemoryLayout<UInt32>.size)
        guard AudioObjectGetPropertyData(id, &transportAddress, 0, nil, &size, &transport) == noErr,
              transport == kAudioDeviceTransportTypeVirtual else { return false }
        var rateAddress = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyNominalSampleRate, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var rate: Float64 = 0; size = UInt32(MemoryLayout<Float64>.size)
        guard AudioObjectGetPropertyData(id, &rateAddress, 0, nil, &size, &rate) == noErr, rate == 48000 else { return false }
        var aliveAddress = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyDeviceIsAlive, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var alive: UInt32 = 0; size = UInt32(MemoryLayout<UInt32>.size)
        guard AudioObjectGetPropertyData(id, &aliveAddress, 0, nil, &size, &alive) == noErr, alive != 0 else { return false }
        var streamAddress = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyStreamConfiguration, mScope: kAudioDevicePropertyScopeOutput, mElement: kAudioObjectPropertyElementMain)
        guard AudioObjectGetPropertyDataSize(id, &streamAddress, 0, nil, &size) == noErr, size >= MemoryLayout<AudioBufferList>.size else { return false }
        let raw = UnsafeMutableRawPointer.allocate(byteCount: Int(size), alignment: MemoryLayout<AudioBufferList>.alignment)
        defer { raw.deallocate() }
        guard AudioObjectGetPropertyData(id, &streamAddress, 0, nil, &size, raw) == noErr else { return false }
        let list = UnsafeMutableAudioBufferListPointer(raw.assumingMemoryBound(to: AudioBufferList.self))
        return list.reduce(0) { $0 + Int($1.mNumberChannels) } >= 2
    }
}
