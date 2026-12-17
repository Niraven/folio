import Foundation
import CoreGraphics
import ObjectiveC

/// Only the display created by this instance is eligible for capture.
@MainActor
final class VirtualDisplayManager {
    private var virtualDisplay: NSObject?
    private(set) var displayID = kCGNullDirectDisplay
    private var applied: (width: Int, height: Int, refresh: Double, hiDPI: Bool)?

    enum Failure: Error { case unavailable, unsupportedMode, invalidDisplay }

    func reset() {
        virtualDisplay = nil
        displayID = kCGNullDirectDisplay
        applied = nil
    }

    // Only use exact 2x modes: rounding odd dimensions would distort the aspect
    // or change the requested framebuffer. Small inputs remain native resolution.
    nonisolated static func prefersHiDPI(width: Int, height: Int) -> Bool {
        width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0 &&
        min(width, height) / 2 >= 640
    }

    private func matchesMode(_ id: CGDirectDisplayID, width: Int, height: Int, hiDPI: Bool) -> Bool {
        guard id != kCGNullDirectDisplay, CGDisplayIsOnline(id) != 0,
              CGDisplayIsInMirrorSet(id) == 0, let mode = CGDisplayCopyDisplayMode(id) else { return false }
        let factor = hiDPI ? 2 : 1
        return mode.pixelWidth == width && mode.pixelHeight == height &&
            mode.width == width / factor && mode.height == height / factor
    }

    func configure(widthPx: Int, heightPx: Int, scale: Double, refreshHz: Double) throws -> CGDirectDisplayID {
        guard (1...3840).contains(widthPx), (1...3840).contains(heightPx),
              scale.isFinite, scale > 0, refreshHz.isFinite, refreshHz > 0 else { throw Failure.unavailable }
        if let previous = applied, previous.width == widthPx, previous.height == heightPx,
           previous.refresh == refreshHz, virtualDisplay != nil,
           matchesMode(displayID, width: widthPx, height: heightPx, hiDPI: previous.hiDPI) {
            return displayID
        }
        displayID = kCGNullDirectDisplay
        applied = nil
        guard let displayClass = NSClassFromString("CGVirtualDisplay"),
              let modeClass = NSClassFromString("CGVirtualDisplayMode"),
              let settings = Self.makeObject("CGVirtualDisplaySettings") else { throw Failure.unavailable }

        if virtualDisplay == nil {
            guard let desc = Self.makeObject("CGVirtualDisplayDescriptor"),
                  ["setName:", "setVendorID:", "setProductID:", "setSerialNum:",
                   "setMaxPixelsWide:", "setMaxPixelsHigh:", "setSizeInMillimeters:"].allSatisfy({
                       desc.responds(to: NSSelectorFromString($0))
                   }) else { throw Failure.unavailable }
            desc.setValue("Folio Display", forKey: "name")
            desc.setValue(NSNumber(value: 0x4B49), forKey: "vendorID")
            desc.setValue(NSNumber(value: 0x5249), forKey: "productID")
            desc.setValue(NSNumber(value: 0x2026), forKey: "serialNum")
            desc.setValue(NSNumber(value: 3840), forKey: "maxPixelsWide")
            desc.setValue(NSNumber(value: 3840), forKey: "maxPixelsHigh")
            let mm = NSSize(width: max(80, Double(widthPx) / (scale * 5)),
                            height: max(80, Double(heightPx) / (scale * 5)))
            desc.setValue(NSValue(size: mm), forKey: "sizeInMillimeters")
            if desc.responds(to: NSSelectorFromString("setDispatchQueue:")) {
                desc.setValue(DispatchQueue.main, forKey: "dispatchQueue")
            } else if desc.responds(to: NSSelectorFromString("setQueue:")) {
                desc.setValue(DispatchQueue.main, forKey: "queue")
            }

            let sel = NSSelectorFromString("initWithDescriptor:")
            guard let method = class_getInstanceMethod(displayClass, sel),
                  let obj = Self.allocate(displayClass) else { throw Failure.unavailable }
            typealias Init = @convention(c) (Object, Selector, AnyObject) -> Object?
            let initialize = unsafeBitCast(method_getImplementation(method), to: Init.self)
            virtualDisplay = initialize(obj, sel, desc)?.takeRetainedValue() as? NSObject
        }

        let modeSel = NSSelectorFromString("initWithWidth:height:refreshRate:")
        let applySel = NSSelectorFromString("applySettings:")
        guard let display = virtualDisplay, display.responds(to: NSSelectorFromString("displayID")),
              let applyMethod = class_getInstanceMethod(displayClass, applySel),
              settings.responds(to: NSSelectorFromString("setModes:")),
              let method = class_getInstanceMethod(modeClass, modeSel),
              let obj = Self.allocate(modeClass) else { throw Failure.unavailable }
        typealias InitMode = @convention(c) (Object, Selector, UInt, UInt, Double) -> Object?
        let initialize = unsafeBitCast(method_getImplementation(method), to: InitMode.self)
        guard let mode = initialize(obj, modeSel, UInt(widthPx), UInt(heightPx), refreshHz)?.takeRetainedValue()
        else { throw Failure.unsupportedMode }
        settings.setValue([mode], forKey: "modes")

        // applySettings: returns a scalar BOOL. NSObject.perform would treat it as an object.
        typealias Apply = @convention(c) (AnyObject, Selector, AnyObject) -> Bool
        let apply = unsafeBitCast(method_getImplementation(applyMethod), to: Apply.self)
        let canSetHiDPI = settings.responds(to: NSSelectorFromString("setHiDPI:"))
        let tryHiDPI = canSetHiDPI && Self.prefersHiDPI(width: widthPx, height: heightPx)
        if canSetHiDPI { settings.setValue(NSNumber(value: tryHiDPI ? 1 : 0), forKey: "hiDPI") }
        var firstApplied = apply(display, applySel, settings)
        var attemptedNative = !tryHiDPI
        if tryHiDPI && !firstApplied {
            settings.setValue(NSNumber(value: 0), forKey: "hiDPI")
            firstApplied = apply(display, applySel, settings)
            attemptedNative = true
        }
        guard let id = (display.value(forKey: "displayID") as? NSNumber)?.uint32Value,
              id != kCGNullDirectDisplay, CGDisplayIsInMirrorSet(id) == 0 else { throw Failure.invalidDisplay }
        var verified = false
        if tryHiDPI && !attemptedNative {
            if firstApplied {
                verified = matchesMode(id, width: widthPx, height: heightPx, hiDPI: true)
                if !verified, let modes = CGDisplayCopyAllDisplayModes(id, nil) as? [CGDisplayMode],
                   let wanted = modes.first(where: {
                       $0.width == widthPx / 2 && $0.height == heightPx / 2 &&
                       $0.pixelWidth == widthPx && $0.pixelHeight == heightPx
                   }) {
                    // Only configure the virtual display owned by this instance.
                    _ = CGDisplaySetDisplayMode(id, wanted, nil)
                    verified = matchesMode(id, width: widthPx, height: heightPx, hiDPI: true)
                }
            }
        }
        let hiDPI = verified
        if !verified {
            if canSetHiDPI { settings.setValue(NSNumber(value: 0), forKey: "hiDPI") }
            guard (attemptedNative ? firstApplied : apply(display, applySel, settings)),
                  matchesMode(id, width: widthPx, height: heightPx, hiDPI: false) else {
                throw Failure.unsupportedMode
            }
        }
        applied = (widthPx, heightPx, refreshHz, hiDPI)
        displayID = id
        return id
    }

    // Keep +alloc unmanaged until the designated initializer consumes it.
    private typealias Object = Unmanaged<AnyObject>
    private static func allocate(_ cls: AnyClass) -> Object? {
        let sel = NSSelectorFromString("alloc")
        guard let method = class_getClassMethod(cls, sel) else { return nil }
        typealias Alloc = @convention(c) (AnyClass, Selector) -> Object?
        return unsafeBitCast(method_getImplementation(method), to: Alloc.self)(cls, sel)
    }

    private static func makeObject(_ name: String) -> NSObject? {
        let sel = NSSelectorFromString("init")
        guard let cls = NSClassFromString(name), let method = class_getInstanceMethod(cls, sel),
              let obj = allocate(cls) else { return nil }
        typealias Init = @convention(c) (Object, Selector) -> Object?
        let initialize = unsafeBitCast(method_getImplementation(method), to: Init.self)
        return initialize(obj, sel)?.takeRetainedValue() as? NSObject
    }
}