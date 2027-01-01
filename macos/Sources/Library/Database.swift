import Domain
import Foundation
import GRDB

public enum DatabaseProblem: Error {
    case damaged
    /// Another process holds the file or the storage failed. The data can be fine.
    case unavailable(any Error)
    /// The database comes from a newer version of the app.
    case newer
    /// The migration failed and changed nothing.
    case notMigrated(any Error)
}

/// Numbered SQL files shared with Android.
public struct Migrations: Sendable {
    let files: [URL]

    public init(folder: URL) throws {
        files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "sql" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
        let names = (1...max(1, files.count)).map { String(format: "%04d.sql", $0) }
        guard files.map(\.lastPathComponent) == names else { throw CocoaError(.fileNoSuchFile) }
    }
}

public struct Backup: Equatable, Hashable, Sendable {
    let file: URL
    public let atMs: Int64
}

/// The database file and its copies. Holds the only connection, because SQLite up to 3.51.2 can damage a WAL database
/// used by two. Not safe for threads, `Library` keeps it on one queue.
public final class Database {
    private static let keptCopies = 3

    private let folder, file, wal, stampFile, copies: URL
    /// The WAL from before the last opening, kept until that succeeds. SQLite can delete the original of a damaged database.
    private let keptWal: URL
    private let migrations: Migrations
    private let now: () -> Int64
    private var connection: DatabaseQueue?
    private var latest: Int { migrations.files.count }

    public init(folder: URL, migrations: Migrations, now: @escaping () -> Int64 = { Date.now.ms }) {
        self.folder = folder
        self.migrations = migrations
        self.now = now
        file = folder.appending(path: "pg.db")
        wal = folder.appending(path: "pg.db-wal")
        keptWal = folder.appending(path: "pg.db-wal.zachowany")
        stampFile = folder.appending(path: "pg.stamp")
        copies = folder.appending(path: "kopie")
    }

    var isOpen: Bool { connection != nil }

    func use<T>(_ block: (Session) throws -> T) throws -> T {
        guard let connection else { throw DatabaseProblem.damaged }
        return try connection.writeWithoutTransaction { try block(Session(db: $0)) }
    }

    /// Never replaces a file it cannot open. That takes `setAside` or `restore`, chosen by the user.
    func open() throws {
        precondition(connection == nil)
        do {
            try reporting {
                try FileManager.default.createDirectory(at: copies, withIntermediateDirectories: true)
                try keepWal()
                connection = try connect()
                if try use({ try $0.long("PRAGMA user_version") }) > 0 {
                    try use(check)
                } else if stampFile.exists {
                    // There was a library here, so an empty file is a lost one and not the first start.
                    throw DatabaseProblem.damaged
                }
                try migrate()
                try stamp()
                try? FileManager.default.removeItem(at: keptWal)
            }
        } catch {
            close()
            throw error
        }
    }

    func close() {
        // A connection that cannot be closed still ends with its last reference.
        try? connection?.close()
        connection = nil
    }

    private func keepWal() throws {
        guard wal.size > 0, !keptWal.exists else { return }
        let draft = keptWal.appendingPathExtension("new")
        try draft.orRemoved {
            try? FileManager.default.removeItem(at: draft)
            try FileManager.default.copyItem(at: wal, to: draft)
            try draft.move(over: keptWal)
        }
    }

    private func reporting<T>(_ block: () throws -> T) throws -> T {
        do {
            return try block()
        } catch let error as DatabaseProblem {
            throw error
        } catch let error as DatabaseError where [.SQLITE_CORRUPT, .SQLITE_NOTADB].contains(error.resultCode) {
            throw DatabaseProblem.damaged
        } catch {
            throw DatabaseProblem.unavailable(error)
        }
    }

    private func connect() throws -> DatabaseQueue {
        var configuration = Configuration()
        configuration.prepareDatabase { db in
            try db.execute(
                sql: """
                    PRAGMA locking_mode = EXCLUSIVE; PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;
                    PRAGMA fullfsync = ON; PRAGMA checkpoint_fullfsync = ON
                    """)
        }
        return try DatabaseQueue(path: file.path, configuration: configuration)
    }

    private func check(_ session: Session) throws {
        guard try session.one("PRAGMA quick_check(1)", read: { $0[0] as String }) == "ok" else { throw DatabaseProblem.damaged }
    }

    // MARK: Migrations

    private func migrate() throws {
        let version = Int(try use { try $0.long("PRAGMA user_version") })
        if version > latest { throw DatabaseProblem.newer }
        if version == latest { return }
        do {
            if version > 0 { try copy(to: copies.appending(path: "przed-migracja-z-\(version).db")) }
            try use { session in
                try session.transaction {
                    let before = version > 0 ? try counts(session) : nil
                    for next in migrations.files[version...] { try session.db.execute(sql: String(contentsOf: next, encoding: .utf8)) }
                    let isWhole = try session.long("PRAGMA user_version") == latest
                    let keepsReferences = try !session.has("PRAGMA foreign_key_check")
                    let keepsRows = try before == nil || before == counts(session)
                    guard isWhole, keepsReferences, keepsRows else { throw CocoaError(.fileReadCorruptFile) }
                }
            }
        } catch {
            throw DatabaseProblem.notMigrated(error)
        }
    }

    private func counts(_ session: Session) throws -> [Int64] {
        try ["edition", "listening", "history"].map { try session.long("SELECT count(*) FROM \($0)") }
    }

    /// A database that does not match the file beside it is an older copy, so its counters must not be used again.
    private func stamp() throws {
        let next = UUID().uuidString
        try use { session in
            let saved = try session.one("SELECT stamp FROM meta") { $0[0] as String }
            try session.transaction {
                guard let saved else {
                    return try session.run("INSERT INTO meta (installation, stamp) VALUES (?, ?)", UUID().uuidString, next)
                }
                try session.run("UPDATE meta SET stamp = ?", next)
                if saved != (try? String(contentsOf: stampFile, encoding: .utf8)) {
                    try session.run("UPDATE meta SET installation = ?, handed_over = NULL", UUID().uuidString)
                    try session.run("UPDATE listening SET spent = 0")
                }
            }
        }
        try Data(next.utf8).write(to: stampFile, options: .atomic)
        // Time Machine would bring it back together with an older database, and the two would match.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var file = stampFile
        try file.setResourceValues(values)
    }

    // MARK: Copies

    /// Newest first.
    func backups() -> [Backup] {
        let files = (try? FileManager.default.contentsOfDirectory(at: copies, includingPropertiesForKeys: nil)) ?? []
        return files.compactMap { file in
            file.lastPathComponent.wholeMatch(of: /kopia-([0-9]+)\.db/).flatMap { Int64($0.output.1) }.map { Backup(file: file, atMs: $0) }
        }.sorted { $0.atMs > $1.atMs }
    }

    func backUp() throws {
        try reporting { try copy(to: copies.appending(path: "kopia-\(now()).db")) }
        rotate()
    }

    private func rotate() {
        for backup in backups().dropFirst(Self.keptCopies) { try? FileManager.default.removeItem(at: backup.file) }
    }

    /// A copy gets its name only after it has been checked, so a failed one never replaces a good one.
    private func copy(to target: URL) throws {
        let draft = target.appendingPathExtension("new")
        try? FileManager.default.removeItem(at: draft)
        try draft.orRemoved {
            try use { try $0.run("VACUUM INTO ?", draft.path) }
            try verify(draft)
            let handle = try FileHandle(forUpdating: draft)
            try handle.synchronize()
            try handle.close()
            try draft.move(over: target)
        }
    }

    private func verify(_ copy: URL) throws {
        try reporting {
            var configuration = Configuration()
            configuration.readonly = true
            let opened = try DatabaseQueue(path: copy.path, configuration: configuration)
            defer { try? opened.close() }
            try opened.read { db in
                let session = Session(db: db)
                try check(session)
                let version = try session.long("PRAGMA user_version")
                if version > latest { throw DatabaseProblem.newer }
                if version < 1 { throw DatabaseProblem.damaged }
            }
        }
    }

    func isIntact(_ backup: Backup) -> Bool { (try? verify(backup.file)) != nil }

    /// The replaced database stays among the copies, a damaged one under its own name. Without a database but with its
    /// stamp, which is what an interruption here leaves, `open` reports a damaged library.
    func restore(_ backup: Backup) throws {
        try reporting {
            try verify(backup.file)
            let draft = folder.appending(path: "pg.db.new")
            try draft.orRemoved {
                try? FileManager.default.removeItem(at: draft)
                try FileManager.default.copyItem(at: backup.file, to: draft)
                if isOpen {
                    try copy(to: copies.appending(path: "kopia-\(now()).db"))
                    close()
                    // On a full disk closing can leave it behind, and it must not be read into the restored database.
                    if wal.exists { try FileManager.default.removeItem(at: wal) }
                } else {
                    try moveAside()
                }
                try draft.move(over: file)
            }
            // Without this even a copy made a moment ago counts as the current state.
            try? FileManager.default.removeItem(at: stampFile)
        }
        rotate()
        try open()
    }

    /// Together with the WAL file, which holds the last changes.
    func setAside() throws {
        try reporting {
            try moveAside()
            if stampFile.exists { try FileManager.default.removeItem(at: stampFile) }
        }
    }

    private func moveAside() throws {
        precondition(connection == nil)
        let target = folder.appending(path: "uszkodzona-\(now())")
        try FileManager.default.createDirectory(at: target, withIntermediateDirectories: true)
        for old in [file, wal] where old.exists { try old.move(over: target.appending(path: old.lastPathComponent)) }
        if keptWal.exists { try keptWal.move(over: target.appending(path: wal.lastPathComponent)) }
    }
}

extension URL {
    var exists: Bool { FileManager.default.fileExists(atPath: path) }
    fileprivate var size: Int { (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? Int) ?? 0 }

    fileprivate func move(over target: URL) throws {
        guard rename(path, target.path) == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
    }

    /// An unfinished file would take the last space that the progress needs.
    fileprivate func orRemoved(_ write: () throws -> Void) throws {
        do {
            try write()
        } catch {
            try? FileManager.default.removeItem(at: self)
            throw error
        }
    }
}
