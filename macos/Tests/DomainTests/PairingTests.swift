import Foundation
import Testing
@testable import Domain

private struct PairingCases: Decodable {
    struct Code: Decodable {
        let name, input: String
        let expected: String?
    }

    struct Proof: Decodable { let name, code, macKey, phoneKey, phone, mac: String }

    struct Offer: Decodable {
        struct Expected: Decodable {
            let version: Int
            let code: String?
            let addresses: [String]?
            let port: UInt16?
        }

        let name, text: String
        let expected: Expected?
    }

    let codes: [Code]
    let proofs: [Proof]
    let offers: [Offer]
}

private func bytes(_ hex: String) -> Data {
    let digits = Array(hex)
    return Data(stride(from: 0, to: digits.count, by: 2).map { UInt8(String(digits[$0...$0 + 1]), radix: 16)! })
}

private func load<T: Decodable>(_ file: String) throws -> T {
    let url = URL(filePath: #filePath).appending(path: "../../../../shared-cases/\(file)").standardized
    return try JSONDecoder().decode(T.self, from: Data(contentsOf: url))
}

/// Only the first link is compared, because the Mac writes links and never reads them.
@Test func pairingMatchesSharedCases() throws {
    let cases: PairingCases = try load("pairing.json")
    #expect(!cases.codes.isEmpty && !cases.proofs.isEmpty)
    for test in cases.codes { #expect(PairingCode(test.input)?.characters == test.expected, "\(test.name)") }
    for test in cases.proofs {
        let code = try #require(PairingCode(test.code))
        let mac = bytes(test.macKey), phone = bytes(test.phoneKey)
        #expect(code.proof(.phone, macKey: mac, phoneKey: phone) == bytes(test.phone), "\(test.name)")
        #expect(code.proof(.mac, macKey: mac, phoneKey: phone) == bytes(test.mac), "\(test.name)")
        #expect(code.accepts(bytes(test.phone), .phone, macKey: mac, phoneKey: phone), "\(test.name)")
    }
    let offer = try #require(cases.offers.first), expected = try #require(offer.expected)
    let code = try #require(expected.code.flatMap { PairingCode($0) })
    let link = pairingLink(
        code: code, macKey: bytes(cases.proofs[0].macKey),
        addresses: try #require(expected.addresses), port: try #require(expected.port))
    #expect(link == offer.text, "\(offer.name)")
}

private let macKey = Data("mac".utf8), phoneKey = Data("phone".utf8), stranger = Data("stranger".utf8)
private let start = ContinuousClock.now

private func proof(_ code: PairingCode, _ key: Data = phoneKey) -> Data {
    code.proof(.phone, macKey: macKey, phoneKey: key)
}

/// `#expect` cannot call mutating methods, so the host lives in a class.
private final class Host {
    private(set) var state: PairingHost

    init(phone: PairedPhone? = nil, at seconds: Int = 0, remaining: Int = 120) {
        state = PairingHost(phone: phone, now: start + .seconds(seconds), remaining: .seconds(remaining))
    }

    func offer(at seconds: Int = 0) -> PairingCode? { state.makeOffer(now: start + .seconds(seconds)) }
    func request(_ code: PairingCode, proofFor: Data = phoneKey, from key: Data = phoneKey, at seconds: Int = 0) -> Data? {
        state.request(from: key, proof: proof(code, proofFor), macKey: macKey, now: start + .seconds(seconds))
    }
    func confirm(at seconds: Int = 0) -> Bool { state.confirm(phoneKey, now: start + .seconds(seconds)) }
    func unpair() { state.unpair() }
    func admits(_ key: Data, at seconds: Int = 0) -> Bool { state.admits(key, now: start + .seconds(seconds)) }
    func knows(_ key: Data, at seconds: Int = 0) -> Bool { state.knows(key, now: start + .seconds(seconds)) }
}

@Test func codeWorksOnceAndOnlyWithinTwoMinutes() throws {
    let late = Host(), lateCode = try #require(late.offer())
    #expect(late.admits(phoneKey, at: 119) && !late.admits(phoneKey, at: 120))
    #expect(late.request(lateCode, at: 120) == nil)

    let host = Host(), code = try #require(host.offer())
    #expect(host.request(code, from: stranger) == nil)
    #expect(host.request(code, at: 119) == code.proof(.mac, macKey: macKey, phoneKey: phoneKey))
    #expect(!host.admits(stranger, at: 119))
    #expect(host.request(code, proofFor: stranger, from: stranger, at: 119) == nil)
}

@Test func newCodeReplacesThePreviousOne() throws {
    let host = Host(), code = try #require(host.offer()), next = try #require(host.offer())
    #expect(host.request(code) == nil)
    #expect(host.request(next) != nil)
}

@Test func lostAnswerCanBeRepeatedAfterTheCodeExpires() throws {
    let host = Host(), code = try #require(host.offer()), answer = host.request(code, at: 119)
    #expect(answer != nil && host.request(code, at: 180) == answer)
    #expect(host.confirm(at: 238))
    #expect(host.request(code, at: 238) == nil)
    #expect(host.knows(phoneKey, at: 100_000))
}

@Test func unconfirmedPhoneIsForgotten() throws {
    let host = Host(), code = try #require(host.offer())
    #expect(host.request(code) != nil)
    let restarted = Host(phone: host.state.phone, at: 500, remaining: 30)
    #expect(restarted.knows(phoneKey, at: 529) && !restarted.knows(phoneKey, at: 530))
    #expect(restarted.offer(at: 501) != nil)
    #expect(!restarted.knows(phoneKey, at: 501))
    #expect(!host.confirm(at: 120))
    #expect(host.state.phone == nil)
}

@Test func pairedMacOffersNoCodeUntilUnpaired() throws {
    let host = Host(), code = try #require(host.offer())
    #expect(host.request(code) != nil && host.confirm())
    #expect(host.offer() == nil)
    #expect(host.state.isPaired && !host.admits(stranger))
    host.unpair()
    #expect(!host.admits(phoneKey))
    #expect(host.offer() != nil)
}

@Test func onlyOwnSubnetIsLocal() {
    let home = LocalSubnet(address: [192, 168, 1, 14], mask: [255, 255, 255, 0])
    #expect(home.contains([192, 168, 1, 77]))
    #expect(home.contains([0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 192, 168, 1, 77]))
    #expect(!home.contains([192, 168, 2, 77]))
    #expect(!home.contains([10, 0, 0, 1]))
    let prefix: [UInt8] = [0x20, 0x01, 0x0D, 0xB8, 0, 0, 0, 1]
    let global = LocalSubnet(address: prefix + [0, 0, 0, 0, 0, 0, 0, 1], mask: Array(repeating: 255, count: 8) + Array(repeating: 0, count: 8))
    #expect(global.contains(prefix + [9, 9, 9, 9, 9, 9, 9, 9]))
    #expect(!global.contains([0x20, 0x01, 0x0D, 0xB8, 0, 0, 0, 2] + [0, 0, 0, 0, 0, 0, 0, 1]))
}
