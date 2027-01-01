import Foundation
import CoreGraphics
import CoreMedia
import CoreVideo
import ScreenCaptureKit
import VideoToolbox
import KiriProtocol

/// Hardware-accelerated ScreenCaptureKit -> VideoToolbox HEVC/H.264 real-time capture & encode pipeline.
public final class CaptureEncodePipeline: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
    public struct EncodedUnit: Sendable {
        public let annexB: Data
        public let isHEVC: Bool
        public let isKeyframe: Bool
        public let isSettledStill: Bool
        public let generation: UInt64
        public let layoutRev: UInt32
        public let frameSeq: UInt32
        public let timestampUs: UInt64
    }

    // SCK output, encoder lifecycle and backpressure share one serial queue.
    // Keep one current surface, never a FIFO of frames dependent on dropped deltas.
    private let queue = DispatchQueue(label: "dev.kiri.capture", qos: .userInteractive)
    private var stream: SCStream?
    private var streamConfig: SCStreamConfiguration?
    private var audioEnabled = false
    private var audioToken: UInt64 = 0
    private var audioUpdate: Task<Void, Never>?
    private let audioConverter = SystemAudioPCMConverter()
    private let audioOpusEncoder = SystemAudioOpusEncoder()
    var onSystemAudio: (@Sendable (EncodedAudioPacket, UInt64, UInt32, UInt64) -> Void)?
    private var session: VTCompressionSession?
    private var latest: CVPixelBuffer?
    private var dirty = false
    private var pendingForceIdr = true
    private var inFlight: UInt32?
    private var lastPTS: Int64 = 0
    private var generation: UInt64 = 0
    private var layoutRev: UInt32 = 0
    private var frameSeq: UInt32 = 0
    private var width = 0
    private var height = 0
    private var fps = 60
    private var displayID = kCGNullDirectDisplay
    private var isMirror = false
    private let useHEVC = true
    private var bitrateBps = 16_000_000
    private var lastLossEventUs: UInt64 = 0
    private var lastBitrateRampUs: UInt64 = 0
    private var lastFeedbackStepDownUs: UInt64 = 0
    private var recentLossTimestampsUs: [UInt64] = []
    private static let minBitrateBps = 5_000_000
    private static let maxBitrateBps = 20_000_000
    private static let lanMaxBitrateBps = 22_000_000
    private var loggedEncode = false
    private var loggedDimensionMismatch = false
    private var watchdogTimer: DispatchSourceTimer?
    private var captureTimer: DispatchSourceTimer?
    private var mismatchSince: DispatchTime?
    private var usedSoftwareFallback = false

    public var onEncodedFrame: (@Sendable (EncodedUnit, @escaping @Sendable (Bool) -> Void) -> Void)?
    var onCaptureStopped: (@Sendable (UInt64) -> Void)?
    public var onEncoderStatusChange: (@Sendable (String) -> Void)?

    public func start(displayID: CGDirectDisplayID, width: Int, height: Int, fps: Int,
                      layoutRev: UInt32, generation: UInt64, mirror: Bool = false) async throws {
        // WindowServer can publish a new display after applySettings returns.
        // Only wait for this ID. Never substitute the first available screen.
        var match: SCDisplay?
        for attempt in 0..<40 {
            if attempt > 0 { try await Task.sleep(for: .milliseconds(100)) }
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
            if displayID != kCGNullDirectDisplay, CGDisplayIsActive(displayID) != 0,
               (mirror || CGDisplayIsInMirrorSet(displayID) == 0),
               (mirror || (CGDisplayPixelsWide(displayID) == width && CGDisplayPixelsHigh(displayID) == height)),
               let display = content.displays.first(where: { $0.displayID == displayID }) {
                match = display
                break
            }
        }
        guard let scDisplay = match else {
            throw NSError(domain: "KiriCapture", code: 1, userInfo: [NSLocalizedDescriptionKey: "Virtual display unavailable"])
        }
        let filter = SCContentFilter(display: scDisplay, excludingWindows: [])
        let config = SCStreamConfiguration()
        config.width = width
        config.height = height
        let rate = max(30, min(120, fps))
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(rate))
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        config.queueDepth = 3 // retain one current surface for static-desktop IDRs
        config.showsCursor = true
        config.capturesAudio = false
        config.excludesCurrentProcessAudio = true // prevent inbound mic sink feedback
        config.sampleRate = 48_000
        config.channelCount = 2

        let scStream = SCStream(filter: filter, configuration: config, delegate: self)
        try scStream.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
        try scStream.addStreamOutput(self, type: .audio, sampleHandlerQueue: queue)
        try queue.sync {
            let now = Self.monotonicMicros()
            self.displayID = displayID
            self.isMirror = mirror
            self.width = width
            self.height = height
            self.fps = rate
            self.layoutRev = layoutRev
            self.generation = generation
            self.bitrateBps = 16_000_000
            self.recentLossTimestampsUs = []
            self.lastLossEventUs = now
            self.lastBitrateRampUs = now
            self.lastFeedbackStepDownUs = 0
            self.loggedEncode = false
            self.loggedDimensionMismatch = false
            self.usedSoftwareFallback = false
            try recreateEncoder(softwareFallback: false)
            self.stream = scStream
            self.streamConfig = config
        }
        do {
            try await scStream.startCapture()
            queue.sync {
                guard self.stream === scStream, self.latest == nil else { return }
                let timer = DispatchSource.makeTimerSource(queue: self.queue)
                timer.schedule(deadline: .now() + 3)
                timer.setEventHandler { [weak self, weak scStream] in
                    guard let self, let scStream, self.stream === scStream, self.latest == nil else { return }
                    hostLog("[KiriHost] No usable capture frame, restarting")
                    self.failCapture()
                }
                self.captureTimer = timer
                timer.resume()
            }
            guard queue.sync(execute: { self.stream === scStream }) else {
                throw NSError(domain: "KiriCapture", code: 2, userInfo: [NSLocalizedDescriptionKey: "Capture stopped during startup"])
            }
        }
        catch {
            queue.sync { reset() }
            throw error
        }
    }

    public func stop() async {
        let previous = queue.sync { () -> SCStream? in
            let previous = stream
            reset()
            return previous
        }
        if let previous {
            do { try await previous.stopCapture() }
            catch { hostLog("[KiriHost] Capture stop failed: \(error)") }
        }
    }

    private func reset() {
        let now = Self.monotonicMicros()
        stream = nil
        streamConfig = nil
        audioEnabled = false
        audioConverter.reset()
        audioOpusEncoder.reset()
        displayID = kCGNullDirectDisplay
        isMirror = false
        latest = nil
        dirty = false
        inFlight = nil
        bitrateBps = 16_000_000
        recentLossTimestampsUs = []
        lastLossEventUs = now
        lastBitrateRampUs = now
        lastFeedbackStepDownUs = 0
        watchdogTimer?.cancel()
        watchdogTimer = nil
        captureTimer?.cancel()
        captureTimer = nil
        mismatchSince = nil
        if let session { VTCompressionSessionInvalidate(session) }
        session = nil
    }

    // Called on the capture queue. Release the framework stream explicitly;
    // reset alone would lose the only handle needed to stop it.
    private func failCapture() {
        let previous = stream
        let epoch = generation
        reset()
        if let previous { Task { try? await previous.stopCapture() } }
        onCaptureStopped?(epoch)
    }

    public func stream(_ stream: SCStream, didStopWithError error: Error) {
        let id = ObjectIdentifier(stream)
        queue.async {
            guard let current = self.stream, ObjectIdentifier(current) == id else { return }
            hostLog("[KiriHost] Capture stopped: \(error)")
            self.reset()
            self.onCaptureStopped?(self.generation)
        }
    }

    public func requestImmediateKeyframe() {
        queue.async {
            self.pendingForceIdr = true
            self.submitLatest()
        }
    }

    /// Serialize framework updates while closing the sample gate immediately.
    func setSystemAudioEnabled(_ enabled: Bool, token: UInt64) {
        queue.async {
            self.audioEnabled = enabled
            self.audioToken = token
            if !enabled {
                self.audioConverter.reset()
                self.audioOpusEncoder.reset()
            }
            guard let stream = self.stream, let config = self.streamConfig else { return }
            let previous = self.audioUpdate
            self.audioUpdate = Task {
                await previous?.value
                guard self.queue.sync(execute: {
                    self.stream === stream && self.audioToken == token && self.audioEnabled == enabled
                }) else { return }
                config.capturesAudio = enabled
                do { try await stream.updateConfiguration(config) }
                catch { hostLog("[KiriHost] System audio configuration failed: \(error)") }
            }
        }
    }

    public func updateBitrate(_ bps: Int) {
        queue.async {
            self.applyBitrateLocked(bps)
        }
    }

    /// AIMD congestion reaction called when the phone requests repeated IDRs (packet loss).
    public func notifyPacketLoss() {
        queue.async {
            let now = Self.monotonicMicros()
            self.lastLossEventUs = now
            self.lastBitrateRampUs = now
            self.recentLossTimestampsUs.removeAll { now &- $0 > 5_000_000 }
            self.recentLossTimestampsUs.append(now)
            if self.recentLossTimestampsUs.count >= 2 {
                let reduced = max(Self.minBitrateBps, Int(Double(self.bitrateBps) * 0.72))
                if reduced < self.bitrateBps {
                    self.applyBitrateLocked(reduced)
                    hostLog("[KiriHost] AIMD step down bitrate=\(reduced / 1_000_000)Mbps")
                }
                self.recentLossTimestampsUs.removeAll()
            }
        }
    }

    /// Proactive AIMD congestion control driven by receiver STREAM_FEEDBACK telemetry.
    public func applyReceiverFeedback(rttMs: UInt16, lossPermille: UInt16) {
        queue.async {
            let now = Self.monotonicMicros()
            if lossPermille >= 20 {
                self.lastLossEventUs = now
                self.lastBitrateRampUs = now
                guard now &- self.lastFeedbackStepDownUs >= 4_000_000 else { return }
                let reduced = max(Self.minBitrateBps, Int(Double(self.bitrateBps) * 0.80))
                if reduced < self.bitrateBps {
                    self.lastFeedbackStepDownUs = now
                    self.applyBitrateLocked(reduced)
                    hostLog("[KiriHost] Feedback AIMD step down (rtt=\(rttMs)ms loss=\(lossPermille)‰) bitrate=\(reduced / 1_000_000)Mbps")
                }
            } else if lossPermille == 0 && rttMs > 0 && rttMs <= 15 {
                guard self.bitrateBps < Self.lanMaxBitrateBps,
                      now &- self.lastLossEventUs >= 8_000_000,
                      now &- self.lastBitrateRampUs >= 8_000_000 else { return }
                self.lastBitrateRampUs = now
                let next = min(Self.lanMaxBitrateBps, self.bitrateBps + 1_500_000)
                if next > self.bitrateBps {
                    self.applyBitrateLocked(next)
                    hostLog("[KiriHost] Feedback AIMD LAN ramp (rtt=\(rttMs)ms) bitrate=\(next / 1_000_000)Mbps")
                }
            }
        }
    }

    private func applyBitrateLocked(_ bps: Int) {
        self.bitrateBps = max(1_500_000, min(60_000_000, bps))
        guard let session = self.session else { return }
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: self.bitrateBps))
        // Cap short-term IDR burst to 1.35x average bitrate so WAN links never see 250 KB keyframe spikes.
        let peakBytesPerSec = max(250_000, Int(Double(self.bitrateBps) / 8.0 * 1.35))
        let limits: [NSNumber] = [NSNumber(value: peakBytesPerSec), NSNumber(value: 1.0)]
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: limits as CFArray)
    }

    private func maybeRampBitrateLocked() {
        guard bitrateBps < Self.maxBitrateBps else { return }
        let now = Self.monotonicMicros()
        guard now &- lastLossEventUs >= 8_000_000, now &- lastBitrateRampUs >= 8_000_000 else { return }
        lastBitrateRampUs = now
        let next = min(Self.maxBitrateBps, bitrateBps + 1_500_000)
        if next > bitrateBps {
            applyBitrateLocked(next)
            hostLog("[KiriHost] AIMD step up bitrate=\(next / 1_000_000)Mbps")
        }
    }

    private func recreateEncoder(softwareFallback: Bool) throws {
        var newSession: VTCompressionSession?
        let codec: CMVideoCodecType = useHEVC ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264
        var encoderSpec: [CFString: Any] = [:]
        if !softwareFallback {
            encoderSpec[kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder] = kCFBooleanTrue
        } else {
            encoderSpec[kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder] = kCFBooleanFalse
        }

        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: Int32(width),
            height: Int32(height),
            codecType: codec,
            encoderSpecification: encoderSpec as CFDictionary,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: nil,
            refcon: nil,
            compressionSessionOut: &newSession
        )
        guard status == noErr, let enc = newSession else {
            throw NSError(domain: "KiriEncoder", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "VTCompressionSessionCreate failed (\(status))"])
        }

        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality, value: kCFBooleanTrue)
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: fps))
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bitrateBps))
        let peakBytesPerSec = max(250_000, Int(Double(bitrateBps) / 8.0 * 1.35))
        let limits: [NSNumber] = [NSNumber(value: peakBytesPerSec), NSNumber(value: 1.0)]
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_DataRateLimits, value: limits as CFArray)
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: fps * 5))
        if useHEVC {
            VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_HEVC_Main_AutoLevel)
        } else {
            VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_High_AutoLevel)
        }
        VTSessionSetProperty(enc, key: kVTCompressionPropertyKey_MaxFrameDelayCount, value: NSNumber(value: 0))
        let result = VTCompressionSessionPrepareToEncodeFrames(enc)
        guard result == noErr else {
            VTCompressionSessionInvalidate(enc)
            throw NSError(domain: "KiriEncoder", code: Int(result))
        }
        if let old = session { VTCompressionSessionInvalidate(old) }
        session = enc
        pendingForceIdr = true
        onEncoderStatusChange?(softwareFallback ? "SW HEVC (watchdog)" : (useHEVC ? "HEVC (hardware preferred)" : "H.264 (hardware preferred)"))
    }

    public func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        if type == .audio {
            guard stream === self.stream, audioEnabled else { return }
            do {
                for pcmPacket in try audioConverter.convert(sampleBuffer) {
                    for encoded in audioOpusEncoder.encode(pcmPacket) {
                        onSystemAudio?(encoded, generation, layoutRev, audioToken)
                    }
                }
            } catch { hostLog("[KiriHost] System audio conversion failed: \(error)") }
            return
        }
        guard type == .screen, stream === self.stream, sampleBuffer.isValid,
              let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
              let status = attachments.first?[.status] as? Int, status == SCFrameStatus.complete.rawValue,
              let pixel = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let actualWidth = CVPixelBufferGetWidth(pixel), actualHeight = CVPixelBufferGetHeight(pixel)
        guard actualWidth == width, actualHeight == height else {
            if !loggedDimensionMismatch {
                hostLog("[KiriHost] Capture dimensions mismatch rev=\(layoutRev) expected=\(width)x\(height) actual=\(actualWidth)x\(actualHeight)")
                loggedDimensionMismatch = true
            }
            if mismatchSince == nil {
                mismatchSince = .now()
                let timer = DispatchSource.makeTimerSource(queue: queue)
                timer.schedule(deadline: .now() + 2)
                timer.setEventHandler { [weak self] in
                    guard let self, self.mismatchSince != nil else { return }
                    self.failCapture()
                }
                captureTimer?.cancel()
                captureTimer = timer
                timer.resume()
            }
            return
        }
        mismatchSince = nil
        captureTimer?.cancel()
        captureTimer = nil
        if latest == nil { hostLog("[KiriHost] First capture rev=\(layoutRev) \(width)x\(height)") }
        latest = pixel
        dirty = true
        submitLatest()
    }

    private func submitLatest() {
        guard inFlight == nil, dirty || pendingForceIdr, let pixel = latest, let session else { return }
        guard CGDisplayIsActive(displayID) != 0, (self.isMirror || CGDisplayIsInMirrorSet(displayID) == 0) else {
            hostLog("[KiriHost] Virtual display inactive or mirrored, stopping video")
            failCapture()
            return
        }
        let force = pendingForceIdr
        dirty = false
        pendingForceIdr = false
        frameSeq &+= 1
        let seq = frameSeq, rev = layoutRev, epoch = generation, hevc = useHEVC
        inFlight = seq
        lastPTS = max(lastPTS + 1, Int64(Self.monotonicMicros()))
        let pts = CMTime(value: lastPTS, timescale: 1_000_000)
        var props: CFDictionary?
        if force { props = [kVTEncodeFrameOptionKey_ForceKeyFrame: kCFBooleanTrue] as CFDictionary }

        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 1.5)
        timer.setEventHandler { [weak self] in
            guard let self, self.inFlight == seq, self.watchdogTimer != nil else { return }
            hostLog("[KiriHost] Encoder stalled rev=\(rev) seq=\(seq)")
            self.watchdogTimer?.cancel()
            self.watchdogTimer = nil
            self.inFlight = nil
            guard !self.usedSoftwareFallback else {
                self.failCapture()
                return
            }
            self.usedSoftwareFallback = true
            do {
                try self.recreateEncoder(softwareFallback: true)
                self.submitLatest()
            } catch {
                hostLog("[KiriHost] Encoder recovery failed: \(error)")
                self.failCapture()
            }
        }
        watchdogTimer = timer
        timer.resume()

        let result = VTCompressionSessionEncodeFrame(
            session, imageBuffer: pixel, presentationTimeStamp: pts, duration: .invalid,
            frameProperties: props, infoFlagsOut: nil
        ) { [weak self] status, _, sample in
            guard let self else { return }
            let output = sample.flatMap { Self.extractAnnexB(from: $0, isHEVC: hevc) }
            self.queue.async {
                guard self.generation == epoch, self.inFlight == seq, self.watchdogTimer != nil else { return }
                self.watchdogTimer?.cancel()
                self.watchdogTimer = nil
                guard status == noErr, let (bytes, key) = output, !bytes.isEmpty, !force || key,
                      let send = self.onEncodedFrame else {
                    hostLog("[KiriHost] Encode/output failed rev=\(rev) seq=\(seq) status=\(status) force=\(force)")
                    self.finish(seq, success: false)
                    return
                }
                if !self.loggedEncode {
                    hostLog("[KiriHost] First encode rev=\(rev) seq=\(seq) bytes=\(bytes.count) key=\(key)")
                    self.loggedEncode = true
                }
                let unit = EncodedUnit(annexB: bytes, isHEVC: hevc, isKeyframe: key, isSettledStill: false,
                                       generation: epoch, layoutRev: rev, frameSeq: seq, timestampUs: UInt64(pts.value))
                send(unit) { success in
                    self.queue.async { self.finish(seq, success: success) }
                }
            }
        }
        if result != noErr {
            watchdogTimer?.cancel()
            watchdogTimer = nil
            hostLog("[KiriHost] Encode submission failed rev=\(rev) seq=\(seq) status=\(result)")
            finish(seq, success: false)
        }
    }

    private func finish(_ seq: UInt32, success: Bool) {
        guard inFlight == seq else { return }
        if success {
            inFlight = nil
            maybeRampBitrateLocked()
            submitLatest()
        } else {
            // A failed frame can invalidate subsequent deltas. Retry the newest
            // surface as an IDR, even when SCK has gone idle.
            pendingForceIdr = true
            queue.asyncAfter(deadline: .now() + .milliseconds(100)) {
                guard self.inFlight == seq else { return }
                self.inFlight = nil
                self.submitLatest()
            }
        }
    }

    /// Converts AVCC/HVCC length-prefixed VideoToolbox sample buffer into Annex-B start-code stream (ready for Android MediaCodec).
    public static func extractAnnexB(from sampleBuffer: CMSampleBuffer, isHEVC: Bool) -> (Data, Bool)? {
        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return nil }
        let startCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]
        var isKeyframe = true
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]],
           let first = attachments.first,
           let notSync = first[kCMSampleAttachmentKey_NotSync] as? Bool {
            isKeyframe = !notSync
        }

        var out = Data()
        if isKeyframe, let fmt = CMSampleBufferGetFormatDescription(sampleBuffer) {
            if isHEVC {
                var count = 0
                CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fmt, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
                for idx in 0..<count {
                    var ptr: UnsafePointer<UInt8>?
                    var size = 0
                    if CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fmt, parameterSetIndex: idx, parameterSetPointerOut: &ptr, parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let ptr {
                        out.append(contentsOf: startCode)
                        out.append(ptr, count: size)
                    }
                }
            } else {
                var count = 0
                CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
                for idx in 0..<count {
                    var ptr: UnsafePointer<UInt8>?
                    var size = 0
                    if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: idx, parameterSetPointerOut: &ptr, parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let ptr {
                        out.append(contentsOf: startCode)
                        out.append(ptr, count: size)
                    }
                }
            }
        }

        var totalLen = 0
        var dataPtr: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(dataBuffer, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &totalLen, dataPointerOut: &dataPtr) == kCMBlockBufferNoErr,
              let base = dataPtr else { return nil }

        var offset = 0
        while offset + 4 <= totalLen {
            var nalLenBE: UInt32 = 0
            memcpy(&nalLenBE, base.advanced(by: offset), 4)
            let nalLen = Int(UInt32(bigEndian: nalLenBE))
            offset += 4
            guard nalLen > 0, offset + nalLen <= totalLen else { return nil }
            out.append(contentsOf: startCode)
            out.append(UnsafeRawPointer(base.advanced(by: offset)).assumingMemoryBound(to: UInt8.self), count: nalLen)
            offset += nalLen
        }
        guard offset == totalLen, totalLen > 0 else { return nil }
        return (out, isKeyframe)
    }

    public static func monotonicMicros() -> UInt64 {
        DispatchTime.now().uptimeNanoseconds / 1_000
    }
}