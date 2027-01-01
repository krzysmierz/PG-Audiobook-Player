import Foundation
import Testing
@testable import Library

let released = URL(filePath: #filePath).appending(path: "../../../../architektura/migracje").standardized

func temporaryFolder() throws -> URL {
    let folder = FileManager.default.temporaryDirectory.appending(path: "pg-\(UUID())", directoryHint: .isDirectory)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    return folder
}

final class DatabaseTests {
    private let folder: URL
    private var clock: Int64 = 1_000

    init() throws { folder = try temporaryFolder() }
    deinit { try? FileManager.default.removeItem(at: folder) }

    private func database(_ second: String? = nil) throws -> Database {
        var migrations = try Migrations(folder: released)
        if let second {
            let changed = folder.appending(path: "migracje-\(UUID())")
            try FileManager.default.copyItem(at: released, to: changed)
            try Data(second.utf8).write(to: changed.appending(path: "0002.sql"))
            migrations = try Migrations(folder: changed)
        }
        return Database(folder: folder, migrations: migrations) { [unowned self] in
            clock += 1
            return clock
        }
    }

    private func opened(_ second: String? = nil) throws -> Database {
        let database = try database(second)
        try database.open()
        return database
    }

    private func file(_ name: String) -> URL { folder.appending(path: name) }

    private func setAside() throws -> URL {
        let found = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.lastPathComponent.hasPrefix("uszkodzona-") }
        #expect(found.count == 1)
        return try #require(found.first)
    }

    @Test func releasedSchemaOpensAndSurvivesARestart() throws {
        let first = try opened()
        try first.addBook("Lalka")
        let installation = try first.installation()
        first.close()
        let again = try opened()
        #expect(try again.titles() == ["Lalka"])
        #expect(try again.installation() == installation)
        #expect(try again.use { try $0.one("PRAGMA journal_mode") { $0[0] as String } } == "wal")
        #expect(try again.use { try $0.long("PRAGMA foreign_keys") } == 1)
    }

    @Test func secondConnectionCannotUseTheDatabase() throws {
        let first = try opened()
        #expect { try self.opened() } throws: { $0.isUnavailable }
        first.close()
    }

    @Test func failedTransactionChangesNothing() throws {
        let database = try opened()
        #expect(throws: CancellationError.self) {
            try database.use { session in
                try session.transaction {
                    try session.run("INSERT INTO edition (added_at, title, seq) VALUES (0, 'Lalka', 1)")
                    throw CancellationError()
                }
            }
        }
        #expect(try database.titles() == [])
    }

    @Test func migrationKeepsTheDataAndACopyFromBefore() throws {
        let old = try opened()
        try old.addBook("Lalka")
        old.close()
        let migrated = try opened("ALTER TABLE edition ADD COLUMN note TEXT;\nPRAGMA user_version = 2;\n")
        #expect(try migrated.titles() == ["Lalka"])
        #expect(file("kopie/przed-migracja-z-1.db").exists)
    }

    @Test(arguments: [
        "CREATE TABLE extra (a);\nINSERT INTO edition (id) VALUES (9);\nPRAGMA user_version = 2;\n",
        "CREATE TABLE extra (a);\nDELETE FROM edition;\nPRAGMA user_version = 2;\n", "CREATE TABLE extra (a);\n",
    ])
    func brokenMigrationLeavesTheOldDatabase(_ sql: String) throws {
        let old = try opened()
        try old.addBook("Lalka")
        old.close()
        #expect { try self.opened(sql) } throws: { if case .notMigrated = $0 as? DatabaseProblem { true } else { false } }
        let again = try opened()
        #expect(try again.titles() == ["Lalka"])
        #expect(try again.use { try !$0.has("SELECT 1 FROM sqlite_schema WHERE name = 'extra'") })
    }

    @Test func newerDatabaseIsNotTouched() throws {
        try opened("PRAGMA user_version = 2;\n").close()
        let before = try Data(contentsOf: file("pg.db"))
        #expect { try self.opened() } throws: { if case .newer = $0 as? DatabaseProblem { true } else { false } }
        #expect(try Data(contentsOf: file("pg.db")) == before)
    }

    @Test func onlyTheThreeNewestCopiesStay() throws {
        let database = try opened()
        for _ in 0..<5 { try database.backUp() }
        #expect(database.backups().map(\.atMs) == [clock, clock - 1, clock - 2])
    }

    @Test func restoringACopyKeepsTheReplacedDataAndStartsANewInstallation() throws {
        let database = try opened()
        try database.addBook("Lalka")
        try database.backUp()
        try database.addBook("Faraon")
        let installation = try database.installation()
        try database.restore(try #require(database.backups().first))
        #expect(try database.titles() == ["Lalka"])
        #expect(try database.installation() != installation)

        try database.restore(try #require(database.backups().first))
        #expect(try database.titles() == ["Lalka", "Faraon"])
    }

    /// Time Machine brings back the database without the stamp, which stays out of its copies.
    @Test func databaseBroughtBackByTheSystemStartsANewInstallation() throws {
        let database = try opened()
        try database.addBook("Lalka")
        let installation = try database.installation()
        database.close()
        #expect(try file("pg.stamp").resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        try FileManager.default.removeItem(at: file("pg.stamp"))
        let again = try opened()
        #expect(try again.titles() == ["Lalka"])
        #expect(try again.installation() != installation)
    }

    @Test func damagedDatabaseIsReportedKeptAndReplacedOnlyOnRequest() throws {
        let database = try opened()
        for number in 0..<200 { try database.addBook("Książka numer \(number)") }
        try database.backUp()
        database.close()
        let damaged = try Data(contentsOf: file("pg.db")).spoiled
        try damaged.write(to: file("pg.db"))

        let broken = try self.database()
        #expect { try broken.open() } throws: { $0.isDamaged }
        #expect(try Data(contentsOf: file("pg.db")) == damaged)
        try broken.restore(try #require(broken.backups().first))
        #expect(try broken.titles().count == 200)
        #expect(try Data(contentsOf: setAside().appending(path: "pg.db")) == damaged)
    }

    @Test func lastChangesOfADamagedDatabaseAreSetAsideWithIt() throws {
        let running = try opened()
        for number in 0..<200 { try running.addBook("Książka numer \(number)") }
        try running.use { try $0.run("PRAGMA wal_checkpoint(TRUNCATE)") }
        try running.addBook("Ostatnia")
        let damaged = try Data(contentsOf: file("pg.db")).spoiled
        let wal = try Data(contentsOf: file("pg.db-wal"))
        #expect(!wal.isEmpty)
        running.close()
        try damaged.write(to: file("pg.db"))
        try wal.write(to: file("pg.db-wal"))

        let broken = try database()
        for _ in 0..<2 { #expect { try broken.open() } throws: { $0.isDamaged } }
        try broken.setAside()
        try broken.open()
        #expect(try Data(contentsOf: setAside().appending(path: "pg.db-wal")) == wal)
        #expect(!file("pg.db-wal.zachowany").exists)
    }

    @Test func emptiedOrLostDatabaseIsNotAFirstStart() throws {
        let database = try opened()
        try database.addBook("Lalka")
        try database.backUp()
        try database.backUp()
        database.close()
        try Data().write(to: file("pg.db"))
        try Data().write(to: database.backups()[0].file)
        #expect { try database.open() } throws: { $0.isDamaged }
        try FileManager.default.removeItem(at: file("pg.db"))
        #expect { try database.open() } throws: { $0.isDamaged }
        #expect(database.backups().map(database.isIntact) == [false, true])
        try database.restore(database.backups()[1])
        #expect(try database.titles() == ["Lalka"])
    }

    @Test func refusedFileIsReportedAndTheNextOpeningWorks() throws {
        let first = try opened()
        try first.addBook("Lalka")
        first.close()
        try FileManager.default.removeItem(at: file("pg.stamp"))
        try FileManager.default.createDirectory(at: file("pg.stamp/x"), withIntermediateDirectories: true)
        let database = try database()
        #expect { try database.open() } throws: { $0.isUnavailable }
        #expect(!database.isOpen)
        try FileManager.default.removeItem(at: file("pg.stamp"))
        try database.open()
        #expect(try database.titles() == ["Lalka"])
    }

    @Test func damagedCopyIsNotRestored() throws {
        let database = try opened()
        try database.addBook("Lalka")
        try database.backUp()
        let backup = try #require(database.backups().first)
        try Data(repeating: 1, count: 8_192).write(to: backup.file)
        #expect { try database.restore(backup) } throws: { $0.isDamaged }
        #expect(try database.titles() == ["Lalka"])
        #expect(!file("pg.db.new").exists)
        #expect(try FileManager.default.contentsOfDirectory(atPath: file("kopie").path).allSatisfy { !$0.hasSuffix(".new") })
    }
}

extension Database {
    fileprivate func addBook(_ title: String) throws {
        try use { try $0.run("INSERT INTO edition (added_at, title, seq) VALUES (0, ?, ?)", title, try $0.nextSeq()) }
    }

    fileprivate func titles() throws -> [String] { try use { try $0.all("SELECT title FROM edition ORDER BY id") { $0[0] } } }
    fileprivate func installation() throws -> String? { try use { try $0.one("SELECT installation FROM meta") { $0[0] } } }
}

extension Data {
    fileprivate var spoiled: Data { prefix(5_000) + Data(repeating: 0x55, count: count - 5_000) }
}

extension Error {
    fileprivate var isDamaged: Bool { if case .damaged = self as? DatabaseProblem { true } else { false } }
    fileprivate var isUnavailable: Bool { if case .unavailable = self as? DatabaseProblem { true } else { false } }
}
