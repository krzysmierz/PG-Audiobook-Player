import Domain
import Foundation

struct LinkMessage: Codable, Equatable {
    enum Kind {
        static let pairRequest = "PAIR_REQUEST", pairAccept = "PAIR_ACCEPT", pairDone = "PAIR_DONE", unpair = "UNPAIR"
        static let hello = "HELLO", error = "ERROR"
    }

    var v = protocolVersion
    let type: String
    var id = UUID().uuidString
    var re: String?
    var body: [String: String] = [:]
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
