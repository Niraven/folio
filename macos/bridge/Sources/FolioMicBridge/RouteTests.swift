import Foundation

func sessionPollTests() {
    let queue = DispatchQueue(label: "test.session.poll")
    final class Probe: @unchecked Sendable {
        var found: String? = "verified"
        var calls = 0
        func read() -> String? { calls += 1; return found }
    }
    let probe = Probe() // Accessed only on queue.
    let poll = SessionPoll(queue: queue, read: { probe.read() })
    precondition(poll.current(at: 0) == nil, "must not open before verification")
    queue.sync { precondition(probe.calls == 1) }
    precondition(poll.current(at: 1) == "verified")
    queue.suspend()
    precondition(poll.current(at: 400_000) == "verified", "refresh must not block reception")
    precondition(poll.current(at: 499_999) == "verified")
    precondition(poll.current(at: 500_000) == nil, "stalled refresh must fail closed")
    queue.resume()
    queue.sync { precondition(probe.calls == 2); probe.found = nil }
    precondition(poll.current(at: 500_001) == "verified")
    precondition(poll.current(at: 800_000) == "verified")
    queue.sync { precondition(probe.calls == 3) }
    precondition(poll.current(at: 800_001) == nil, "negative refresh must close immediately")
}

func routeTests() {
    var live = LiveAudio()
    for i in 0..<4 { live.accept(UInt64(i * 20_000)) }
    live.rendered = 60_000
    precondition(!live.ready(60_000))
    live.rendered = nil
    live.accept(80_000)
    precondition(!live.ready(80_000))
    live.rendered = 80_000
    precondition(live.ready(80_000))

    var current = "original", saved: String?, changes = [String]()
    var writable = false
    func make() -> InputRoute {
        InputRoute(previous: saved, read: { current }, save: { if writable { saved = $0 }; return writable },
                   set: { target, expected in precondition(current == expected); current = target; changes.append(target) })
    }
    var r = make()
    r.update(false); r.update(true)
    precondition(changes.isEmpty)
    writable = true
    r.update(true)
    precondition(saved == "original" && current == folioUID)
    for now: UInt64 in [230_000, 579_999] {
        live.rendered = now
        precondition(!live.ready(now))
        r.update(live.ready(now, holding: r.previous != nil))
        precondition(current == folioUID && changes.count == 1)
    }
    precondition(!live.ready(580_000, holding: true))
    live.accept(580_000)
    precondition(!live.ready(580_000))
    precondition(!live.ready(1_079_999, holding: true)) // stalled renderer
    r = make(); r.update(false) // crash recovery
    precondition(current == "original" && saved == nil)
    r.update(true); r.update(false)
    precondition(current == "original" && saved == nil)
    r.update(true); current = "manual"; r.update(true); r.update(true); r.update(false)
    precondition(current == "manual" && saved == nil && changes.count == 5)
    current = folioUID; r = make(); r.update(true); r.update(false)
    precondition(changes.count == 5)
    current = "manual"; r = make(); r.baseline = "original"; r.update(true)
    precondition(changes.count == 5 && r.suppressed)
}
