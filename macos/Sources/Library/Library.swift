import Domain
import Foundation
import GRDB
import os

private let dayMs: Int64 = 24 * 3_600_000
private let historyMs = 90 * dayMs

/// Why a book needs attention, from the worst.
public enum BookProblem: Sendable { case gone, changed, damaged, incomplete }

public struct LibraryBook: Identifiable, Equatable, Hashable, Sendable {
    public let id: Int64
    public let title: String
    public let author, coverHash: String?
    public let lengthMs, placeMs, furthestMs: Int64?
    public let isStarted, isFinished, isShelved: Bool
    public let ratePercent: Int
    public let addedAtMs: Int64
    public let listenedAtMs: Int64?
    public let files: Int
    public let problem: BookProblem?
    /// The name of the book for the other device. Nil until all files have been read.
    public let uid: String?
    /// Files of the book on this device, also those that cannot be reached now. Without them the book is only known from the
    /// other one.
    public let hasCopy: Bool
    /// Nil when the other device has not told yet.
    public let partnerCopy: Copies?
    /// The `uid` of another recording that the user counts as the same book.
    public let linked: String?

    public var isOnPartner: Bool { partnerCopy == .partial || partnerCopy == .complete }
}

/// An entry of **Historia pozycji**. `finishedAtMs` is the end of its cycle.
public struct PastPlace: Identifiable, Equatable, Sendable {
    public let id: String
    public let entry: HistoryEntry
    /// The end of its cycle and the progress in it.
    public let finishedAtMs: Int64?
    public let cycleFurthest: TrackPosition?
    public let isUndone: Bool
}

/// For the list of files of a book.
public struct TrackFile: Equatable, Sendable {
    public enum State: String, Sendable { case ready, new, changed, damaged, missing }

    public let name: String
    public let durationMs: Int64?
    public let state: State
}

public struct BookFile: Equatable, Sendable {
    public let trackId: Int64
    public let url: URL
    let size: Int64

    /// Looks at the disk. A file of another size waits for the import, because it can be another recording.
    public var canPlay: Bool { FileTree.canPlay(url, size: size) }
}

/// Another copy of the same book has taken its place.
public struct BookGone: Error {}

/// The only way to the data. Every task runs on one queue, in the order of the calls.
public final class Library: @unchecked Sendable {
    /// Grows after every change except for listening.
    public let changes: AsyncStream<Void>
    /// Every saved place, so one each few seconds while a book plays.
    public let saves: AsyncStream<Void>
    /// After every change that the other device gets as a record, such as a new place in the history.
    public let sharedChanges: AsyncStream<Void>

    private let queue = DispatchQueue(label: "library", qos: .userInitiated)
    private let didChange, didSave, didNumber: AsyncStream<Void>.Continuation
    private let ownInstallation = OSAllocatedUnfairLock(initialState: "")

    // Used only on the queue.
    private let database: Database
    let now: @Sendable () -> Int64
    private var joined: [Int64: Joined] = [:]

    public init(_ database: sending Database, now: @escaping @Sendable () -> Int64 = { Date.now.ms }) {
        self.database = database
        self.now = now
        (changes, didChange) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(1))
        (saves, didSave) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(1))
        (sharedChanges, didNumber) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(1))
    }

    /// Counts the own changes in revisions. A restored copy gets another one.
    public var installation: String { ownInstallation.withLock { $0 } }

    private func perform<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { continuation.resume(with: Result(catching: work)) }
        }
    }

    public func open() async throws { try await opening { try self.database.open() } }
    public func restore(_ backup: Backup) async throws { try await opening { try self.database.restore(backup) } }

    public func startEmpty() async throws {
        try await opening {
            try self.database.setAside()
            try self.database.open()
        }
    }

    private func opening(_ open: @escaping @Sendable () throws -> Void) async throws {
        try await perform {
            try open()
            self.joined = [:]
            let installation = try self.database.use { try $0.one("SELECT installation FROM meta") { $0[0] as String } }
            self.ownInstallation.withLock { $0 = installation! }
            // For books imported before their speeds had revisions, and before the player opens one of them. If the disk
            // refuses, the next start tries again.
            try? self.database.use { session in try session.transaction { try self.claimRates(session) } }
        }
        didChange.yield()
    }

    public func isOpen() async -> Bool { (try? await perform { self.database.isOpen }) ?? false }

    /// For the end of the app. Waits for the last saves and moves them from the WAL to the database.
    public func closeNow() { queue.sync { database.close() } }

    /// Only those that can be restored.
    public func backups() async -> [Backup] {
        (try? await perform { self.database.backups().filter(self.database.isIntact) }) ?? []
    }

    public func backUp() async throws { try await perform { try self.database.backUp() } }

    public func backUpDaily() async throws {
        try await perform {
            let last = self.database.backups().first(where: self.database.isIntact)?.atMs ?? 0
            if self.now() - last >= dayMs { try self.database.backUp() }
        }
    }

    func read<T: Sendable>(_ block: @escaping @Sendable (Session) throws -> T) async throws -> T {
        try await perform { try self.database.use(block) }
    }

    @discardableResult
    func write<T: Sendable>(_ block: @escaping @Sendable (Session) throws -> T) async throws -> T {
        let result = try await perform { try self.database.use { session in try session.transaction { try block(session) } } }
        didChange.yield()
        didNumber.yield()
        return result
    }

    /// Like `write`, for what only the listening and the other device see.
    @discardableResult
    func saving<T: Sendable>(_ block: @escaping @Sendable (Session) throws -> T) async throws -> T {
        try await perform { try self.save(block) }
    }

    private func save<T>(_ block: (Session) throws -> T) throws -> T {
        try database.use { session in
            let before = try session.long("SELECT seq FROM meta")
            let result = try session.transaction { try block(session) }
            if try session.long("SELECT seq FROM meta") != before { didNumber.yield() }
            didSave.yield()
            return result
        }
    }

    /// Queued at once, in the order of the calls. Fails when the disk refuses.
    func savingLater(_ block: @escaping @Sendable (Session) throws -> Void) -> Task<Void, any Error> {
        let (result, continuation) = AsyncThrowingStream.makeStream(of: Never.self)
        queue.async {
            do {
                try self.save(block)
                continuation.finish()
            } catch {
                continuation.finish(throwing: error)
            }
        }
        return Task { for try await _ in result {} }
    }

    // MARK: Lists

    public func books() async throws -> [LibraryBook] {
        func knownSum(_ before: String) -> String {
            "(SELECT CASE WHEN count(*) = count(duration_ms) THEN coalesce(sum(duration_ms), 0) END FROM track WHERE edition_id = e.id \(before))"
        }
        func filesIn(_ states: String) -> String {
            """
            (SELECT count(DISTINCT cf.track_id) FROM copy_file cf JOIN file f ON f.id = cf.file_id JOIN source s ON s.id = f.source_id
                WHERE cf.edition_id = e.id AND f.state IN (\(states)) AND s.state NOT IN ('unavailable', 'no_permission'))
            """
        }
        let sql = """
            SELECT e.id, e.title, e.author, e.cover, \(knownSum("")),
                min(l.place_ms, coalesce(p.duration_ms, l.place_ms)) + \(knownSum("AND position < p.position")),
                min(c.furthest_ms, coalesce(u.duration_ms, c.furthest_ms)) + \(knownSum("AND position < u.position")), p.position > 0 OR l.place_ms > 0 OR u.position > 0 OR c.furthest_ms > 0,
                c.finished_at IS NOT NULL, l.rate_percent, e.added_at, l.listened_at, (SELECT count(*) FROM track WHERE edition_id = e.id),
                \(filesIn("'new', 'ready'")), \(filesIn("'changed'")), \(filesIn("'damaged'")), coalesce(o.value, '0') = '1',
                e.uid, EXISTS (SELECT 1 FROM copy WHERE edition_id = e.id), e.partner_copy,
                (SELECT value FROM override WHERE edition_id = e.id AND field = 'linked')
            FROM edition e JOIN listening l ON l.edition_id = e.id JOIN cycle c ON c.edition_id = e.id AND c.id = l.cycle
                JOIN track p ON p.id = l.place_track JOIN track u ON u.id = c.furthest_track
                LEFT JOIN override o ON o.edition_id = e.id AND o.field = 'shelved'
            """
        return try await read { session in
            try session.all(sql) { row in
                let (files, ready, changed, damaged): (Int, Int, Int, Int) = (row[12], row[13], row[14], row[15])
                let (hasCopy, partnerCopy) = (row[18] as Bool, Copies(rawValue: (row[19] as String).uppercased()))
                // A book that is only on the other device is not a problem here.
                let isElsewhere = !hasCopy && (partnerCopy == .partial || partnerCopy == .complete)
                let problem: BookProblem? =
                    ready == files || isElsewhere ? nil : changed > 0 ? .changed : damaged > 0 ? .damaged : ready == 0 ? .gone : .incomplete
                return LibraryBook(
                    id: row[0], title: row[1], author: row[2], coverHash: row[3], lengthMs: row[4], placeMs: row[5], furthestMs: row[6],
                    isStarted: row[7], isFinished: row[8], isShelved: row[16], ratePercent: row[9], addedAtMs: row[10], listenedAtMs: row[11],
                    files: files, problem: problem, uid: row[17], hasCopy: hasCopy, partnerCopy: partnerCopy, linked: row[20])
            }
        }
    }

    public func cover(_ hash: String) async throws -> Data? {
        try await read { try $0.one("SELECT jpeg FROM cover WHERE hash = ?", hash) { $0[0] as Data } }
    }

    /// Tracks without their `url`, which `files` help to find.
    public func book(_ id: Int64) async throws -> Book? { try await read { try self.readBook($0, id) } }

    func readBook(_ session: Session, _ id: Int64) throws -> Book? {
        let tracks = try session.all(
            """
            SELECT t.id, t.duration_ms, coalesce((SELECT f.path FROM copy_file cf JOIN file f ON f.id = cf.file_id
                WHERE cf.track_id = t.id ORDER BY f.state = 'missing', f.id LIMIT 1), '')
            FROM track t WHERE t.edition_id = ? ORDER BY t.position
            """, id
        ) { Track(id: $0[0], path: $0[2], durationMs: $0[1]) }
        let index = Dictionary(uniqueKeysWithValues: tracks.enumerated().map { ($1.id, $0) })
        func place(_ row: Row, _ column: Int) -> TrackPosition? {
            (row[column] as Int64?).map { TrackPosition(track: index[$0]!, offsetMs: row[column + 1]) }
        }
        let chapters = try session.all("SELECT title, track_id, offset_ms FROM chapter WHERE edition_id = ?", id) {
            ChapterStart(title: $0[0], place: place($0, 1)!)
        }.sorted { $0.place < $1.place }
        let found = try session.one(
            """
            SELECT l.place_track, l.place_ms, c.furthest_track, c.furthest_ms, l.interruption_track, l.interruption_ms, l.paused_at, l.cycle,
                c.finished_at, l.revision, l.spent, l.rate_percent, l.rate_revision
            FROM listening l JOIN cycle c ON c.edition_id = l.edition_id AND c.id = l.cycle WHERE l.edition_id = ?
            """, id
        ) { row in
            var listening = Listening(pausedAtMs: row[6])
            listening.place = place(row, 0)!
            listening.furthest = place(row, 2)!
            listening.interruption = place(row, 4)
            listening.cycle = row[7]
            listening.finishedAtMs = row[8]
            listening.revision = try fromJson(row[9])
            listening.spent = row[10]
            listening.ratePercent = row[11]
            listening.rateRevision = try fromJson(row[12])
            listening.fit(tracks.map(\.durationMs))
            return listening
        }
        guard let listening = found else { return nil }
        return try session.one("SELECT title, author, narrator, cover FROM edition WHERE id = ?", id) {
            Book(
                id: id, title: $0[0], author: $0[1], narrator: $0[2], coverHash: $0[3], tracks: tracks, embeddedChapters: chapters,
                listening: listening)
        }
    }

    /// The best file for each track that this device may be able to open, a damaged one last. Another recording must not
    /// play with the progress of this one, so a changed file waits for the user, and for its hash when the size differs.
    public func files(_ id: Int64) async throws -> [BookFile] {
        let files = try await read { session in
            try session.all(
                """
                SELECT cf.track_id, s.location, f.path, f.size FROM copy_file cf JOIN file f ON f.id = cf.file_id JOIN copy c ON c.id = cf.copy_id
                    JOIN source s ON s.id = f.source_id JOIN track t ON t.id = cf.track_id
                WHERE cf.edition_id = ? AND f.state NOT IN ('missing', 'changed') AND (f.state <> 'new' OR f.size = t.size)
                    AND s.state NOT IN ('unavailable', 'no_permission')
                ORDER BY f.state NOT IN ('ready', 'new'), c.preferred DESC, c.id
                """, id
            ) {
                BookFile(trackId: $0[0], url: FileTree.url(location: String(decoding: $0[1] as Data, as: UTF8.self), path: $0[2]), size: $0[3])
            }
        }
        var known = Set<Int64>()
        return files.filter { known.insert($0.trackId).inserted }
    }

    public func trackFiles(_ id: Int64) async throws -> [TrackFile] {
        try await read { session in
            try session.all(
                """
                SELECT coalesce(f.path, ''), t.duration_ms, CASE WHEN f.id IS NULL OR s.state IN ('unavailable', 'no_permission') THEN 'missing' ELSE f.state END
                FROM track t LEFT JOIN file f ON f.id =
                    (SELECT cf.file_id FROM copy_file cf JOIN file o ON o.id = cf.file_id JOIN source os ON os.id = o.source_id WHERE cf.track_id = t.id
                        ORDER BY os.state IN ('unavailable', 'no_permission'), o.state NOT IN ('ready', 'new'), o.id LIMIT 1)
                    LEFT JOIN source s ON s.id = f.source_id
                WHERE t.edition_id = ? ORDER BY t.position
                """, id
            ) { TrackFile(name: fileName($0[0]), durationMs: $0[1], state: TrackFile.State(rawValue: $0[2]) ?? .missing) }
        }
    }

    /// The folder that holds or held the files of the book.
    public func sourceOf(_ book: Int64) async throws -> Int64? {
        try await read { try $0.one("SELECT source_id FROM copy WHERE edition_id = ? ORDER BY id", book) { $0[0] } }
    }

    // MARK: Listening

    /// Queued at once, so a pause is saved even when the app ends right after it. Fails when the disk refuses.
    public func save(_ book: Book, _ listening: Listening, _ history: [HistoryEntry] = [], isPlaying: Bool = false) -> Task<Void, any Error> {
        savingLater { try self.writeListening($0, book, listening, history, isPlaying: isPlaying) }
    }

    /// For a book that is not in the player.
    public func change(_ id: Int64, _ edit: @escaping @Sendable (inout Listening) -> Void) async throws {
        try await saving { session in
            guard let book = try self.readBook(session, id) else { return }
            var listening = book.listening
            edit(&listening)
            try self.writeListening(session, book, listening, [], isPlaying: false)
        }
    }

    /// `true` until the next start, when the book has become a copy of another one.
    public func isJoined(_ id: Int64) async -> Bool { (try? await perform { self.joined[id] != nil }) ?? false }

    /// What became of a merged book, for the saves that began before the player has learned about it.
    private struct Joined {
        let into: Int64
        let tracks: [Int64: Int64]
        var cycles: [String: String]
        var hasSaved = false
    }

    /// The user still listens to the merged copy, so its place is the newest one.
    private func writeJoined(
        _ session: Session, _ book: Book, _ listening: Listening, _ history: [HistoryEntry], isPlaying: Bool
    ) throws {
        guard var joined = joined[book.id], let kept = try readBook(session, joined.into) else { throw BookGone() }
        let tracks = try book.tracks.map { track in
            guard let id = joined.tracks[track.id] else { throw BookGone() }
            return Track(id: id, path: track.path, durationMs: track.durationMs)
        }
        guard var moved = listening.moved(from: tracks, to: kept.tracks) else { throw BookGone() }
        let cycle = joined.cycles[moved.cycle] ?? moved.cycle
        // The user can have finished the other book since.
        if moved.finishedAtMs == nil,
            try session.has("SELECT 1 FROM cycle WHERE edition_id = ? AND id = ? AND finished_at IS NOT NULL", kept.id, cycle)
        {
            joined.cycles[moved.cycle] = UUID().uuidString
            self.joined[book.id] = joined
        }
        moved.cycle = joined.cycles[moved.cycle] ?? moved.cycle
        if moved.cycle == kept.listening.cycle { moved.furthest = max(moved.furthest, kept.listening.furthest) }
        var entries = history.compactMap { $0.moved(from: tracks, to: kept.tracks) }
        for index in entries.indices { entries[index].cycle = joined.cycles[entries[index].cycle] ?? entries[index].cycle }
        if !joined.hasSaved, !kept.listening.isUntouched, kept.listening.place != moved.place {
            entries.insert(kept.listening.history(nowMs: now()), at: 0)
        }
        try writeListening(session, kept, kept.listening.replaced(with: moved, by: installation), entries, isPlaying: isPlaying)
        self.joined[book.id]?.hasSaved = true
    }

    func writeListening(_ session: Session, _ book: Book, _ listening: Listening, _ history: [HistoryEntry], isPlaying: Bool) throws {
        guard try session.has("SELECT 1 FROM edition WHERE id = ?", book.id) else {
            return try writeJoined(session, book, listening, history, isPlaying: isPlaying)
        }
        func id(_ place: TrackPosition) -> Int64 { book.tracks[place.track].id }
        let isNew = try !session.has(
            "SELECT 1 FROM cycle WHERE edition_id = ? AND id = ? AND finished_at IS ?", book.id, listening.cycle, listening.finishedAtMs)
        // While the cycle lasts, the current state goes to the other device by itself, without a number.
        let seq = isNew ? try session.nextSeq() : nil
        try session.run(
            """
            INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO UPDATE SET started_at = coalesce(started_at, excluded.started_at), finished_at = excluded.finished_at,
                furthest_track = excluded.furthest_track, furthest_ms = excluded.furthest_ms, seq = coalesce(?, seq)
            """,
            book.id, listening.cycle, isPlaying ? now() : nil, listening.finishedAtMs, id(listening.furthest), listening.furthest.offsetMs,
            seq ?? 0, seq)
        try session.run(
            """
            UPDATE listening SET cycle = ?, place_track = ?, place_ms = ?, interruption_track = ?, interruption_ms = ?, paused_at = ?,
                listened_at = coalesce(?, listened_at), revision = ?, spent = ?, rate_percent = ?, rate_revision = ? WHERE edition_id = ?
            """,
            listening.cycle, id(listening.place), listening.place.offsetMs, listening.interruption.map(id), listening.interruption?.offsetMs,
            listening.pausedAtMs, isPlaying ? now() : nil, try json(listening.revision), listening.spent, listening.ratePercent,
            try json(listening.rateRevision), book.id)
        for entry in history { try remember(session, book, entry) }
        if !history.isEmpty { try session.run("DELETE FROM history WHERE at < ?", now() - historyMs) }
    }

    func remember(_ session: Session, _ book: Book, _ entry: HistoryEntry) throws {
        try session.run(
            "INSERT INTO history (id, edition_id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            UUID().uuidString, book.id, entry.cycle, book.tracks[entry.place.track].id, entry.place.offsetMs, book.tracks[entry.furthest.track].id,
            entry.furthest.offsetMs, entry.atMs, try session.nextSeq())
    }

    private struct Cycle {
        let id: String
        let startedAt, finishedAt: Int64?
        let track, offsetMs: Int64
    }

    /// Both editions have the same files, paired in `tracks`. The later listening holds and the other place goes to the
    /// history. Everything else that the user did in `from` moves to `into`, because `from` is deleted after this.
    func joinListening(_ session: Session, from: Int64, into: Int64, tracks: [Int64: Int64]) throws {
        guard let lost = try readBook(session, from), let kept = try readBook(session, into) else { return }
        func listenedAt(_ id: Int64) throws -> Int64? { try session.one("SELECT listened_at FROM listening WHERE edition_id = ?", id) { $0[0] } }
        let lostWins = try !lost.listening.isUntouched
            && (kept.listening.isUntouched || listenedAt(from) ?? 0 > listenedAt(into) ?? 0)

        func cycles(_ edition: Int64) throws -> [Cycle] {
            try session.all("SELECT id, started_at, finished_at, furthest_track, furthest_ms FROM cycle WHERE edition_id = ?", edition) {
                Cycle(id: $0[0], startedAt: $0[1], finishedAt: $0[2], track: $0[3], offsetMs: $0[4])
            }
        }
        let present = try cycles(into)
        // The first cycle has the same name everywhere. Two of them become one unless either is finished, because a late save
        // of the other one would undo that.
        var names: [String: String] = [:]
        for cycle in try cycles(from) {
            let same = present.first { $0.id == cycle.id }
            let isOpen = cycle.finishedAt == nil && same?.finishedAt == nil
            let joins = isOpen && (!lostWins || cycle.id != lost.listening.cycle || cycle.id == kept.listening.cycle)
            let name = same == nil || joins ? cycle.id : UUID().uuidString
            if name != same?.id, !lost.listening.isUntouched {
                try session.run(
                    "INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    into, name, cycle.startedAt, cycle.finishedAt, tracks[cycle.track], cycle.offsetMs, try session.nextSeq())
            }
            names[cycle.id] = name
        }
        let history = try session.all("SELECT id, cycle, place_track, furthest_track FROM history WHERE edition_id = ?", from) {
            (id: $0[0] as String, cycle: $0[1] as String, place: $0[2] as Int64, furthest: $0[3] as Int64)
        }
        for entry in history {
            try session.run(
                "UPDATE history SET edition_id = ?, cycle = ?, place_track = ?, furthest_track = ?, seq = ? WHERE id = ?",
                into, names[entry.cycle] ?? entry.cycle, tracks[entry.place], tracks[entry.furthest], try session.nextSeq(), entry.id)
        }
        try session.run("UPDATE OR IGNORE override SET edition_id = ?, seq = ? WHERE edition_id = ?", into, try session.nextSeq(), from)
        joined[from] = Joined(into: into, tracks: tracks, cycles: names)
        if lost.listening.isUntouched { return }

        let paired = lost.tracks.map { Track(id: tracks[$0.id]!, path: $0.path, durationMs: $0.durationMs) }
        guard var state = lost.listening.moved(from: paired, to: kept.tracks) else { return }
        state.cycle = names[state.cycle]!
        if !lostWins {
            try remember(session, kept, state.history(nowMs: now()))
            var own = kept.listening
            guard state.cycle == own.cycle, state.furthest > own.furthest else { return }
            own.move(to: own.place, furthest: state.furthest, interruption: own.interruption, pausedAtMs: own.pausedAtMs, by: installation)
            return try writeListening(session, kept, own, [], isPlaying: false)
        }
        if state.cycle == kept.listening.cycle { state.furthest = max(kept.listening.furthest, state.furthest) }
        let replaced = kept.listening.isUntouched ? [] : [kept.listening.history(nowMs: now())]
        try writeListening(session, kept, kept.listening.replaced(with: state, by: installation), replaced, isPlaying: false)
        try session.run("UPDATE listening SET listened_at = coalesce(?, listened_at) WHERE edition_id = ?", try listenedAt(from), into)
    }

    /// Newest first.
    public func history(_ book: Int64) async throws -> [PastPlace] {
        try await read { session in
            let tracks = try session.all("SELECT id FROM track WHERE edition_id = ? ORDER BY position", book) { $0[0] as Int64 }
            return try session.all(
                """
                SELECT h.id, h.cycle, h.place_track, h.place_ms, h.furthest_track, h.furthest_ms, h.at, h.undone, c.finished_at, c.furthest_track, c.furthest_ms
                FROM history h LEFT JOIN cycle c ON c.edition_id = h.edition_id AND c.id = h.cycle
                WHERE h.edition_id = ? AND h.at >= ? ORDER BY h.at DESC, h.seq DESC
                """, book, self.now() - historyMs
            ) { row in
                func place(_ column: Int) -> TrackPosition { TrackPosition(track: tracks.firstIndex(of: row[column])!, offsetMs: row[column + 1]) }
                return PastPlace(
                    id: row[0], entry: HistoryEntry(cycle: row[1], place: place(2), furthest: place(4), atMs: row[6]), finishedAtMs: row[8],
                    cycleFurthest: (row[9] as Int64?) == nil ? nil : place(9), isUndone: row[7])
            }
        }
    }

    /// The place has been used by **Cofnij**.
    public func markUndone(_ entry: String) async throws {
        try await write { try $0.run("UPDATE history SET undone = 1, seq = ? WHERE id = ? AND undone = 0", try $0.nextSeq(), entry) }
    }

    /// **Odłóż książkę** and back.
    public func setShelved(_ book: Int64, _ isShelved: Bool) async throws {
        try await override(book, "shelved", isShelved ? "1" : nil) { $0 == "1" ? $0 : nil }
    }

    /// **Powiąż wydania** with another recording, or nil to take it back. Places still never move between them (D-03).
    public func setLinked(_ book: Int64, _ uid: String?) async throws { try await override(book, "linked", uid) { $0 } }

    private func override(_ book: Int64, _ field: String, _ value: String?, _ meaning: @escaping @Sendable (String?) -> String?) async throws {
        try await write { session in
            let old = try session.one("SELECT value, revision FROM override WHERE edition_id = ? AND field = ?", book, field) {
                ($0[0] as String?, try fromJson($0[1]) as Revision)
            }
            if meaning(old?.0) == meaning(value) { return }
            try session.run(
                "INSERT OR REPLACE INTO override (edition_id, field, value, revision, seq) VALUES (?, ?, ?, ?, ?)",
                book, field, value, try json(self.raised(old?.1)), try session.nextSeq())
        }
    }

    private func raised(_ revision: Revision?) -> Revision {
        let revision = revision ?? Revision()
        return revision.setting(installation, to: revision[installation] + 1)
    }

    // MARK: Settings

    public func settings() async throws -> PlaybackSettings { try await read(readSettings) }

    func readSettings(_ session: Session) throws -> PlaybackSettings {
        func setting<T: Decodable>(_ name: String, _ value: inout T) throws {
            value = try session.one("SELECT value FROM setting WHERE name = ?", name) { try fromJson($0[0]) } ?? value
        }
        var settings = PlaybackSettings()
        try setting("skip_back_ms", &settings.skipBackMs)
        try setting("skip_forward_ms", &settings.skipForwardMs)
        try setting("default_rate_percent", &settings.defaultRatePercent)
        try setting("rewind", &settings.rewind)
        return settings
    }

    public func save(_ settings: PlaybackSettings) async throws {
        try await write { session in
            func change<T: Codable & Equatable>(_ name: String, _ value: T) throws {
                let old = try session.one("SELECT value, revision FROM setting WHERE name = ?", name) {
                    (try fromJson($0[0]) as T, try fromJson($0[1]) as Revision)
                }
                if old?.0 == value { return }
                try session.run(
                    "INSERT OR REPLACE INTO setting (name, value, revision, seq) VALUES (?, ?, ?, ?)", name, try json(value),
                    try json(self.raised(old?.1)), try session.nextSeq())
            }
            try change("skip_back_ms", settings.skipBackMs)
            try change("skip_forward_ms", settings.skipForwardMs)
            try change("default_rate_percent", settings.defaultRatePercent)
            try change("rewind", settings.rewind)
        }
    }
}
