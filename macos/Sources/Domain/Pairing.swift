import CryptoKit
import Foundation

public let protocolVersion = 2

/// One-time secret of 60 bits, written as 12 characters without the easily confused I, L, O and U.
public struct PairingCode: Equatable, Sendable {
    private static let alphabet = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
    public let characters: String

    public init() {
        characters = String((0..<12).map { _ in Self.alphabet.randomElement()! })
    }

    public init?(_ input: String) {
        let cleaned = input.uppercased().filter { $0 != "-" && $0 != " " }.map { (character: Character) -> Character in
            switch character {
            case "O": "0"
            case "I", "L": "1"
            default: character
            }
        }
        guard cleaned.count == 12, cleaned.allSatisfy(Self.alphabet.contains) else { return nil }
        characters = String(cleaned)
    }

    public var grouped: String {
        stride(from: 0, to: 12, by: 4).map { String(characters.dropFirst($0).prefix(4)) }.joined(separator: "-")
    }

    /// Both keys come from the TLS connection in use, so a man in the middle cannot reuse a proof.
    public func proof(_ role: PairingRole, macKey: Data, phoneKey: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: message(role, macKey, phoneKey), using: key))
    }

    public func accepts(_ proof: Data, _ role: PairingRole, macKey: Data, phoneKey: Data) -> Bool {
        HMAC<SHA256>.isValidAuthenticationCode(proof, authenticating: message(role, macKey, phoneKey), using: key)
    }

    private var key: SymmetricKey { SymmetricKey(data: Data(characters.utf8)) }

    private func message(_ role: PairingRole, _ macKey: Data, _ phoneKey: Data) -> Data {
        Data("pg-pair-1|\(role.rawValue)|".utf8) + macKey + phoneKey
    }
}

public enum PairingRole: String, Sendable { case phone, mac }

public func pairingLink(code: PairingCode, macKey: Data, addresses: [String], port: UInt16) -> String {
    let hash = Data(SHA256.hash(data: macKey)).base64EncodedString()
        .replacing("+", with: "-").replacing("/", with: "_").replacing("=", with: "")
    return "pgaudiobook:pair?v=\(protocolVersion)&s=\(code.characters)&k=\(hash)"
        + "&a=\(addresses.joined(separator: ","))&p=\(port)"
}

public struct PairedPhone: Codable, Equatable, Sendable {
    /// SubjectPublicKeyInfo in DER.
    public let key: Data
    public var name: String?
    public var confirmed = false
    /// Repeated to the same phone until it confirms, also after a restart.
    var answer: Data?
    /// When an unconfirmed pair ends, by the wall clock, so that a restart does not prolong it.
    public var expires: Date?
}

/// The Mac side of pairing. `ContinuousClock` also counts sleep, so a code cannot outlive its two minutes.
public struct PairingHost: Sendable {
    public typealias Instant = ContinuousClock.Instant
    public static let validity = Duration.seconds(120)

    public private(set) var phone: PairedPhone?
    private var offer: (code: PairingCode, deadline: Instant)?
    private var provisionalDeadline: Instant

    /// `remaining` is the time left for an unconfirmed `phone`.
    public init(phone: PairedPhone? = nil, now: Instant, remaining: Duration = validity) {
        self.phone = phone
        provisionalDeadline = now + min(max(remaining, .zero), Self.validity)
    }

    public var isPaired: Bool { phone?.confirmed == true }
    public var hasOffer: Bool { offer != nil }
    public var deadline: Instant? { offer?.deadline ?? (phone?.confirmed == false ? provisionalDeadline : nil) }

    public mutating func makeOffer(now: Instant) -> PairingCode? {
        guard !isPaired else { return nil }
        phone = nil
        let code = PairingCode()
        offer = (code, now + Self.validity)
        return code
    }

    public mutating func cancelOffer() { offer = nil }

    public mutating func expire(now: Instant) {
        if let offer, now >= offer.deadline { self.offer = nil }
        if let phone, !phone.confirmed, now >= provisionalDeadline {
            self.phone = nil
        }
    }

    public func knows(_ key: Data, now: Instant) -> Bool {
        phone?.key == key && (isPaired || now < provisionalDeadline)
    }

    /// Decides during the TLS handshake. An unknown key gets in only while a code is valid.
    public func admits(_ key: Data, now: Instant) -> Bool {
        knows(key, now: now) || offer.map { now < $0.deadline } == true
    }

    /// Returns the proof for `PAIR_ACCEPT`. A wrong attempt leaves the code valid, so a stranger cannot block pairing.
    public mutating func request(from key: Data, proof: Data, macKey: Data, now: Instant) -> Data? {
        expire(now: now)
        if let phone, phone.key == key, !phone.confirmed { return phone.answer }
        guard let code = offer?.code, code.accepts(proof, .phone, macKey: macKey, phoneKey: key) else { return nil }
        offer = nil
        let answer = code.proof(.mac, macKey: macKey, phoneKey: key)
        phone = PairedPhone(key: key, answer: answer)
        provisionalDeadline = now + Self.validity
        return answer
    }

    public mutating func confirm(_ key: Data, name: String? = nil, now: Instant) -> Bool {
        expire(now: now)
        guard phone?.key == key else { return false }
        phone?.confirmed = true
        if let name { phone?.name = name }
        phone?.answer = nil
        return true
    }

    public mutating func unpair() { phone = nil }
}
