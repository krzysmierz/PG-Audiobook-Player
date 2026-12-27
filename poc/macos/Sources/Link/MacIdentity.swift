import CryptoKit
import Foundation
import Security

public struct LinkError: LocalizedError {
    public let errorDescription: String?
    init(_ description: String) { errorDescription = description }
}

/// The Mac's P-256 key with a certificate made on every start. Peers compare only the key, so the certificate is not kept.
public struct MacIdentity: @unchecked Sendable {
    let identity: SecIdentity
    /// SubjectPublicKeyInfo in DER.
    public let publicKey: Data

    /// Reads the key from `file` or creates it. A Secure Enclave key encrypts it, so a copy of the file is useless on
    /// another Mac. The keychain asks for a password after every rebuild without a paid developer account.
    public static func stored(in file: URL) throws -> MacIdentity {
        guard FileManager.default.fileExists(atPath: file.path) else {
            let key = P256.Signing.PrivateKey()
            let sealed = try JSONEncoder().encode(SealedKey(sealing: key.x963Representation))
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try sealed.write(to: file, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            var saved = file
            try saved.setResourceValues(values)
            return try MacIdentity(key: key)
        }
        let key = try JSONDecoder().decode(SealedKey.self, from: Data(contentsOf: file)).open()
        return try MacIdentity(key: P256.Signing.PrivateKey(x963Representation: key))
    }

    public static func temporary() throws -> MacIdentity { try MacIdentity(key: P256.Signing.PrivateKey()) }

    private init(key: P256.Signing.PrivateKey) throws {
        var error: Unmanaged<CFError>?
        let attributes: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
        ]
        guard let secKey = SecKeyCreateWithData(key.x963Representation as CFData, attributes as CFDictionary, &error) else {
            throw error!.takeRetainedValue()
        }
        publicKey = key.publicKey.derRepresentation
        let der = try selfSignedCertificate(publicKey: publicKey) { try key.signature(for: $0).derRepresentation }
        guard let certificate = SecCertificateCreateWithData(nil, der as CFData),
              let identity = SecIdentityCreate(nil, certificate, secKey)
        else { throw LinkError("Nie udało się utworzyć certyfikatu") }
        self.identity = identity
    }
}

private struct SealedKey: Codable {
    let enclaveKey, ephemeralKey, box: Data

    init(sealing secret: Data) throws {
        guard SecureEnclave.isAvailable else { throw LinkError("Ten Mac nie ma Secure Enclave.") }
        let enclave = try SecureEnclave.P256.KeyAgreement.PrivateKey()
        let ephemeral = P256.KeyAgreement.PrivateKey()
        enclaveKey = enclave.dataRepresentation
        ephemeralKey = ephemeral.publicKey.x963Representation
        box = try AES.GCM.seal(secret, using: Self.key(ephemeral.sharedSecretFromKeyAgreement(with: enclave.publicKey))).combined!
    }

    func open() throws -> Data {
        let enclave = try SecureEnclave.P256.KeyAgreement.PrivateKey(dataRepresentation: enclaveKey)
        let ephemeral = try P256.KeyAgreement.PublicKey(x963Representation: ephemeralKey)
        return try AES.GCM.open(
            AES.GCM.SealedBox(combined: box), using: Self.key(enclave.sharedSecretFromKeyAgreement(with: ephemeral)))
    }

    private static func key(_ secret: SharedSecret) -> SymmetricKey {
        secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data(), sharedInfo: Data("pg-link-key-1".utf8), outputByteCount: 32)
    }
}

/// `nil` for anything other than a P-256 key.
func subjectPublicKeyInfo(_ key: SecKey) -> Data? {
    guard let point = SecKeyCopyExternalRepresentation(key, nil) as Data? else { return nil }
    return try? P256.Signing.PublicKey(x963Representation: point).derRepresentation
}

func selfSignedCertificate(publicKey: Data, sign: (Data) throws -> Data) rethrows -> Data {
    func element(_ tag: UInt8, _ parts: Data...) -> Data {
        let content = parts.reduce(Data(), +)
        let length = switch content.count {
        case ..<0x80: [UInt8(content.count)]
        case ..<0x100: [0x81, UInt8(content.count)]
        default: [0x82, UInt8(content.count >> 8), UInt8(content.count & 0xFF)]
        }
        return Data([tag] + length) + content
    }
    let algorithm = element(0x30, element(0x06, Data([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]))) // ecdsa-with-SHA256
    let commonName = element(0x30, element(0x06, Data([0x55, 0x04, 0x03])), element(0x0C, Data("PG Audiobook".utf8)))
    let name = element(0x30, element(0x31, commonName))
    let validity = element(0x30, element(0x17, Data("200101000000Z".utf8)), element(0x18, Data("99991231235959Z".utf8)))
    let body = element(
        0x30, element(0xA0, element(0x02, Data([2]))), element(0x02, Data([1])), algorithm, name, validity, name, publicKey)
    return element(0x30, body, algorithm, element(0x03, Data([0]), try sign(body)))
}
