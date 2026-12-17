import Foundation

/// Keep netstat off the UDP receiver. A slow or stuck probe cannot renew the lease.
final class SessionPoll: @unchecked Sendable {
    private let queue: DispatchQueue
    private let read: @Sendable () -> String?
    private let lock = NSLock()
    private var pending = false
    private var nextPoll: UInt64 = 0, expires: UInt64 = 0
    private var verified: String?

    init(queue: DispatchQueue = DispatchQueue(label: "dev.folio.session.poll", qos: .userInitiated),
         read: @escaping @Sendable () -> String?) {
        self.queue = queue
        self.read = read
    }

    func current(at now: UInt64) -> String? {
        lock.lock(); defer { lock.unlock() }
        if !pending && now >= nextPoll {
            pending = true
            // Refresh ahead of the deadline, without extending the 500 ms peer gate.
            nextPoll = now + 400_000
            queue.async {
                let found = self.read()
                self.lock.lock(); defer { self.lock.unlock() }
                self.verified = found
                self.expires = now + 500_000
                self.pending = false
            }
        }
        return now < expires ? verified : nil
    }
}
