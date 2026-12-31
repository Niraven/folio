import Foundation
import ApplicationServices
import CoreGraphics
import KiriProtocol

// MARK: - Ownership and verdicts

/// Who is driving a given input event.
///
/// Kiri has exactly one privileged path into macOS: this injector. Human input (phone
/// pointer, key, scroll) and agent input (the localhost loop) both enter here, and both
/// are revision locked. The only thing ownership buys is arbitration: a human event can
/// preempt an agent event, never the other way around.
public enum InputOwner: Sendable, Equatable {
    case human
    case agent
}

/// Which human surface produced a preemption.
public enum HumanInputKind: String, Sendable, Equatable {
    case pointer
    case scroll
    case pinch
    case key
}

/// Why the agent is currently paused.
public enum AgentPauseCause: Sendable, Equatable {
    /// A human touched a surface. Sticky until a human resumes.
    case humanInput(HumanInputKind)
    /// A human pressed pause (wire `agentPause`). Sticky until a human resumes.
    case humanRequest

    /// The reason carried inside a `computer.input.nack`.
    public var nackReason: InputNackReason {
        switch self {
        case .humanInput: return .humanPreemption
        case .humanRequest: return .agentPaused
        }
    }
}

/// Machine readable cause carried inside a refused agent input call.
///
/// `computer.input.nack` is the contract at the loop layer and is deliberately not a byte
/// on the Kiri wire: the transport carries pause, stop and stop ack, and nothing else.
public enum InputNackReason: String, Sendable, Equatable {
    /// A human touched the surface. The agent must re-observe before retrying.
    case humanPreemption = "human_preemption"
    /// A human pressed pause. Sticky until a human resumes.
    case agentPaused = "agent_paused"
    /// Positional input carried a layout revision older than the current one.
    case staleLayout = "stale_layout"
    /// The agent session was halted between two events of one logical command.
    case sessionHalted = "session_halted"
}

/// Result of a single input call.
public enum InputVerdict: Sendable, Equatable {
    case accepted
    case nacked(InputNackReason)

    public var isAccepted: Bool {
        if case .accepted = self { return true }
        return false
    }

    public var nackReason: InputNackReason? {
        if case let .nacked(reason) = self { return reason }
        return nil
    }
}

/// Delivered when a human event takes the machine back from the agent.
///
/// Fired outside the injector lock, on whichever thread posted the human event, exactly
/// once per pause transition (not once per touch).
public struct HumanPreemption: Sendable, Equatable {
    public var cause: AgentPauseCause
    public var releasedAgentButtons: Int
    public var releasedAgentKeys: Int
    public var cursorX: Double
    public var cursorY: Double

    public init(
        cause: AgentPauseCause,
        releasedAgentButtons: Int,
        releasedAgentKeys: Int,
        cursorX: Double,
        cursorY: Double
    ) {
        self.cause = cause
        self.releasedAgentButtons = releasedAgentButtons
        self.releasedAgentKeys = releasedAgentKeys
        self.cursorX = cursorX
        self.cursorY = cursorY
    }
}

/// Low-latency macOS input injector with zero-stuck-keys safety guarantee.
///
/// Tracks every depressed button and modifier per owner so fold transitions, backgrounding,
/// a 500 ms heartbeat miss, or a human preemption release exactly the input that is held and
/// never a blanket one. Posting happens inside the injector lock: the decision to refuse an
/// agent event and the posting of that event are one atomic step, so a human event cannot
/// land between "the agent was allowed" and "the agent pressed the button".
public final class InputInjector: @unchecked Sendable {
    private let lock = NSLock()

    private var displayBounds: CGRect = .zero
    private var currentCursor: CGPoint = .zero
    private var lastRelativeMoveTime: TimeInterval = 0
    private var scrollRemX: Double = 0
    private var scrollRemY: Double = 0
    private var lastScrollTime: TimeInterval = 0
    private var loggedMissingAccessibility = false
    private var lastLeftDown: (owner: InputOwner, time: TimeInterval, point: CGPoint, count: Int64)?
    private var layoutRev: UInt32 = 0
    private var pauseCause: AgentPauseCause?

    private struct SynthMod: Equatable {
        let keyCode: CGKeyCode
        let flag: CGEventFlags
        let deviceMask: UInt64
    }

    private var humanButtons: Set<HeldPointerButton> = []
    private var agentButtons: Set<HeldPointerButton> = []
    private var humanKeys: Set<CGKeyCode> = []
    private var agentKeys: Set<CGKeyCode> = []
    private var synthModsByKey: [CGKeyCode: [SynthMod]] = [:]
    private var agentSynthModsByKey: [CGKeyCode: [SynthMod]] = [:]
    private var activeFlags: CGEventFlags = []

    /// Invoked on the first human event that preempts the agent, outside the lock.
    ///
    /// `RealtimeAgentLoop` claims this slot when it is constructed and re-publishes it as
    /// `RealtimeAgentLoop.onPreemption`. Subscribe through the loop so there is one observer.
    public var onHumanPreemption: (@Sendable (HumanPreemption) -> Void)?

    public init() {}

    // MARK: - Geometry and revision lock

    public func updateDisplayBounds(for displayID: CGDirectDisplayID) {
        let bounds = CGDisplayBounds(displayID)
        lock.withLock {
            self.displayBounds = bounds
            if let location = CGEvent(source: nil)?.location, bounds.contains(location) {
                self.currentCursor = location
            } else if !bounds.contains(self.currentCursor) {
                self.currentCursor = CGPoint(x: bounds.midX, y: bounds.midY)
            }
        }
    }

    /// Revision lock shared by the human and agent paths. Call this next to
    /// `updateDisplayBounds(for:)` whenever the host adopts a new posture revision.
    public func updateLayoutRevision(_ rev: UInt32) {
        lock.withLock { self.layoutRev = rev }
    }

    public var currentLayoutRevision: UInt32 {
        lock.withLock { self.layoutRev }
    }

    /// Display bounds in points, used by the agent loop to accept pixel coordinates.
    public var boundsSnapshot: CGRect {
        lock.withLock { self.displayBounds }
    }

    public var cursorSnapshot: CGPoint {
        lock.withLock { self.currentCursor }
    }

    // MARK: - Agent pause state

    public var isAgentPaused: Bool {
        lock.withLock { self.pauseCause != nil }
    }

    public var activePauseCause: AgentPauseCause? {
        lock.withLock { self.pauseCause }
    }

    /// Human-initiated pause (wire `agentPause`, or a pause button in the deck).
    /// Sticky: nothing the agent can call clears it.
    public func pauseAgent() {
        lock.withLock {
            if self.pauseCause == nil { self.pauseCause = .humanRequest }
        }
    }

    /// Human-initiated resume. Deliberately absent from the agent HTTP surface: an agent that
    /// could resume itself would make human-wins unenforceable.
    public func resumeAgent() {
        lock.withLock { self.pauseCause = nil }
    }

    // MARK: - Held input summary

    public struct HeldSummary: Sendable, Equatable {
        public var agentButtons: Int
        public var agentKeys: Int
        public var humanButtons: Int
        public var humanKeys: Int
        public var isAgentPaused: Bool
        public var pauseCause: AgentPauseCause?
        public var layoutRev: UInt32
        public var cursorX: Double
        public var cursorY: Double
    }

    public var heldSummary: HeldSummary {
        lock.withLock {
            HeldSummary(
                agentButtons: self.agentButtons.count,
                agentKeys: self.agentKeys.count,
                humanButtons: self.humanButtons.count,
                humanKeys: self.humanKeys.count,
                isAgentPaused: self.pauseCause != nil,
                pauseCause: self.pauseCause,
                layoutRev: self.layoutRev,
                cursorX: Double(self.currentCursor.x),
                cursorY: Double(self.currentCursor.y)
            )
        }
    }

    // MARK: - Pointer

    /// Injects a pointer event. `origin` defaults to `.human`, so every existing call site on
    /// the client path keeps working unchanged and is treated as the human winning.
    ///
    /// - Parameters:
    ///   - requiredLayoutRev: when set, the event is refused with `.staleLayout` unless it
    ///     matches the current revision. The agent path always sets it; the human path keeps
    ///     its revision check in the host's control-frame handler.
    ///   - clickState: `NSEvent`-style click count. Zero infers left clicks from time and distance.
    @discardableResult
    public func injectPointer(
        _ ev: PointerEvent,
        origin: InputOwner = .human,
        requiredLayoutRev: UInt32? = nil,
        clickState: Int64 = 0
    ) -> InputVerdict {
        var preemption: HumanPreemption?
        let verdict = lock.withLock { () -> InputVerdict in
            if let required = requiredLayoutRev, required != self.layoutRev {
                return .nacked(.staleLayout)
            }
            if origin == .agent, let cause = self.pauseCause {
                return .nacked(cause.nackReason)
            }
            if origin == .human {
                preemption = self.engageHumanPreemptionLocked(kind: Self.humanKind(for: ev.kind))
            }
            self.applyPointerLocked(ev, origin: origin, clickState: clickState)
            return .accepted
        }
        if let preemption { onHumanPreemption?(preemption) }
        return verdict
    }

    // MARK: - Keyboard

    @discardableResult
    public func injectKey(
        keycode: UInt16,
        modifiers: UInt16 = 0,
        isDown: Bool,
        utf8Text: String? = nil,
        origin: InputOwner = .human,
        requiredLayoutRev: UInt32? = nil
    ) -> InputVerdict {
        var preemption: HumanPreemption?
        let verdict = lock.withLock { () -> InputVerdict in
            if let required = requiredLayoutRev, required != self.layoutRev {
                return .nacked(.staleLayout)
            }
            if origin == .agent, let cause = self.pauseCause {
                return .nacked(cause.nackReason)
            }
            if origin == .human {
                preemption = self.engageHumanPreemptionLocked(kind: .key)
            }
            self.applyKeyLocked(
                keycode: keycode,
                modifiers: modifiers,
                isDown: isDown,
                utf8Text: utf8Text,
                origin: origin
            )
            return .accepted
        }
        if let preemption { onHumanPreemption?(preemption) }
        return verdict
    }

    // MARK: - Release paths

    /// Safety release: clears every held mouse button and keyboard key for both owners.
    ///
    /// Used by the four existing release paths (revision change, disconnect, 500 ms heartbeat
    /// miss, client backgrounding). It does not change the agent pause state: an unrelated
    /// release must never silently resume a paused agent.
    public func releaseAll() {
        lock.withLock { self.releaseAllLocked() }
    }

    /// Releases only what the agent holds, leaving human modifiers and buttons alone.
    /// Returns the number of buttons and keys released.
    @discardableResult
    public func releaseAgentHeld() -> (buttons: Int, keys: Int) {
        lock.withLock { self.releaseAgentHeldLocked() }
    }

    // MARK: - Locked implementation

    private enum HeldPointerButton: Hashable, Sendable {
        case left
        case right
    }

    /// Flips the pause flag on the first human event and releases agent-held input first, so a
    /// human click never lands on top of an agent drag it did not authorize.
    private func engageHumanPreemptionLocked(kind: HumanInputKind) -> HumanPreemption? {
        let released = releaseAgentHeldLocked()
        guard pauseCause == nil else { return nil }
        pauseCause = .humanInput(kind)
        return HumanPreemption(
            cause: .humanInput(kind),
            releasedAgentButtons: released.buttons,
            releasedAgentKeys: released.keys,
            cursorX: Double(currentCursor.x),
            cursorY: Double(currentCursor.y)
        )
    }

    private func releaseAgentHeldLocked() -> (buttons: Int, keys: Int) {
        let buttons = agentButtons
        let keys = agentKeys
        let agentMods = agentSynthModsByKey.values.flatMap { $0 }
        agentButtons.removeAll()
        agentKeys.removeAll()
        agentSynthModsByKey.removeAll()
        if buttons.contains(.left) {
            postMouse(type: .leftMouseUp, at: currentCursor, button: .left, flags: [])
        }
        if buttons.contains(.right) {
            postMouse(type: .rightMouseUp, at: currentCursor, button: .right, flags: [])
        }
        for key in keys {
            if let up = CGEvent(keyboardEventSource: nil, virtualKey: key, keyDown: false) {
                up.post(tap: .cgSessionEventTap)
            }
        }
        releaseUnusedSynthModsLocked(agentMods)
        return (buttons.count, keys.count)
    }

    private func releaseAllLocked() {
        lastLeftDown = nil
        lastRelativeMoveTime = 0
        scrollRemX = 0
        scrollRemY = 0
        lastScrollTime = 0
        let buttons = humanButtons.union(agentButtons)
        let keys = humanKeys.union(agentKeys)
        let allSynthMods = synthModsByKey.values.flatMap { $0 } + agentSynthModsByKey.values.flatMap { $0 }
        humanButtons.removeAll()
        agentButtons.removeAll()
        humanKeys.removeAll()
        agentKeys.removeAll()
        synthModsByKey.removeAll()
        agentSynthModsByKey.removeAll()
        activeFlags = []
        if buttons.contains(.left) {
            postMouse(type: .leftMouseUp, at: currentCursor, button: .left, flags: [])
        }
        if buttons.contains(.right) {
            postMouse(type: .rightMouseUp, at: currentCursor, button: .right, flags: [])
        }
        for key in keys {
            if let up = CGEvent(keyboardEventSource: nil, virtualKey: key, keyDown: false) {
                up.post(tap: .cgSessionEventTap)
            }
        }
        releaseUnusedSynthModsLocked(allSynthMods)
    }

    private func releaseUnusedSynthModsLocked(_ candidates: [SynthMod]) {
        guard !candidates.isEmpty else { return }
        let stillActive = activeSynthModsLocked()
        let stillActiveCodes = Set(stillActive.map(\.keyCode))
        var seen: Set<CGKeyCode> = []
        let toRelease = candidates.reversed().filter { mod in
            guard !stillActiveCodes.contains(mod.keyCode),
                  !humanKeys.contains(mod.keyCode),
                  !agentKeys.contains(mod.keyCode),
                  seen.insert(mod.keyCode).inserted else { return false }
            return true
        }
        guard !toRelease.isEmpty else { return }
        var remainingRaw = stillActive.reduce(UInt64(0)) { $0 | $1.flag.rawValue | $1.deviceMask }
        for mod in toRelease {
            remainingRaw |= mod.flag.rawValue | mod.deviceMask
        }
        for mod in toRelease {
            remainingRaw &= ~(mod.flag.rawValue | mod.deviceMask)
            postFlagsChanged(virtualKey: mod.keyCode, flags: CGEventFlags(rawValue: remainingRaw))
        }
    }

    private func activeSynthModsLocked() -> [SynthMod] {
        var result: [SynthMod] = []
        var seen: Set<CGKeyCode> = []
        for mods in synthModsByKey.values {
            for mod in mods where seen.insert(mod.keyCode).inserted {
                result.append(mod)
            }
        }
        for mods in agentSynthModsByKey.values {
            for mod in mods where seen.insert(mod.keyCode).inserted {
                result.append(mod)
            }
        }
        return result
    }

    private func setButtonLocked(_ button: HeldPointerButton, down: Bool, owner: InputOwner) {
        switch (button, owner, down) {
        case (.left, .human, true): humanButtons.insert(.left)
        case (.left, .agent, true): agentButtons.insert(.left)
        case (.right, .human, true): humanButtons.insert(.right)
        case (.right, .agent, true): agentButtons.insert(.right)
        case (.left, .human, false): humanButtons.remove(.left)
        case (.left, .agent, false): agentButtons.remove(.left)
        case (.right, .human, false): humanButtons.remove(.right)
        case (.right, .agent, false): agentButtons.remove(.right)
        }
    }

    private func trackpadCursorLocked() -> CGPoint {
        guard let live = CGEvent(source: nil)?.location, displayBounds.contains(live) else { return currentCursor }
        return live
    }

    private func applyPointerLocked(_ ev: PointerEvent, origin: InputOwner, clickState: Int64) {
        let b = displayBounds
        let flags = Self.mapModifiers(ev.modifiers)
        activeFlags = flags

        let explicit = ev.xNorm >= 0 && ev.yNorm >= 0
        let maxX = max(b.minX, b.maxX - 1)
        let maxY = max(b.minY, b.maxY - 1)
        let point: CGPoint
        if ev.kind == .moveRelative {
            let now = ProcessInfo.processInfo.systemUptime
            let start = (now - lastRelativeMoveTime > 0.12) ? trackpadCursorLocked() : currentCursor
            lastRelativeMoveTime = now
            let nx = min(maxX, max(b.minX, start.x + CGFloat(ev.dx)))
            let ny = min(maxY, max(b.minY, start.y + CGFloat(ev.dy)))
            point = CGPoint(x: nx, y: ny)
        } else if !explicit {
            point = (ProcessInfo.processInfo.systemUptime - lastRelativeMoveTime > 0.12)
                ? trackpadCursorLocked()
                : currentCursor
        } else {
            let rawX = b.minX + CGFloat(max(0, min(1, ev.xNorm))) * b.width
            let rawY = b.minY + CGFloat(max(0, min(1, ev.yNorm))) * b.height
            let nx = min(maxX, max(b.minX, rawX))
            let ny = min(maxY, max(b.minY, rawY))
            point = CGPoint(x: nx, y: ny)
        }
        if explicit && (ev.kind == .leftDown || ev.kind == .rightDown),
           point != currentCursor || CGEvent(source: nil)?.location != point {
            postMouse(type: .mouseMoved, at: point, button: .left, flags: flags)
        }
        currentCursor = point

        switch ev.kind {
        case .moveAbsolute, .moveRelative:
            let leftDragging = humanButtons.contains(.left) || agentButtons.contains(.left)
            let rightDragging = humanButtons.contains(.right) || agentButtons.contains(.right)
            let moveType: CGEventType
            let moveButton: CGMouseButton
            if leftDragging {
                moveType = .leftMouseDragged
                moveButton = .left
            } else if rightDragging {
                moveType = .rightMouseDragged
                moveButton = .right
            } else {
                moveType = .mouseMoved
                moveButton = .left
            }
            let dxInt: Int64 = ev.kind == .moveRelative ? Int64(ev.dx.rounded()) : 0
            let dyInt: Int64 = ev.kind == .moveRelative ? Int64(ev.dy.rounded()) : 0
            postMouse(
                type: moveType,
                at: point,
                button: moveButton,
                flags: flags,
                deltaX: dxInt,
                deltaY: dyInt
            )
        case .leftDown:
            let now = ProcessInfo.processInfo.systemUptime
            var count = clickState == 0 ? 1 : clickState
            if clickState == 0, let last = lastLeftDown, last.owner == origin,
               now - last.time <= 0.45, hypot(point.x - last.point.x, point.y - last.point.y) <= 6 {
                count = min(3, last.count + 1)
            }
            lastLeftDown = (origin, now, point, count)
            setButtonLocked(.left, down: true, owner: origin)
            postMouse(type: .leftMouseDown, at: point, button: .left, flags: flags, clickState: count)
        case .leftUp:
            let count = clickState == 0 ? (lastLeftDown?.count ?? 1) : clickState
            setButtonLocked(.left, down: false, owner: origin)
            postMouse(type: .leftMouseUp, at: point, button: .left, flags: flags, clickState: count)
        case .rightDown:
            lastLeftDown = nil
            let count = clickState == 0 ? 1 : clickState
            setButtonLocked(.right, down: true, owner: origin)
            postMouse(type: .rightMouseDown, at: point, button: .right, flags: flags, clickState: count)
        case .rightUp:
            let count = clickState == 0 ? 1 : clickState
            setButtonLocked(.right, down: false, owner: origin)
            postMouse(type: .rightMouseUp, at: point, button: .right, flags: flags, clickState: count)
        case .scroll:
            // Sub-pixel accumulated continuous scroll (trackpad feel, not chunky wheel lines)
            let now = ProcessInfo.processInfo.systemUptime
            if now - lastScrollTime > 0.25 {
                scrollRemX = 0
                scrollRemY = 0
            }
            lastScrollTime = now
            scrollRemX += Double(ev.dx)
            scrollRemY += Double(ev.dy)
            let ix = Int32(scrollRemX)
            let iy = Int32(scrollRemY)
            scrollRemX -= Double(ix)
            scrollRemY -= Double(iy)
            guard ix != 0 || iy != 0 else { return }
            warnAccessibilityIfNeededLocked()
            if let sc = CGEvent(
                scrollWheelEvent2Source: nil,
                units: .pixel,
                wheelCount: 2,
                wheel1: iy,
                wheel2: ix,
                wheel3: 0
            ) {
                sc.flags = flags
                sc.location = point
                sc.post(tap: .cgSessionEventTap)
            }
        case .pinch:
            // Zoom shortcut approximation when CoreHID virtual trackpad entitlement is absent
            let zoomKey: CGKeyCode = ev.dy >= 0 ? 24 : 27 // '=' or '-'
            applyKeyLocked(keycode: zoomKey, modifiers: 1 << 0, isDown: true, utf8Text: nil, origin: origin)
            applyKeyLocked(keycode: zoomKey, modifiers: 1 << 0, isDown: false, utf8Text: nil, origin: origin)
        }
    }

    private func applyKeyLocked(
        keycode: UInt16,
        modifiers: UInt16,
        isDown: Bool,
        utf8Text: String?,
        origin: InputOwner
    ) {
        warnAccessibilityIfNeededLocked()
        let flags = Self.mapModifiers(modifiers)
        let cgKey = CGKeyCode(keycode)
        activeFlags = flags
        let synthesizeModifierFlags = modifiers != 0
            && !Self.modifierKeyCodes.contains(cgKey)
            && humanKeys.isDisjoint(with: Self.modifierKeyCodes)
            && agentKeys.isDisjoint(with: Self.modifierKeyCodes)
        let synthMods: [SynthMod]
        var releasedSynthMods: [SynthMod] = []

        if isDown {
            let wantedMods = synthesizeModifierFlags ? Self.syntheticModifiers(for: modifiers) : []
            let alreadyActiveCodes = Set(activeSynthModsLocked().map(\.keyCode))
            var accumRaw = activeSynthModsLocked().reduce(UInt64(0)) { $0 | $1.flag.rawValue | $1.deviceMask }
            switch origin {
            case .human:
                humanKeys.insert(cgKey)
                if !wantedMods.isEmpty {
                    var existing = synthModsByKey[cgKey] ?? []
                    for mod in wantedMods where !existing.contains(where: { $0.keyCode == mod.keyCode }) {
                        existing.append(mod)
                    }
                    synthModsByKey[cgKey] = existing
                }
            case .agent:
                agentKeys.insert(cgKey)
                if !wantedMods.isEmpty {
                    var existing = agentSynthModsByKey[cgKey] ?? []
                    for mod in wantedMods where !existing.contains(where: { $0.keyCode == mod.keyCode }) {
                        existing.append(mod)
                    }
                    agentSynthModsByKey[cgKey] = existing
                }
            }
            for mod in wantedMods where !alreadyActiveCodes.contains(mod.keyCode) {
                accumRaw |= mod.flag.rawValue | mod.deviceMask
                postFlagsChanged(virtualKey: mod.keyCode, flags: CGEventFlags(rawValue: accumRaw))
            }
            synthMods = wantedMods
        } else {
            // A physical key up clears the key regardless of which owner pressed it.
            humanKeys.remove(cgKey)
            agentKeys.remove(cgKey)
            let poppedHuman = synthModsByKey.removeValue(forKey: cgKey) ?? []
            let poppedAgent = agentSynthModsByKey.removeValue(forKey: cgKey) ?? []
            releasedSynthMods = poppedHuman + poppedAgent
            synthMods = releasedSynthMods.isEmpty
                ? (synthesizeModifierFlags ? Self.syntheticModifiers(for: modifiers) : [])
                : releasedSynthMods
        }
        guard let ev = CGEvent(keyboardEventSource: nil, virtualKey: cgKey, keyDown: isDown) else {
            if !isDown {
                releaseUnusedSynthModsLocked(releasedSynthMods)
            }
            return
        }
        if !synthMods.isEmpty && modifiers != 0 {
            let devBits = synthMods.reduce(UInt64(0)) { $0 | $1.deviceMask }
            ev.flags = CGEventFlags(rawValue: flags.rawValue | devBits)
        } else {
            ev.flags = flags
        }
        if let text = utf8Text, !text.isEmpty, isDown {
            let utf16 = Array(text.utf16)
            ev.keyboardSetUnicodeString(stringLength: utf16.count, unicodeString: utf16)
        }
        ev.post(tap: .cgSessionEventTap)

        if !isDown {
            releaseUnusedSynthModsLocked(releasedSynthMods)
        }
    }

    private func postFlagsChanged(virtualKey: CGKeyCode, flags: CGEventFlags) {
        guard let ev = CGEvent(keyboardEventSource: nil, virtualKey: virtualKey, keyDown: false) else { return }
        ev.type = .flagsChanged
        ev.flags = flags
        ev.post(tap: .cgSessionEventTap)
    }

    private func warnAccessibilityIfNeededLocked() {
        guard !loggedMissingAccessibility, !AXIsProcessTrusted() else { return }
        loggedMissingAccessibility = true
        hostLog("[KiriHost] Accessibility permission missing — macOS is dropping remote input")
    }

    private func postMouse(
        type: CGEventType,
        at point: CGPoint,
        button: CGMouseButton,
        flags: CGEventFlags,
        clickState: Int64 = 0,
        deltaX: Int64 = 0,
        deltaY: Int64 = 0
    ) {
        warnAccessibilityIfNeededLocked()
        guard let ev = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: point, mouseButton: button) else {
            return
        }
        ev.flags = flags
        if clickState > 0 {
            ev.setIntegerValueField(.mouseEventClickState, value: clickState)
        }
        if deltaX != 0 {
            ev.setIntegerValueField(.mouseEventDeltaX, value: deltaX)
        }
        if deltaY != 0 {
            ev.setIntegerValueField(.mouseEventDeltaY, value: deltaY)
        }
        ev.post(tap: .cgSessionEventTap)
    }

    private static let modifierKeyCodes: Set<CGKeyCode> = [54, 55, 56, 58, 59, 60, 61, 62]

    private static func syntheticModifiers(for mask: UInt16) -> [SynthMod] {
        var list: [SynthMod] = []
        if (mask & (1 << 2)) != 0 { list.append(SynthMod(keyCode: 59, flag: .maskControl, deviceMask: 0x00000001)) }
        if (mask & (1 << 3)) != 0 { list.append(SynthMod(keyCode: 56, flag: .maskShift, deviceMask: 0x00000002)) }
        if (mask & (1 << 1)) != 0 { list.append(SynthMod(keyCode: 58, flag: .maskAlternate, deviceMask: 0x00000020)) }
        if (mask & (1 << 0)) != 0 { list.append(SynthMod(keyCode: 55, flag: .maskCommand, deviceMask: 0x00000008)) }
        return list
    }

    private static func humanKind(for kind: PointerKind) -> HumanInputKind {
        switch kind {
        case .scroll: return .scroll
        case .pinch: return .pinch
        default: return .pointer
        }
    }

    /// Bitmask: bit0=Cmd, bit1=Opt, bit2=Ctrl, bit3=Shift
    private static func mapModifiers(_ mask: UInt16) -> CGEventFlags {
        var f: CGEventFlags = []
        if (mask & (1 << 0)) != 0 { f.insert(.maskCommand) }
        if (mask & (1 << 1)) != 0 { f.insert(.maskAlternate) }
        if (mask & (1 << 2)) != 0 { f.insert(.maskControl) }
        if (mask & (1 << 3)) != 0 { f.insert(.maskShift) }
        return f
    }
}