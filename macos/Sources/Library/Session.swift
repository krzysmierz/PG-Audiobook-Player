import Foundation
import GRDB

typealias Value = (any DatabaseValueConvertible)?

/// Statements of one task on the only connection.
struct Session {
    let db: GRDB.Database

    func run(_ sql: String, _ values: Value...) throws { try db.execute(sql: sql, arguments: StatementArguments(values)) }

    func all<T>(_ sql: String, _ values: Value..., read: (Row) throws -> T) throws -> [T] {
        try Row.fetchAll(db, sql: sql, arguments: StatementArguments(values)).map(read)
    }

    func one<T>(_ sql: String, _ values: Value..., read: (Row) throws -> T?) throws -> T? {
        try Row.fetchOne(db, sql: sql, arguments: StatementArguments(values)).flatMap(read)
    }

    func long(_ sql: String, _ values: Value...) throws -> Int64 {
        guard let value = try Int64.fetchOne(db, sql: sql, arguments: StatementArguments(values)) else { throw CocoaError(.coderValueNotFound) }
        return value
    }

    func has(_ sql: String, _ values: Value...) throws -> Bool { try Row.fetchOne(db, sql: sql, arguments: StatementArguments(values)) != nil }

    func insert(_ sql: String, _ values: Value...) throws -> Int64 {
        try db.execute(sql: sql, arguments: StatementArguments(values))
        return db.lastInsertedRowID
    }

    /// Runs `block` completely or not at all.
    func transaction<T>(_ block: () throws -> T) throws -> T {
        var result: T?
        try db.inTransaction(.immediate) {
            result = try block()
            return .commit
        }
        return result!
    }

    /// The number of a change in the shared data, which the other device uses to ask for newer ones.
    func nextSeq() throws -> Int64 {
        try run("UPDATE meta SET seq = seq + 1")
        return try long("SELECT seq FROM meta")
    }
}

func json(_ value: some Encodable) throws -> String { String(decoding: try JSONEncoder().encode(value), as: UTF8.self) }
func fromJson<T: Decodable>(_ text: String) throws -> T { try JSONDecoder().decode(T.self, from: Data(text.utf8)) }
