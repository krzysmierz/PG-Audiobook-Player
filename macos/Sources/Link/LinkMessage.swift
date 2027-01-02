import Domain
import Foundation

struct LinkMessage: Codable, Equatable {
    enum Kind {
        static let pairRequest = "PAIR_REQUEST", pairAccept = "PAIR_ACCEPT", pairDone = "PAIR_DONE", unpair = "UNPAIR"
        static let hello = "HELLO", error = "ERROR"
        static let state = "STATE", stateAck = "STATE_ACK", stateGet = "STATE_GET"
        static let conflict = "CONFLICT", resolve = "RESOLVE", resolved = "RESOLVED"
        static let syncSet = "SYNC_SET", syncApplied = "SYNC_APPLIED", refused = "REFUSED"
        static let shared = "SHARED", sharedAck = "SHARED_ACK", coverGet = "COVER_GET", cover = "COVER"
    }

    /// Fields of all messages. Those missing from a message stay out of its JSON.
    struct Body: Codable, Equatable {
        var name, address, hardwareAddress, proof, reason: String?
        /// In `HELLO`, which counters are the sender's own.
        var installation: String?
        /// In `HELLO`, the last number received from each installation of the other device.
        var received: [String: Int64]?
        var state: BookState?
        /// In `CONFLICT`, beside the Mac's own `state`.
        var phoneState: BookState?
        /// The receiver's revision that the sender based its message on.
        var basis: Revision?
        var grant, conflict: String?
        /// In `STATE_ACK`, beside the acknowledged revision in `basis`.
        var uid: String?
        var choice: Side?
        var shared: SharedPart?
        /// The hash of a picture in `COVER_GET` and `COVER`.
        var cover: String?
        /// In Base64. Missing when the sender no longer has the picture.
        var jpeg: String?
    }

    var v = protocolVersion
    let type: String
    var id = UUID().uuidString
    var re: String?
    var body = Body()
}

extension Data {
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
