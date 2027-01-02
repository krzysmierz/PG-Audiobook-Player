import Domain
import Foundation
import os

/// Connects synchronization with the library and the player. The player owns the listening of the open book, the database
/// that of all others.
@MainActor public final class BookSync: SyncedBooks {
    private let library: Library
    private let shared: SharedLibrary
    private let player: any SyncedPlayer
    /// The disk has refused a place, which lives only in memory. Until it is saved, nothing from the other device may
    /// replace it.
    private let isNotSaved: () -> Bool
    /// A book that is not in the player has another listening now.
    public var onChanged: (Int64) -> Void = { _ in }

    public init(library: Library, shared: SharedLibrary, player: any SyncedPlayer, isNotSaved: @escaping () -> Bool) {
        (self.library, self.shared, self.player, self.isNotSaved) = (library, shared, player, isNotSaved)
    }

    public var installation: String { library.installation }
    public var openId: Int64? { player.openBook?.id }
    public func uid(of id: Int64) async -> String? { await attempt { try await self.shared.uid(of: id) } ?? nil }
    public var isPlaying: Bool { player.isPlaying }
    public func pause() { player.pause() }

    public func open() async -> SyncedBook? {
        guard let id = openId, let uid = await uid(of: id) else { return nil }
        return await find(uid)
    }

    public func find(_ uid: String) async -> SyncedBook? {
        guard let found = await attempt({ try await self.shared.opened(uid) }) ?? nil else { return nil }
        guard let open = player.openBook, open.id == found.book.id else { return found.synced }
        player.saveNow()
        return live(found)
    }

    /// With what the player knows. Nil while it still has another list of files.
    private func live(_ found: (book: Book, synced: SyncedBook)) -> SyncedBook? {
        guard let open = player.openBook, let listening = player.openListening?.moved(from: open.tracks, to: found.book.tracks) else { return nil }
        var synced = found.synced
        (synced.listening, synced.isOpen, synced.isPlaying) = (listening, true, player.isPlaying)
        return synced
    }

    public func touched() async -> [SyncedBook] { await attempt { try await self.shared.touchedBooks() } ?? [] }
    public func openQuestions() async -> [SyncedBook] { await attempt { try await self.shared.openQuestions() } ?? [] }

    public func change<T: Sendable>(_ uid: String, _ edit: @escaping @Sendable (SyncedBook) -> (SyncChange?, T)) async -> Saving<T> {
        if isNotSaved() { return .refused }
        guard let found = await attempt({ try await self.shared.opened(uid) }) else { return .refused }
        guard let found else { return .unknown }
        if player.openBook?.id == found.book.id { return await changeOpen(found, edit) }
        guard let result = await attempt({ try await self.shared.change(uid, edit) }) else { return .refused }
        onChanged(found.book.id)
        return result.map { .saved($0) } ?? .unknown
    }

    private func changeOpen<T: Sendable>(_ found: (book: Book, synced: SyncedBook), _ edit: (SyncedBook) -> (SyncChange?, T)) async -> Saving<T> {
        player.saveNow()
        guard let open = player.openBook, let before = player.openListening, let now = live(found) else { return .refused }
        let (edited, result) = edit(now)
        // Written also without a change, because the other device may hear about the current place only when it is on disk.
        let change = edited ?? SyncChange(now.listening, conflict: now.conflict)
        guard let next = change.listening.moved(from: found.book.tracks, to: open.tracks) else { return .refused }
        // Before the disk answers, so that a save of the player started meanwhile already contains this change.
        let takeBack = next != before ? player.take(next) : nil
        let saving = shared.saveOpen(found.book, change, isPlaying: player.isPlaying)
        guard await attempt({ try await saving.value }) != nil else {
            if player.openBook?.id == open.id, player.openListening == next { takeBack?() }
            return .refused
        }
        return .saved(result)
    }

    public func outcome(_ command: String) async -> SyncResult? { await attempt { try await self.shared.outcome(command) } ?? nil }
    public func keep(_ command: String, _ result: SyncResult) async { await attempt { try await self.shared.keep(command, result) } }

    public func received() async -> [String: Int64] { await attempt { try await self.shared.received() } ?? [:] }
    public func changed(since seq: Int64) async -> SharedSeries? { await attempt { try await self.shared.changed(since: seq) } }
    public func copies() async -> [String: Copies] { await attempt { try await self.shared.copies() } ?? [:] }
    public func cover(_ hash: String) async -> Data? { await attempt { try await self.shared.cover(hash) } ?? nil }
    public func missingCovers(_ part: SharedPart) async -> [String] { await attempt { try await self.shared.missingCovers(part) } ?? [] }
    public func saveCover(_ hash: String, _ jpeg: Data) async -> Bool { await attempt { try await self.shared.saveCover(hash, jpeg) } != nil }
    public func forgetPartner() async { await attempt { try await self.shared.forgetPartner() } }

    public func take(_ part: SharedPart, from installation: String) async -> Bool {
        guard let refused = await attempt({ try await self.shared.refused(part) }) else { return false }
        let me = self.installation
        for removal in refused {
            let saving = await change(removal.uid) { book in
                var next = book.listening
                next.outlast(removal.revision, by: me)
                return (SyncChange(next, conflict: book.conflict), true)
            }
            if saving.isRefused { return false }
        }
        return await attempt { try await self.shared.apply(part, from: installation) } != nil
    }

    @discardableResult
    private func attempt<T>(_ work: () async throws -> T) async -> T? {
        do {
            return try await work()
        } catch {
            Logger(subsystem: "pg.audiobook.player", category: "sync").error("The library refused: \(error)")
            return nil
        }
    }
}
