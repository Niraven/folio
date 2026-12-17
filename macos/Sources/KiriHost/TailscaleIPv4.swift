/// Canonical ASCII IPv4 in Tailscale's 100.64.0.0/10 range. Not proof of device identity.
struct TailscaleIPv4: Hashable, Sendable {
    let value: String

    init?(_ value: String) {
        let parts = value.utf8.split(separator: 46, omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        let octets = parts.compactMap { part -> UInt8? in
            guard (1...3).contains(part.count), part.allSatisfy({ (48...57).contains($0) }),
                  part.count == 1 || part.first != 48 else { return nil }
            return UInt8(String(decoding: part, as: UTF8.self))
        }
        guard octets.count == 4, octets[0] == 100, (64...127).contains(octets[1]) else { return nil }
        self.value = value
    }
}
