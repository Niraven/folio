import AppKit
import ApplicationServices
import Combine
import CoreGraphics
import CoreImage
import CoreImage.CIFilterBuiltins
import Foundation
import SwiftUI

import KiriProtocol

// MARK: - MenuBarController
//
// Native SwiftUI menu-bar status panel for the Kiri macOS host.
//
// Design contract
// ---------------
//   * Palette (fixed): obsidian #07090D surface, porcelain #F3F5F8 text, cobalt #4169E1 accent.
//     No other hues are used anywhere in this file.
//   * Reads TCC state without prompting. The host owns permission requests and polling.
//   * Never owns the transport, the display, the encoder, or the agent. State is pushed in
//     via `set…` methods; user intent is pushed out via `KiriAgentActions`.
//
// Integration (parent, in main.swift — do not duplicate this inside the controller)
// --------------------------------------------------------------------------------
//   1. Create + install once, from the main thread, after NSApplication exists:
//
//          let menuBar = MenuBarController.installOnMainThread(actions: .init(
//              onPause:  { transport.sendControl(ControlFrame(type: .agentPause)) },
//              onResume: { transport.sendControl(ControlFrame(type: .agentState)) },
//              onStop:   { transport.sendControl(ControlFrame(type: .agentStop)) }
//          ))
//
//      or, when already on the main actor: `let menuBar = MenuBarController(); menuBar.install()`.
//
//   2. Replace `dispatchMain()` with `NSApplication.shared.run()` so the status item can take
//      clicks. `install()` already sets the accessory activation policy.
//
//   3. Push host state from any thread/queue (the setters hop to the main actor internally):
//
//          menuBar.setConnection(live: true, peerName: "Paired phone", latencyMs: 12)
//          menuBar.setConnection(live: false)                     // onClientDisconnected
//          menuBar.setDisplay(widthPx: 1840, heightPx: 1684, scale: 2.0, isVirtual: true)
//          menuBar.setEncoder("HW HEVC")                           // onEncoderStatusChange
//          menuBar.setAgentState(.stopped)                         // after agentStopAck
//
//   4. Call `menuBar.uninstall()` on teardown.

// MARK: - Palette

/// The only three colors allowed in the Kiri host surfaces.
enum KiriPalette {
    static let obsidianHex: UInt32 = 0x0B0C0E
    static let porcelainHex: UInt32 = 0xF2F3F5
    static let cobaltHex: UInt32 = 0x4169E1

    static let obsidian = Color(hex: KiriPalette.obsidianHex)
    static let porcelain = Color(hex: KiriPalette.porcelainHex)
    static let cobalt = Color(hex: KiriPalette.cobaltHex)

    static func nsColor(hex: UInt32, alpha: CGFloat = 1.0) -> NSColor {
        NSColor(
            srgbRed: CGFloat((hex >> 16) & 0xFF) / 255.0,
            green: CGFloat((hex >> 8) & 0xFF) / 255.0,
            blue: CGFloat(hex & 0xFF) / 255.0,
            alpha: alpha
        )
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255.0,
            green: Double((hex >> 8) & 0xFF) / 255.0,
            blue: Double(hex & 0xFF) / 255.0,
            opacity: 1.0
        )
    }
}

// MARK: - Public state value types

/// Whether a client is currently attached.
public enum KiriConnectionState: Sendable, Equatable {
    case offline
    case live(peerName: String?, latencyMs: Int?)

    public var isLive: Bool {
        if case .live = self { return true }
        return false
    }
}

/// Geometry currently driven by `VirtualDisplayManager`.
public struct KiriDisplayState: Sendable, Equatable {
    public var widthPx: Int
    public var heightPx: Int
    public var scale: Double
    public var isVirtual: Bool

    public init(widthPx: Int, heightPx: Int, scale: Double, isVirtual: Bool) {
        self.widthPx = widthPx
        self.heightPx = heightPx
        self.scale = scale
        self.isVirtual = isVirtual
    }
}

/// Host-side agent lifecycle as shown in the panel and driven by the pause/stop controls.
public enum KiriAgentState: String, Sendable, Equatable, CaseIterable {
    case running
    case paused
    case stopped
}

/// Pairing payload rendered as a QR code. Always `kiri://pair?host=…&port=7710`.
public struct KiriPairing: Sendable, Equatable {
    public var host: String
    public var port: UInt16

    public init(host: String, port: UInt16 = KiriWire.controlPort) {
        self.host = host
        self.port = port
    }

    /// `kiri://pair?host=<host>&port=<port>` — the URI handed to the Android client.
    public var uri: String {
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-_")
        let escapedHost = host.addingPercentEncoding(withAllowedCharacters: allowed) ?? host
        return "kiri://pair?host=\(escapedHost)&port=\(port)"
    }

    /// Best-effort LAN address of this Mac, preferring Wi-Fi/Ethernet over tunnels and bridges.
    public static func localLAN(port: UInt16 = KiriWire.controlPort) -> KiriPairing {
        KiriPairing(host: preferredLANAddress(), port: port)
    }

    public static func preferredLANAddress() -> String {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return "127.0.0.1" }
        defer { freeifaddrs(head) }

        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let pointer = cursor {
            let interface = pointer.pointee
            cursor = interface.ifa_next
            guard let address = interface.ifa_addr else { continue }
            guard address.pointee.sa_family == UInt8(AF_INET) else { continue }
            let flags = Int32(interface.ifa_flags)
            guard (flags & IFF_UP) != 0, (flags & IFF_LOOPBACK) == 0 else { continue }
            var hostBuffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = getnameinfo(
                address,
                socklen_t(address.pointee.sa_len),
                &hostBuffer,
                socklen_t(hostBuffer.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            guard result == 0 else { continue }
            let ip = String(decoding: hostBuffer.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self)
            let parts = ip.split(separator: ".")
            if parts.count == 4, parts[0] == "100", (64...127).contains(Int(parts[1]) ?? 0) { return ip }
        }
        return "127.0.0.1"
    }
}

/// Read-only TCC snapshot. Never prompts and never retries.
public struct KiriPermissions: Sendable, Equatable {
    public var screenRecording: Bool
    public var accessibility: Bool

    public init(screenRecording: Bool, accessibility: Bool) {
        self.screenRecording = screenRecording
        self.accessibility = accessibility
    }

    public static func current() -> KiriPermissions {
        KiriPermissions(
            screenRecording: CGPreflightScreenCaptureAccess(),
            accessibility: AXIsProcessTrusted()
        )
    }

    public var allGranted: Bool { screenRecording && accessibility }
}

/// User intent from the panel. Stored handlers are called on the main actor.
public struct KiriAgentActions: Sendable {
    public var onPause: (@Sendable () -> Void)?
    public var onResume: (@Sendable () -> Void)?
    public var onStop: (@Sendable () -> Void)?

    public init(
        onPause: (@Sendable () -> Void)? = nil,
        onResume: (@Sendable () -> Void)? = nil,
        onStop: (@Sendable () -> Void)? = nil
    ) {
        self.onPause = onPause
        self.onResume = onResume
        self.onStop = onStop
    }
}

// MARK: - Presentational helpers

private enum KiriPanelMetrics {
    static let width: CGFloat = 320
    static let horizontalPadding: CGFloat = 16
    static let qrPointSize: CGFloat = 84
}

extension KiriDisplayState {
    var resolutionText: String {
        "\(widthPx) × \(heightPx) @\(KiriDisplayState.scaleText(scale))"
    }

    var kindText: String {
        isVirtual ? "Virtual display" : "Built-in display mirror"
    }

    static func scaleText(_ scale: Double) -> String {
        let rounded = (scale * 10).rounded() / 10
        if abs(rounded - rounded.rounded()) < 0.05 {
            return "\(Int(rounded.rounded()))×"
        }
        return String(format: "%.1f×", rounded)
    }
}

extension KiriConnectionState {
    var valueText: String {
        switch self {
        case .offline:
            return "Offline"
        case .live(_, let latencyMs):
            if let latencyMs { return "Live · \(latencyMs) ms" }
            return "Live"
        }
    }

    var chipText: String {
        isLive ? "LIVE" : "OFFLINE"
    }

    var subtitleText: String {
        switch self {
        case .offline:
            return "Waiting for a paired device"
        case .live(let peerName, _):
            let peer = (peerName?.isEmpty == false) ? (peerName ?? "") : "Device connected"
            return "\(peer) · TCP \(KiriWire.controlPort) · UDP \(KiriWire.mediaPort)"
        }
    }
}

extension KiriAgentState {
    var displayLabel: String {
        switch self {
        case .running: return "Running"
        case .paused: return "Paused"
        case .stopped: return "Stopped"
        }
    }
}

// MARK: - Observable model

@MainActor
final class KiriStatusModel: ObservableObject {
    @Published var connection: KiriConnectionState = .offline
    @Published var display: KiriDisplayState? = nil
    @Published var encoder: String = "Idle"
    @Published var agent: KiriAgentState = .stopped
    @Published var pairing: KiriPairing = .localLAN()
    @Published var permissions = KiriPermissions(screenRecording: false, accessibility: false)

    var actions = KiriAgentActions()

    /// Single non-prompting read, performed when the panel opens (and when the app
    /// re-activates while the panel is visible). No timers, no retries.
    func refreshPermissions() {
        permissions = KiriPermissions.current()
    }

    func openScreenRecordingSettings() {
        KiriSystemSettings.open(anchor: "Privacy_ScreenCapture")
    }

    func openAccessibilitySettings() {
        KiriSystemSettings.open(anchor: "Privacy_Accessibility")
    }

    func pauseAgent() {
        actions.onPause?()
        agent = .paused
    }

    func resumeAgent() {
        actions.onResume?()
        agent = .running
    }

    func stopAgent() {
        actions.onStop?()
        agent = .stopped
    }
}

@MainActor
private enum KiriSystemSettings {
    static func open(anchor: String) {
        let candidates = [
            "x-apple.systempreferences:com.apple.preference.security?\(anchor)",
            "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?\(anchor)",
            "x-apple.systempreferences:com.apple.preference.security",
        ]
        for raw in candidates {
            if let url = URL(string: raw), NSWorkspace.shared.open(url) { return }
        }
    }
}

// MARK: - QR rendering

enum KiriQRCodeRenderer {
    /// Renders `payload` with CIQRCodeGenerator: obsidian modules on a porcelain ground with a
    /// 4-module quiet zone so every Android scanner sees a spec-compliant code.
    static func image(
        for payload: String,
        pointSize: CGFloat,
        modulePixels: Int = 10,
        quietZoneModules: Int = 4
    ) -> NSImage? {
        guard let data = payload.data(using: .utf8), !data.isEmpty else { return nil }

        let generator = CIFilter.qrCodeGenerator()
        generator.message = data
        generator.correctionLevel = "M"
        guard let base = generator.outputImage else { return nil }

        let tint = CIFilter.falseColor()
        tint.inputImage = base
        tint.color0 = CIColor(
            red: CGFloat((KiriPalette.obsidianHex >> 16) & 0xFF) / 255.0,
            green: CGFloat((KiriPalette.obsidianHex >> 8) & 0xFF) / 255.0,
            blue: CGFloat(KiriPalette.obsidianHex & 0xFF) / 255.0,
            alpha: 1.0
        )
        tint.color1 = CIColor(
            red: CGFloat((KiriPalette.porcelainHex >> 16) & 0xFF) / 255.0,
            green: CGFloat((KiriPalette.porcelainHex >> 8) & 0xFF) / 255.0,
            blue: CGFloat(KiriPalette.porcelainHex & 0xFF) / 255.0,
            alpha: 1.0
        )
        guard let tinted = tint.outputImage else { return nil }

        let scaled = tinted.transformed(
            by: CGAffineTransform(scaleX: CGFloat(max(1, modulePixels)), y: CGFloat(max(1, modulePixels)))
        )
        let ciContext = CIContext(options: [.useSoftwareRenderer: false])
        guard let coreImage = ciContext.createCGImage(scaled, from: scaled.extent) else { return nil }

        let coreSide = coreImage.width
        let quiet = max(0, quietZoneModules) * max(1, modulePixels)
        let totalSide = coreSide + quiet * 2
        guard let colorSpace = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(
                  data: nil,
                  width: totalSide,
                  height: totalSide,
                  bitsPerComponent: 8,
                  bytesPerRow: 0,
                  space: colorSpace,
                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
              )
        else { return nil }

        context.setFillColor(KiriPalette.nsColor(hex: KiriPalette.porcelainHex).cgColor)
        context.fill(CGRect(x: 0, y: 0, width: CGFloat(totalSide), height: CGFloat(totalSide)))
        context.interpolationQuality = .none
        context.draw(
            coreImage,
            in: CGRect(x: CGFloat(quiet), y: CGFloat(quiet), width: CGFloat(coreSide), height: CGFloat(coreSide))
        )
        guard let padded = context.makeImage() else { return nil }

        return NSImage(cgImage: padded, size: NSSize(width: pointSize, height: pointSize))
    }
}

// MARK: - MenuBarController

@MainActor
public final class MenuBarController {
    private let model: KiriStatusModel
    private var statusItem: NSStatusItem?
    private var popover: NSPopover?
    private var activationObserver: NSObjectProtocol?
    private var screenRecordingAlert: NSAlert?
    private lazy var runningStatusImage: NSImage? = {
        let size = NSSize(width: 18, height: 18)
        let image = NSImage(size: size)
        for pixels in [18, 36] {
            guard let url = Bundle.main.url(forResource: "MenuBarTemplate-\(pixels)", withExtension: "png"),
                  let data = try? Data(contentsOf: url),
                  let rep = NSBitmapImageRep(data: data) else { return nil }
            rep.size = size
            image.addRepresentation(rep)
        }
        return image
    }()

    public init() {
        self.model = KiriStatusModel()
    }

    /// Creates and installs the controller in one call, for hosts whose `run()` loop is
    /// nonisolated but known to be on the main thread. Precondition: main thread.
    @discardableResult
    public nonisolated static func installOnMainThread(
        actions: KiriAgentActions = KiriAgentActions(),
        pairingHost: String? = nil
    ) -> MenuBarController {
        precondition(Thread.isMainThread, "MenuBarController.installOnMainThread must run on the main thread")
        return MainActor.assumeIsolated {
            let controller = MenuBarController()
            controller.setActions(actions)
            if let pairingHost {
                controller.setPairingHost(pairingHost)
            }
            controller.install()
            return controller
        }
    }

    // MARK: Lifecycle (main actor)

    /// Builds the status item and its SwiftUI popover. Idempotent.
    public func install() {
        guard statusItem == nil else { return }

        let app = NSApplication.shared
        _ = app.setActivationPolicy(.accessory)

        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = item.button {
            button.target = self
            button.action = #selector(handleStatusItemClick)
            _ = button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        }
        statusItem = item
        refreshStatusItemChrome()

        let pop = NSPopover()
        pop.behavior = .transient
        pop.animates = true

        let host = NSHostingController(rootView: KiriStatusPanel(model: model))
        host.sizingOptions = [.preferredContentSize]
        pop.contentViewController = host
        pop.contentSize = NSSize(width: KiriPanelMetrics.width, height: 460)

        if let dark = NSAppearance(named: .darkAqua) {
            pop.appearance = dark
            host.view.appearance = dark
        }

        popover = pop

        // Permissions are re-read only while the panel is open and only on app activation:
        // this is an event, not a poll, and it never raises a TCC request.
        activationObserver = NotificationCenter.default.addObserver(
            forName: NSApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.popover?.isShown == true else { return }
                self.model.refreshPermissions()
            }
        }
    }

    /// Tears the status item down and drops the popover.
    public func uninstall() {
        dismissScreenRecordingSetup()
        if let activationObserver {
            NotificationCenter.default.removeObserver(activationObserver)
        }
        activationObserver = nil
        popover?.close()
        popover = nil
        if let statusItem {
            NSStatusBar.system.removeStatusItem(statusItem)
        }
        statusItem = nil
    }

    public var isInstalled: Bool { statusItem != nil }

    public var isPanelVisible: Bool { popover?.isShown ?? false }

    public func showPanel() {
        guard let button = statusItem?.button, let popover else { return }
        model.refreshPermissions()
        NSApplication.shared.activate(ignoringOtherApps: true)
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
    }

    public func hidePanel() {
        popover?.close()
    }

    public func togglePanel() {
        if isPanelVisible { hidePanel() } else { showPanel() }
    }

    func showScreenRecordingSetup() {
        guard screenRecordingAlert == nil else { return }
        let alert = NSAlert()
        alert.messageText = "Allow Screen Recording for Folio"
        alert.informativeText = """
            In System Settings, turn on Folio under Privacy & Security → Screen & System Audio Recording. \
            Folio checks for access without showing another system prompt.
            """
        let settings = alert.addButton(withTitle: "Open System Settings")
        settings.target = self
        settings.action = #selector(openScreenRecordingSetup)
        let later = alert.addButton(withTitle: "Not Now")
        later.target = self
        later.action = #selector(dismissScreenRecordingSetup)
        screenRecordingAlert = alert
        alert.layout()
        alert.window.center()
        alert.window.orderFrontRegardless()
    }

    func screenRecordingGranted() {
        dismissScreenRecordingSetup()
        model.permissions.screenRecording = true
    }

    @objc private func openScreenRecordingSetup() {
        dismissScreenRecordingSetup()
        model.openScreenRecordingSettings()
    }

    @objc private func dismissScreenRecordingSetup() {
        screenRecordingAlert?.window.orderOut(nil)
        screenRecordingAlert = nil
    }

    // MARK: State input (callable from any thread/queue)

    public nonisolated func setConnection(_ state: KiriConnectionState) {
        apply { $0.connection = state }
    }

    public nonisolated func setConnection(live: Bool, peerName: String? = nil, latencyMs: Int? = nil) {
        apply { model in
            model.connection = live ? .live(peerName: peerName, latencyMs: latencyMs) : .offline
        }
    }

    public nonisolated func setDisplay(_ state: KiriDisplayState?) {
        apply { $0.display = state }
    }

    public nonisolated func setDisplay(widthPx: Int, heightPx: Int, scale: Double, isVirtual: Bool) {
        apply { model in
            model.display = KiriDisplayState(
                widthPx: widthPx,
                heightPx: heightPx,
                scale: scale,
                isVirtual: isVirtual
            )
        }
    }

    /// Feed this from `CaptureEncodePipeline.onEncoderStatusChange` ("HW HEVC", "SW HEVC (watchdog)").
    public nonisolated func setEncoder(_ description: String) {
        apply { $0.encoder = description }
    }

    public nonisolated func setAgentState(_ state: KiriAgentState) {
        apply { $0.agent = state }
    }

    public nonisolated func setPairingHost(_ host: String, port: UInt16 = KiriWire.controlPort) {
        apply { $0.pairing = KiriPairing(host: host, port: port) }
    }

    public nonisolated func setPairing(_ pairing: KiriPairing) {
        apply { $0.pairing = pairing }
    }

    public nonisolated func setActions(_ actions: KiriAgentActions) {
        apply { $0.actions = actions }
    }

    // MARK: Internals

    private nonisolated func apply(_ change: @escaping @Sendable @MainActor (KiriStatusModel) -> Void) {
        let model = self.model
        if Thread.isMainThread {
            MainActor.assumeIsolated {
                change(model)
                self.refreshStatusItemChrome()
            }
        } else {
            Task { @MainActor in
                change(model)
                self.refreshStatusItemChrome()
            }
        }
    }

    private func refreshStatusItemChrome() {
        guard let button = statusItem?.button else { return }

        let symbolName: String
        switch model.agent {
        case .stopped:
            symbolName = "stop.circle.fill"
        case .paused:
            symbolName = "pause.circle.fill"
        case .running:
            symbolName = model.connection.isLive ? "rectangle.on.rectangle" : "rectangle.slash"
        }

        let runningImage = model.agent == .running ? runningStatusImage : nil
        if let image = runningImage ?? NSImage(systemSymbolName: symbolName, accessibilityDescription: "Folio") {
            image.isTemplate = true
            button.imagePosition = .imageOnly
            button.image = image
            button.title = ""
        } else {
            button.imagePosition = .noImage
            button.image = nil
            button.title = "Folio"
        }
        button.alphaValue = runningImage != nil && !model.connection.isLive ? 0.55 : 1
        let status = "\(model.connection.valueText) · \(model.agent.displayLabel)"
        button.toolTip = status
        button.setAccessibilityLabel("Folio: \(status)")
    }

    @objc private func handleStatusItemClick() {
        togglePanel()
    }
}

// MARK: - Panel root

struct KiriStatusPanel: View {
    @ObservedObject var model: KiriStatusModel

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            KiriPanelHeader(model: model)
            Rectangle()
                .fill(KiriPalette.porcelain.opacity(0.10))
                .frame(height: 1)

            VStack(alignment: .leading, spacing: 16) {
                KiriSessionSection(model: model)
                KiriPermissionsSection(model: model)
                KiriPairingSection(model: model)
                KiriAgentSection(model: model)
            }
            .padding(.horizontal, KiriPanelMetrics.horizontalPadding)
            .padding(.vertical, 14)
        }
        .frame(width: KiriPanelMetrics.width, alignment: .leading)
        .background(KiriPalette.obsidian)
        .preferredColorScheme(.dark)
        .onAppear { model.refreshPermissions() }
    }
}

struct KiriPanelHeader: View {
    @ObservedObject var model: KiriStatusModel

    private var dotColor: Color {
        switch model.agent {
        case .stopped:
            return KiriPalette.porcelain.opacity(0.30)
        case .paused:
            return KiriPalette.porcelain.opacity(0.75)
        case .running:
            return model.connection.isLive ? KiriPalette.cobalt : KiriPalette.porcelain.opacity(0.30)
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .center, spacing: 9) {
                Circle()
                    .fill(dotColor)
                    .frame(width: 8, height: 8)
                Text("Folio")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(KiriPalette.porcelain)
                Spacer(minLength: 8)
                KiriStatusChip(title: model.connection.chipText, isActive: model.connection.isLive)
            }
            Text(model.connection.subtitleText)
                .font(.system(size: 10.5))
                .foregroundStyle(KiriPalette.porcelain.opacity(0.50))
                .lineLimit(1)
                .truncationMode(.tail)
        }
        .padding(.horizontal, KiriPanelMetrics.horizontalPadding)
        .padding(.top, 14)
        .padding(.bottom, 12)
    }
}

struct KiriStatusChip: View {
    let title: String
    let isActive: Bool

    var body: some View {
        Text(title)
            .font(.system(size: 9, weight: .bold))
            .tracking(0.6)
            .foregroundStyle(isActive ? KiriPalette.porcelain : KiriPalette.porcelain.opacity(0.55))
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background {
                Capsule().fill(isActive ? KiriPalette.cobalt : Color.clear)
            }
            .overlay {
                Capsule().strokeBorder(
                    KiriPalette.porcelain.opacity(isActive ? 0.0 : 0.18),
                    lineWidth: 1
                )
            }
    }
}

struct KiriSectionTitle: View {
    let text: String

    var body: some View {
        Text(text.uppercased())
            .font(.system(size: 9.5, weight: .semibold))
            .tracking(0.9)
            .foregroundStyle(KiriPalette.porcelain.opacity(0.42))
    }
}

struct KiriMetricRow: View {
    let label: String
    let value: String
    var detail: String? = nil
    var monospacedValue: Bool = false

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(label)
                    .font(.system(size: 11.5))
                    .foregroundStyle(KiriPalette.porcelain.opacity(0.62))
                Spacer(minLength: 8)
                Text(value)
                    .font(.system(size: 11.5, weight: .medium, design: monospacedValue ? .monospaced : .default))
                    .foregroundStyle(KiriPalette.porcelain)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }
            if let detail {
                Text(detail)
                    .font(.system(size: 10))
                    .foregroundStyle(KiriPalette.porcelain.opacity(0.38))
                    .lineLimit(1)
            }
        }
    }
}

struct KiriSessionSection: View {
    @ObservedObject var model: KiriStatusModel

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            KiriSectionTitle(text: "Session")
            KiriMetricRow(
                label: "Live connection",
                value: model.connection.valueText,
                monospacedValue: true
            )
            KiriMetricRow(
                label: "Transport",
                value: "TCP \(KiriWire.controlPort) · UDP \(KiriWire.mediaPort)",
                monospacedValue: true
            )
            KiriMetricRow(
                label: "Display",
                value: model.display?.resolutionText ?? "Not configured",
                detail: model.display?.kindText,
                monospacedValue: true
            )
            KiriMetricRow(
                label: "Encoder",
                value: model.encoder
            )
        }
    }
}

struct KiriPermissionsSection: View {
    @ObservedObject var model: KiriStatusModel

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            KiriSectionTitle(text: "Permissions")
            KiriPermissionPill(title: "Screen Recording", isGranted: model.permissions.screenRecording) {
                model.openScreenRecordingSettings()
            }
            KiriPermissionPill(title: "Accessibility", isGranted: model.permissions.accessibility) {
                model.openAccessibilitySettings()
            }
            Text("Screen Recording access is checked while Folio is running.")
                .font(.system(size: 9.5))
                .foregroundStyle(KiriPalette.porcelain.opacity(0.32))
        }
    }
}

struct KiriPermissionPill: View {
    let title: String
    let isGranted: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Circle()
                    .fill(isGranted ? KiriPalette.cobalt : KiriPalette.porcelain.opacity(0.28))
                    .frame(width: 6, height: 6)
                Text(title)
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(KiriPalette.porcelain)
                Spacer(minLength: 6)
                Text(isGranted ? "Granted" : "Open Settings")
                    .font(.system(size: 10, weight: isGranted ? .regular : .semibold))
                    .foregroundStyle(isGranted ? KiriPalette.porcelain.opacity(0.45) : KiriPalette.cobalt)
                Image(systemName: "arrow.up.forward.app")
                    .font(.system(size: 9, weight: .semibold))
                    .foregroundStyle(KiriPalette.porcelain.opacity(isGranted ? 0.25 : 0.60))
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background {
                Capsule().fill(KiriPalette.porcelain.opacity(isGranted ? 0.06 : 0.03))
            }
            .overlay {
                Capsule().strokeBorder(
                    KiriPalette.porcelain.opacity(isGranted ? 0.10 : 0.20),
                    lineWidth: 1
                )
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(title) permission")
    }
}

struct KiriPairingSection: View {
    @ObservedObject var model: KiriStatusModel

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            KiriSectionTitle(text: "Pair device")
            HStack(alignment: .top, spacing: 12) {
                KiriQRCodeView(payload: model.pairing.uri, pointSize: KiriPanelMetrics.qrPointSize)
                VStack(alignment: .leading, spacing: 5) {
                    Text("Scan with the Folio app")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(KiriPalette.porcelain)
                    Text(model.pairing.uri)
                        .font(.system(size: 9, design: .monospaced))
                        .foregroundStyle(KiriPalette.porcelain.opacity(0.50))
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                    Text("Same Wi-Fi as this Mac")
                        .font(.system(size: 9.5))
                        .foregroundStyle(KiriPalette.porcelain.opacity(0.32))
                }
                Spacer(minLength: 0)
            }
        }
    }
}

struct KiriQRCodeView: View {
    let payload: String
    let pointSize: CGFloat

    @State private var image: NSImage? = nil

    init(payload: String, pointSize: CGFloat) {
        self.payload = payload
        self.pointSize = pointSize
    }

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(KiriPalette.porcelain)
            if let image {
                Image(nsImage: image)
                    .interpolation(.none)
                    .resizable()
                    .frame(width: pointSize, height: pointSize)
            } else {
                Image(systemName: "qrcode")
                    .font(.system(size: pointSize * 0.4))
                    .foregroundStyle(KiriPalette.obsidian.opacity(0.55))
            }
        }
        .frame(width: pointSize, height: pointSize)
        .overlay {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .strokeBorder(KiriPalette.cobalt.opacity(0.45), lineWidth: 1)
        }
        .onAppear { regenerate() }
        .onChange(of: payload) { _, _ in regenerate() }
        .accessibilityLabel("Folio pairing QR code")
    }

    private func regenerate() {
        image = KiriQRCodeRenderer.image(for: payload, pointSize: pointSize)
    }
}

struct KiriAgentSection: View {
    @ObservedObject var model: KiriStatusModel

    private var dotColor: Color {
        switch model.agent {
        case .running: return KiriPalette.cobalt
        case .paused: return KiriPalette.porcelain.opacity(0.75)
        case .stopped: return KiriPalette.porcelain.opacity(0.30)
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            KiriSectionTitle(text: "Agent")
            HStack(spacing: 8) {
                Circle()
                    .fill(dotColor)
                    .frame(width: 6, height: 6)
                Text(model.agent.displayLabel)
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(KiriPalette.porcelain)
                Spacer(minLength: 8)
                KiriActionButton(
                    title: model.agent == .running ? "Pause" : "Resume",
                    emphasis: .primary,
                    isEnabled: model.agent == .running ? model.actions.onPause != nil : model.actions.onResume != nil
                ) {
                    if model.agent == .running {
                        model.pauseAgent()
                    } else {
                        model.resumeAgent()
                    }
                }
                KiriActionButton(
                    title: "Stop",
                    emphasis: .quiet,
                    isEnabled: model.agent != .stopped
                ) {
                    model.stopAgent()
                }
            }
        }
    }
}

struct KiriActionButton: View {
    enum Emphasis: Equatable {
        case primary
        case quiet
    }

    let title: String
    var emphasis: Emphasis = .quiet
    var isEnabled: Bool = true
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 10.5, weight: .semibold))
                .foregroundStyle(emphasis == .primary ? KiriPalette.porcelain : KiriPalette.porcelain.opacity(0.85))
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background {
                    Capsule().fill(emphasis == .primary ? KiriPalette.cobalt : Color.clear)
                }
                .overlay {
                    Capsule().strokeBorder(
                        emphasis == .primary ? Color.clear : KiriPalette.porcelain.opacity(0.22),
                        lineWidth: 1
                    )
                }
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .opacity(isEnabled ? 1.0 : 0.4)
    }
}