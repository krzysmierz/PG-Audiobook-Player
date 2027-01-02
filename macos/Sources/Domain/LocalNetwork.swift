import Foundation

public struct LocalSubnet: Equatable, Sendable {
    public let address: [UInt8]
    public let mask: [UInt8]

    public init(address: [UInt8], mask: [UInt8]) {
        self.address = address
        self.mask = mask
    }

    /// Bytes in network order. An IPv4 address mapped to IPv6 counts as IPv4.
    public func contains(_ other: [UInt8]) -> Bool {
        let mapped = other.count == 16 && other.prefix(12) == [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF]
        let other = mapped ? Array(other.suffix(4)) : other
        guard address.count == other.count, mask.count == other.count, mask.contains(where: { $0 != 0 }) else { return false }
        return zip(zip(address, other), mask).allSatisfy { ($0.0 ^ $0.1) & $1 == 0 }
    }
}
