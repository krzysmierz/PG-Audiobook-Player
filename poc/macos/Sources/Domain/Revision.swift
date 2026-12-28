/// Changes known to a device, as one counter per installation. A device raises only its own.
public struct Revision: Codable, Equatable, Sendable {
    public enum Order: String, Sendable { case equal, older, newer, independent }

    public private(set) var counters: [String: Int64]

    public init(_ counters: [String: Int64] = [:]) { self.counters = counters.filter { $0.value != 0 } }

    public init(from decoder: Decoder) throws {
        self.init(try decoder.singleValueContainer().decode([String: Int64].self))
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(counters)
    }

    public subscript(installation: String) -> Int64 { counters[installation] ?? 0 }

    public func compared(to other: Revision) -> Order {
        let ids = Set(counters.keys).union(other.counters.keys)
        let less = ids.contains { self[$0] < other[$0] }
        let more = ids.contains { self[$0] > other[$0] }
        return less ? (more ? .independent : .older) : (more ? .newer : .equal)
    }

    public func joined(with other: Revision) -> Revision {
        Revision(counters.merging(other.counters) { max($0, $1) })
    }

    public func setting(_ installation: String, to counter: Int64) -> Revision {
        Revision(counters.merging([installation: counter]) { $1 })
    }
}
