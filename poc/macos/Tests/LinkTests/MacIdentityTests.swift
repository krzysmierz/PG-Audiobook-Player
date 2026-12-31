import Foundation
import Testing
@testable import Link

@Test func keySurvivesRestartAndDamageIsReported() throws {
    let folder = URL.temporaryDirectory.appending(path: UUID().uuidString), file = folder.appending(path: "key.json")
    defer { try? FileManager.default.removeItem(at: folder) }
    let created = try MacIdentity.stored(in: file)
    #expect(try MacIdentity.stored(in: file).publicKey == created.publicKey)
    #expect(try FileManager.default.attributesOfItem(atPath: file.path)[.posixPermissions] as? Int == 0o600)
    #expect(try file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    try Data("{}".utf8).write(to: file)
    #expect(throws: (any Error).self) { try MacIdentity.stored(in: file) }
    #expect(try Data(contentsOf: file) == Data("{}".utf8))
}
