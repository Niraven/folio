import Foundation
import CoreAudio

let folioUID = "dev.folio.audio.microphone"

struct LiveAudio {
    var rendered: UInt64?
    private var first: UInt64 = 0, last: UInt64 = 0, frames = 0
    mutating func accept(_ now: UInt64) {
        if frames == 0 || now - last > 120_000 { first = now; frames = 0 }
        last = now; frames += 1
    }
    func ready(_ now: UInt64, holding: Bool = false) -> Bool {
        guard let rendered, frames > 0 else { return false }
        // Only the default route gets hysteresis. Capture and mix always use the strict gate.
        if holding { return now < last + idleUs && now < rendered + idleUs }
        return frames >= 5 && last - first >= 80_000 && now <= last + 120_000 &&
            now <= rendered + 120_000
    }
}

// All transitions run on the receiver thread. Persist before changing anything.
struct InputRoute {
    var previous: String?
    let read: () -> String?
    let save: (String?) -> Bool
    let set: (String, String) -> Void
    var suppressed = false
    var baseline: String?
    mutating func update(_ active: Bool) {
        guard let current = read() else { return }
        if let previous {
            if current == folioUID {
                guard !active else { return }
                set(previous, folioUID)
                guard read() == previous else { return }
            } else { suppressed = true }
            if save(nil) { self.previous = nil }
            return
        }
        guard active, !suppressed else { return }
        guard current != folioUID, baseline == nil || baseline == current else { suppressed = true; return }
        guard save(current) else { return }
        previous = current
        guard read() == current else { suppressed = true; return }
        set(folioUID, current)
    }
}

enum Hardware {
    static let system = AudioObjectID(kAudioObjectSystemObject)
    static func address(_ selector: UInt32) -> AudioObjectPropertyAddress {
        .init(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
    }
    static func number(_ id: UInt32, _ selector: UInt32) -> UInt32? {
        var a = address(selector), size: UInt32 = 4, value: UInt32 = 0
        return AudioObjectGetPropertyData(id, &a, 0, nil, &size, &value) == noErr ? value : nil
    }
    static func uid(_ id: UInt32) -> String? {
        var a = address(kAudioDevicePropertyDeviceUID), size = UInt32(MemoryLayout<CFString>.size)
        var value: Unmanaged<CFString>?
        guard id != 0, AudioObjectGetPropertyData(id, &a, 0, nil, &size, &value) == noErr,
              let text = value?.takeRetainedValue() as String?, !text.isEmpty else { return nil }
        return text
    }
    static func devices() -> [UInt32] {
        var a = address(kAudioHardwarePropertyDevices), size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(system, &a, 0, nil, &size) == noErr, size > 0 else { return [] }
        var ids = [UInt32](repeating: 0, count: Int(size)/4)
        guard AudioObjectGetPropertyData(system, &a, 0, nil, &size, &ids) == noErr else { return [] }
        return ids
    }
    static func current() -> String? { number(system, kAudioHardwarePropertyDefaultInputDevice).flatMap(uid) }
    static func select(_ target: String, expected: String) {
        guard var id = devices().first(where: { uid($0) == target }),
              number(id, kAudioDevicePropertyDeviceIsAlive) == 1, current() == expected else { return }
        var a = address(kAudioHardwarePropertyDefaultInputDevice)
        if AudioObjectSetPropertyData(system, &a, 0, nil, 4, &id) != noErr { hostLog("Input change failed") }
    }
}

// One writer across the agent, manual launches and the EOF recovery helper.
func openRoute() throws -> InputRoute {
    let fm = FileManager.default
    let folder = try fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        .appendingPathComponent("dev.folio.micbridge")
    try fm.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    let fd = open(folder.appendingPathComponent("lock").path, O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0o600)
    guard fd >= 0, flock(fd, LOCK_EX | LOCK_NB) == 0 else { exit(1) } // held until exit
    let file = folder.appendingPathComponent("previous-input.json")
    let saved = fm.fileExists(atPath: file.path) ? try JSONDecoder().decode(String?.self, from: Data(contentsOf: file)) : nil
    return InputRoute(previous: saved, read: Hardware.current, save: { value in
        do { try JSONEncoder().encode(value).write(to: file, options: .atomic); return true }
        catch { hostLog("Cannot save input recovery state"); return false }
    }, set: Hardware.select)
}

func watchdog() throws -> Process {
    let child = Process()
    child.executableURL = Bundle.main.executableURL
    child.arguments = ["--recover-on-eof"]
    child.standardInput = Pipe()
    try child.run()
    return child
}
