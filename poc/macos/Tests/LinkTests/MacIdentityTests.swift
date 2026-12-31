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
    var damaged = try Data(contentsOf: file)
    damaged[damaged.count - 1] ^= 1
    try damaged.write(to: file)
    #expect(throws: (any Error).self) { try MacIdentity.stored(in: file) }
    try Data("{}".utf8).write(to: file)
    #expect(throws: (any Error).self) { try MacIdentity.stored(in: file) }
    #expect(try Data(contentsOf: file) == Data("{}".utf8))
}

@Test func simultaneousFirstStartsShareOneProtectedKey() async throws {
    let folder = URL.temporaryDirectory.appending(path: UUID().uuidString), file = folder.appending(path: "key.json")
    defer { try? FileManager.default.removeItem(at: folder) }
    let keys = try await withThrowingTaskGroup(of: Data.self) { group in
        for _ in 0..<16 { group.addTask { try MacIdentity.stored(in: file).publicKey } }
        return try await group.reduce(into: Set()) { $0.insert($1) }
    }
    #expect(try keys == [MacIdentity.stored(in: file).publicKey])
    #expect(try FileManager.default.attributesOfItem(atPath: file.path)[.posixPermissions] as? Int == 0o600)
    #expect(try file.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    #expect(try FileManager.default.contentsOfDirectory(atPath: folder.path) == ["key.json"])
}
