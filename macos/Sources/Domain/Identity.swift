import CryptoKit
import Foundation

/// Identity of a local copy: SHA-256 of its file hashes in order. Nil until every file has been hashed.
public func copyFingerprint(_ hashes: [String?]) -> String? { digest(hashes) }

/// Identity of an edition: the same for the same files in any order.
public func editionUid(_ hashes: [String?]) -> String? {
    hashes.contains(nil) ? nil : digest(hashes.compactMap { $0 }.sorted())
}

private func digest(_ hashes: [String?]) -> String? {
    guard !hashes.isEmpty, !hashes.contains(nil) else { return nil }
    return SHA256.hash(data: Data(hashes.compactMap { $0 }.joined(separator: "\n").utf8)).hex
}

extension Sequence<UInt8> {
    public var hex: String {
        let digits = Array("0123456789abcdef".utf8)
        return String(decoding: flatMap { [digits[Int($0 >> 4)], digits[Int($0 & 15)]] }, as: UTF8.self)
    }
}
