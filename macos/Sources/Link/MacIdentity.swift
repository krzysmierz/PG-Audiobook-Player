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
    /// another Mac. A Mac without one keeps the key unencrypted, where only the file permissions protect it. The keychain
    /// asks for a password after every rebuild without a paid developer account.
    public static func stored(in file: URL) throws -> MacIdentity {
        let folder = file.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        // Another copy of the app may be starting too. Closing the folder, also by a crash, releases the lock.
        // The caller is the main thread, so a copy that hangs must not hold up local playback.
        let lock = open(folder.path, O_RDONLY | O_CLOEXEC)
        defer { close(lock) }
        let deadline = ContinuousClock.now + .seconds(1)
        while flock(lock, LOCK_EX | LOCK_NB) != 0 {
            guard errno == EWOULDBLOCK, .now < deadline else { throw LinkError("Nie udało się zablokować folderu klucza.") }
            usleep(10_000)
        }

        guard FileManager.default.fileExists(atPath: file.path) else {
            let key = P256.Signing.PrivateKey()
            let secret = key.x963Representation
            try save(SecureEnclave.isAvailable ? JSONEncoder().encode(SealedKey(sealing: secret)) : secret, to: file)
            return try MacIdentity(key: key)
        }
        let data = try Data(contentsOf: file)
        let secret = SecureEnclave.isAvailable ? try JSONDecoder().decode(SealedKey.self, from: data).open() : data
        let key = try P256.Signing.PrivateKey(x963Representation: secret)
        // CryptoKit accepts a private part that does not belong to the public one.
        guard try P256.Signing.PrivateKey(rawRepresentation: key.rawRepresentation).x963Representation == secret else {
            throw LinkError("Plik klucza jest uszkodzony.")
        }
        return try MacIdentity(key: key)
    }

    /// The key may be unencrypted, so it gets its permissions before its content and its name last.
    private static func save(_ data: Data, to file: URL) throws {
        let files = FileManager.default
        var draft = file.appendingPathExtension("new")
        try? files.removeItem(at: draft)
        guard files.createFile(atPath: draft.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
            throw LinkError("Nie udało się zapisać klucza.")
        }
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try draft.setResourceValues(values)
        try data.write(to: draft)
        try files.moveItem(at: draft, to: file)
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
