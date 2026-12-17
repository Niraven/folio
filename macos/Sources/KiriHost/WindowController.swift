import Foundation
import AppKit
import CoreGraphics
import Darwin

public struct WindowEntry: Codable, Sendable {
    public let windowID: UInt32
    public let pid: Int32
    public let appName: String
    public let bundleID: String
    public let title: String
    public let onTargetDisplay: Bool
}

public struct WindowSnapshot: Codable, Sendable {
    public let frontmostBundleID: String
    public let frontmostAppName: String
    public let windows: [WindowEntry]
}

/// Enumerates open macOS windows and moves a single selected window onto Kiri's virtual display
/// via Accessibility (AXUIElement) without pulling unrelated Spaces.
public final class WindowController: @unchecked Sendable {
    public init() {}

    private static func isOnTarget(_ window: CGRect, target: CGRect) -> Bool {
        guard !window.isEmpty, !target.isEmpty else { return false }
        if target.contains(CGPoint(x: window.midX, y: window.midY)) { return true }
        let overlap = window.intersection(target)
        return !overlap.isEmpty && overlap.width * overlap.height >= window.width * window.height / 2
    }

    public func listWindows(targetDisplayID: CGDirectDisplayID) -> WindowSnapshot {
        let targetBounds = targetDisplayID != kCGNullDirectDisplay && CGDisplayIsActive(targetDisplayID) != 0 ? CGDisplayBounds(targetDisplayID) : .null
        let front = NSWorkspace.shared.frontmostApplication
        let frontBundle = front?.bundleIdentifier ?? ""
        let frontName = front?.localizedName ?? ""

        let visible = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]] ?? []
        let rawList = visible
        var entries: [WindowEntry] = []
        var seen = Set<UInt32>()

        for info in rawList {
            guard let layer = info[kCGWindowLayer as String] as? Int, layer == 0,
                  let wid = info[kCGWindowNumber as String] as? UInt32,
                  let pid = info[kCGWindowOwnerPID as String] as? Int32,
                  let appName = info[kCGWindowOwnerName as String] as? String,
                  pid != ProcessInfo.processInfo.processIdentifier
            else { continue }

            guard seen.insert(wid).inserted else { continue }
            let title = (info[kCGWindowName as String] as? String) ?? ""
            guard let bDict = info[kCGWindowBounds as String] as? [String: CGFloat],
                  let w = bDict["Width"], let h = bDict["Height"], w >= 120, h >= 80
            else { continue }

            let x = bDict["X"] ?? 0
            let y = bDict["Y"] ?? 0
            let rect = CGRect(x: x, y: y, width: w, height: h)
            let onScreen = (info[kCGWindowIsOnscreen as String] as? Bool) == true
            let onTarget = onScreen && Self.isOnTarget(rect, target: targetBounds)
            let app = NSRunningApplication(processIdentifier: pid)
            entries.append(WindowEntry(
                windowID: wid,
                pid: pid,
                appName: String(appName.prefix(64)),
                bundleID: String((app?.bundleIdentifier ?? "").prefix(64)),
                title: String((title.isEmpty ? appName : title).prefix(64)),
                onTargetDisplay: onTarget
            ))
        }

        entries.sort {
            let a = $0.pid == front?.processIdentifier, b = $1.pid == front?.processIdentifier
            if a != b { return a }
            if $0.onTargetDisplay != $1.onTargetDisplay { return $0.onTargetDisplay }
            return $0.windowID < $1.windowID
        }
        var selected = Array(entries.prefix(24))
        func snapshot() -> WindowSnapshot {
            WindowSnapshot(frontmostBundleID: String(frontBundle.prefix(64)),
                           frontmostAppName: String(frontName.prefix(64)), windows: selected)
        }
        while !selected.isEmpty, (try? JSONEncoder().encode(snapshot()).count) ?? Int.max > 32_768 {
            selected.removeLast()
        }
        return snapshot()
    }

    /// Moves and fits the single chosen window cleanly onto the target virtual display using AXUIElement.
    @discardableResult
    public func bringWindowToDisplay(windowID: UInt32, targetDisplayID: CGDirectDisplayID, mirror: Bool) async -> Bool {
        guard AXIsProcessTrusted(), targetDisplayID != kCGNullDirectDisplay,
              CGDisplayIsActive(targetDisplayID) != 0 else { return false }
        let target = CGDisplayBounds(targetDisplayID)
        guard target.width > 320, target.height > 240 else { return false }
        let rawList = CGWindowListCopyWindowInfo([.optionAll, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]] ?? []
        guard let info = rawList.first(where: { ($0[kCGWindowNumber as String] as? UInt32) == windowID }),
              let pid = info[kCGWindowOwnerPID as String] as? Int32 else { return false }
        let axApp = AXUIElementCreateApplication(pid)
        AXUIElementSetMessagingTimeout(axApp, 1.5)
        // Never infer identity from AX order, title, or geometry.
        typealias GetWindowID = @convention(c) (AXUIElement, UnsafeMutablePointer<CGWindowID>) -> AXError
        guard let symbol = dlsym(dlopen(nil, RTLD_LAZY), "_AXUIElementGetWindow") else { return false }
        let getWindowID = unsafeBitCast(symbol, to: GetWindowID.self)
        var windowsRef: CFTypeRef?
        guard AXUIElementCopyAttributeValue(axApp, kAXWindowsAttribute as CFString, &windowsRef) == .success,
              let axWindows = windowsRef as? [AXUIElement] else { return false }
        let matches = axWindows.filter { element in
            var id: CGWindowID = 0
            return getWindowID(element, &id) == .success && id == windowID
        }
        guard matches.count == 1, let axWin = matches.first else { return false }
        var minimized: CFTypeRef?
        if AXUIElementCopyAttributeValue(axWin, kAXMinimizedAttribute as CFString, &minimized) == .success,
           let isMinimized = minimized as? Bool, isMinimized,
           AXUIElementSetAttributeValue(axWin, kAXMinimizedAttribute as CFString, kCFBooleanFalse) != .success { return false }
        if mirror {
            _ = NSRunningApplication(processIdentifier: pid)?.activate(options: [])
            return AXUIElementPerformAction(axWin, kAXRaiseAction as CFString) == .success
        }
        var origin = CGPoint(x: target.minX + 12, y: target.minY + 32)
        var size = CGSize(width: target.width - 24, height: target.height - 64)
        guard let posVal = AXValueCreate(.cgPoint, &origin), let sizeVal = AXValueCreate(.cgSize, &size) else { return false }
        // Reapply position after resizing to overcome clamping on the old display.
        _ = AXUIElementSetAttributeValue(axWin, kAXPositionAttribute as CFString, posVal)
        guard AXUIElementSetAttributeValue(axWin, kAXSizeAttribute as CFString, sizeVal) == .success,
              AXUIElementSetAttributeValue(axWin, kAXPositionAttribute as CFString, posVal) == .success else { return false }
        _ = NSRunningApplication(processIdentifier: pid)?.activate(options: [])
        guard AXUIElementPerformAction(axWin, kAXRaiseAction as CFString) == .success else { return false }
        for _ in 0..<6 {
            try? await Task.sleep(for: .milliseconds(100))
            var posRef: CFTypeRef?, sizeRef: CFTypeRef?
            guard AXUIElementCopyAttributeValue(axWin, kAXPositionAttribute as CFString, &posRef) == .success,
                  AXUIElementCopyAttributeValue(axWin, kAXSizeAttribute as CFString, &sizeRef) == .success,
                  let posRef, let sizeRef, CFGetTypeID(posRef) == AXValueGetTypeID(), CFGetTypeID(sizeRef) == AXValueGetTypeID() else { continue }
            var actualOrigin = CGPoint.zero, actualSize = CGSize.zero
            if AXValueGetValue(posRef as! AXValue, .cgPoint, &actualOrigin),
               AXValueGetValue(sizeRef as! AXValue, .cgSize, &actualSize),
               Self.isOnTarget(CGRect(origin: actualOrigin, size: actualSize), target: target) { return true }
        }
        return false
    }
}