import Domain
import Foundation

struct LinkMessage: Codable, Equatable {
    enum Kind {
        static let pairRequest = "PAIR_REQUEST", pairAccept = "PAIR_ACCEPT", pairDone = "PAIR_DONE", unpair = "UNPAIR"
        static let hello = "HELLO", error = "ERROR"
        static let state = "STATE", stateAck = "STATE_ACK", stateGet = "STATE_GET"
        static let conflict = "CONFLICT", resolve = "RESOLVE", resolved = "RESOLVED"
        static let syncSet = "SYNC_SET", syncApplied = "SYNC_APPLIED", refused = "REFUSED"
        static let claim = "CLAIM", released = "RELEASED"
        static let take = "TAKE", prepare = "PREPARE", waiting = "WAITING", ready = "READY", start = "START"
        static let started = "STARTED", failed = "FAILED", cancel = "CANCEL", cancelled = "CANCELLED"
    }

    /// Fields of all messages. Those missing from a message stay out of its JSON.
    struct Body: Codable, Equatable {
        var name, address, hardwareAddress, proof, reason: String?
        var state: BookState?
        /// In `CONFLICT`, beside the Mac's own `state`.
        var phoneState: BookState?
        /// The receiver's revision that the sender based its message on.
        var basis: Revision?
        var grant, conflict: String?
        /// In `STATE_ACK`, beside the acknowledged revision in `basis`.
        var book: String?
        var choice: Side?
        /// One ID for all messages of a transfer.
        var transfer: String?
    }

    var v = protocolVersion
    let type: String
    var id = UUID().uuidString
    var re: String?
    var body = Body()
}

extension Data {
    var hex: String { map { String(format: "%02x", $0) }.joined() }

    init?(hex: String) {
        let digits = Array(hex.utf8)
        guard digits.count.isMultiple(of: 2) else { return nil }
        self.init()
        for index in stride(from: 0, to: digits.count, by: 2) {
            guard let byte = UInt8(String(decoding: digits[index...index + 1], as: UTF8.self), radix: 16) else { return nil }
            append(byte)
        }
    }
}
