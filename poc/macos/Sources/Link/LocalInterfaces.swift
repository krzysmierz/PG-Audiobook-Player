import Darwin
import Domain
import Foundation
import Network

struct LocalInterface {
    let name: String
    let subnet: LocalSubnet
    let hardwareAddress: String?
    var text: String {
        IPv6Address(Data(subnet.address)).map { "\($0)" } ?? subnet.address.map(String.init).joined(separator: ".")
    }

    /// Active LAN interfaces. Point-to-point ones are VPN tunnels.
    static func current() -> [LocalInterface] {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        let entries = sequence(first: list, next: { $0?.pointee.ifa_next }).compactMap { $0?.pointee }.filter {
            let flags = Int32($0.ifa_flags)
            return flags & (IFF_UP | IFF_RUNNING) == IFF_UP | IFF_RUNNING && flags & (IFF_LOOPBACK | IFF_POINTOPOINT) == 0
        }
        var hardware: [String: String] = [:]
        for entry in entries where entry.ifa_addr?.pointee.sa_family == UInt8(AF_LINK) {
            hardware[String(cString: entry.ifa_name)] = entry.ifa_addr.withMemoryRebound(to: sockaddr_dl.self, capacity: 1) {
                let start = MemoryLayout.offset(of: \sockaddr_dl.sdl_data)! + Int($0.pointee.sdl_nlen)
                guard $0.pointee.sdl_alen == 6 else { return nil }
                let bytes = UnsafeRawPointer($0).advanced(by: start).assumingMemoryBound(to: UInt8.self)
                return (0..<6).map { String(format: "%02x", bytes[$0]) }.joined(separator: ":")
            }
        }
        return entries.compactMap { entry in
            guard let address = bytes(entry.ifa_addr), let mask = bytes(entry.ifa_netmask, family: entry.ifa_addr.pointee.sa_family)
            else { return nil }
            let name = String(cString: entry.ifa_name)
            return LocalInterface(name: name, subnet: LocalSubnet(address: address, mask: mask), hardwareAddress: hardware[name])
        }
    }

    private static func bytes(_ address: UnsafeMutablePointer<sockaddr>?, family: sa_family_t? = nil) -> [UInt8]? {
        guard let address else { return nil }
        switch Int32(family ?? address.pointee.sa_family) {
        case AF_INET:
            return address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { withUnsafeBytes(of: $0.pointee.sin_addr, Array.init) }
        case AF_INET6:
            return address.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) { withUnsafeBytes(of: $0.pointee.sin6_addr, Array.init) }
        default: return nil
        }
    }
}

func addressBytes(_ endpoint: NWEndpoint?) -> [UInt8]? {
    guard case .hostPort(let host, _) = endpoint else { return nil }
    return switch host {
    case .ipv4(let address): Array(address.rawValue)
    case .ipv6(let address): Array(address.rawValue)
    default: nil
    }
}
