import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins
import Darwin
import Foundation

@MainActor
enum PhonePairing {
    private static let domain = "dev.folio.host.pairing"
    private static let key = "ApprovedPhoneTailscaleIPv4"

    static func approvedPhone(macIP: TailscaleIPv4?) -> TailscaleIPv4? {
        // A pinned build never uses or updates the generic build's saved phone.
        if let pinnedPhoneIP { return TailscaleIPv4(pinnedPhoneIP) }
        guard let defaults = UserDefaults(suiteName: domain) else { return nil }
        if let saved = defaults.persistentDomain(forName: domain)?[key] as? String,
           let phone = TailscaleIPv4(saved), phone != macIP { return phone }

        let alert = NSAlert()
        alert.messageText = "Enter your phone’s Tailscale IPv4"
        let hint = macIP.map { "Mac IP hint: \($0.value). Verify it in Tailscale." }
            ?? "Mac IP hint unavailable. Check Tailscale on this Mac."
        let instructions = "Use the phone IP hint in Android Folio if shown. Verify the exact address in Tailscale on the phone before allowing it. Do not enter this Mac’s IP.\n\n\(hint)"
        alert.informativeText = instructions
        alert.addButton(withTitle: "Allow This Phone")
        let cancel = alert.addButton(withTitle: "Cancel")
        cancel.keyEquivalent = "\u{1b}"
        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 280, height: 24))
        field.setAccessibilityLabel("Phone Tailscale IPv4")
        alert.accessoryView = field
        alert.window.initialFirstResponder = field
        NSApplication.shared.activate(ignoringOtherApps: true)
        while alert.runModal() == .alertFirstButtonReturn {
            if let phone = TailscaleIPv4(field.stringValue), phone != macIP {
                defaults.set(phone.value, forKey: key)
                return phone
            }
            alert.informativeText = "Enter the phone’s exact Tailscale IPv4, not the Mac’s.\n\n\(instructions)"
        }
        return nil
    }

    static func forget() {
        UserDefaults(suiteName: domain)?.removeObject(forKey: key)
    }
}

// A tunnel address in the Tailscale range is only a hint. Omit ambiguous hints.
func macTailscaleHint() -> TailscaleIPv4? {
    var head: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&head) == 0, let first = head else { return nil }
    defer { freeifaddrs(head) }
    var cursor: UnsafeMutablePointer<ifaddrs>? = first
    var candidates: Set<TailscaleIPv4> = []
    while let pointer = cursor {
        let interface = pointer.pointee
        cursor = interface.ifa_next
        guard let name = interface.ifa_name, String(cString: name).hasPrefix("utun"),
              let address = interface.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
              (Int32(interface.ifa_flags) & IFF_UP) != 0 else { continue }
        var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        guard getnameinfo(address, socklen_t(address.pointee.sa_len), &buffer, socklen_t(buffer.count),
                          nil, 0, NI_NUMERICHOST) == 0 else { continue }
        let text = String(decoding: buffer.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self)
        if let ip = TailscaleIPv4(text) { candidates.insert(ip) }
    }
    return candidates.count == 1 ? candidates.first : nil
}

func macIPQRCode(_ ip: TailscaleIPv4) -> CGImage? {
    let filter = CIFilter.qrCodeGenerator()
    filter.message = Data(ip.value.utf8)
    filter.correctionLevel = "M"
    guard let code = filter.outputImage else { return nil }
    // Give scanners an opaque white quiet zone of at least four modules.
    let bounds = code.extent.insetBy(dx: -4, dy: -4)
    let padded = code.composited(over: CIImage(color: CIColor(red: 1, green: 1, blue: 1)).cropped(to: bounds))
    let scaled = padded.samplingNearest().transformed(by: CGAffineTransform(scaleX: 8, y: 8))
    return CIContext().createCGImage(scaled, from: scaled.extent)
}

func pairingSelfTest() {
    for value in ["100.64.0.0", "100.127.255.255", "100.81.2.30"] {
        guard let ip = TailscaleIPv4(value), let qr = macIPQRCode(ip) else {
            preconditionFailure("Valid address rejected or QR not rendered")
        }
        let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                  options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        let decoded = detector?.features(in: CIImage(cgImage: qr)).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
        precondition(decoded == [value], "QR did not decode to the exact address")
    }
    for value in ["", "100.63.255.255", "100.128.0.0", "100.64.0.256", "100.64.0.01", "100.64.0.1\n",
                  " 100.64.0.1", "100.64.0.1:7710", "100.64..1", "100.64.0.１", "100.64.0.+1",
                  "::ffff:100.64.0.1", "127.0.0.1", "192.168.1.1", "localhost"] {
        precondition(TailscaleIPv4(value) == nil, "Invalid address accepted")
    }
    if let pinnedPhoneIP { precondition(TailscaleIPv4(pinnedPhoneIP) != nil, "Invalid baked-in phone address") }
    print("Folio pairing self-test passed (no UI or transport started)")
}
