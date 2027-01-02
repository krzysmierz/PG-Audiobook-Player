import CryptoKit
import Domain
import Foundation
import GRDB

/// One message has to stay below 1 MB, also with its envelope.
private let partBytes = 512_000
private let maxCoverBytes = 500_000
private let dayMs: Int64 = 24 * 3_600_000
private let resultsMs = 7 * dayMs
private let historyMs = 90 * dayMs

/// What the library shares with the other device. The rules are in `architektura/DANE.md`.
public final class SharedLibrary: Sendable {
    private let library: Library
    private let side: Side
    private let now: @Sendable () -> Int64

    public init(_ library: Library, side: Side = .mac, now: @escaping @Sendable () -> Int64 = { Date.now.ms }) {
        (self.library, self.side, self.now) = (library, side, now)
    }

    // MARK: Books

    /// An edition without all hashes has no name that the other device could understand.
    public func find(_ uid: String) async throws -> SyncedBook? { try await library.read { try self.synced($0, uid)?.synced } }

    /// Together with the tracks that its places point to.
    public func opened(_ uid: String) async throws -> (book: Book, synced: SyncedBook)? { try await library.read { try self.synced($0, uid) } }

    public func uid(of id: Int64) async throws -> String? {
        try await library.read { try $0.one("SELECT uid FROM edition WHERE id = ?", id) { $0[0] as String? } }
    }

    public func id(of uid: String) async throws -> Int64? { try await library.read { try self.id($0, of: uid) } }

    /// Those that the user has touched, here or on the other device.
    public func touchedBooks() async throws -> [SyncedBook] {
        try await books(
            """
            SELECT e.uid FROM edition e JOIN listening l ON l.edition_id = e.id
            WHERE e.uid IS NOT NULL AND (l.revision <> '{}' OR l.rate_revision <> '{}')
            """)
    }

    public func openQuestions() async throws -> [SyncedBook] {
        try await books("SELECT e.uid FROM edition e JOIN conflict c ON c.edition_id = e.id WHERE e.uid IS NOT NULL")
    }

    private func books(_ sql: String) async throws -> [SyncedBook] {
        try await library.read { session in try session.all(sql) { $0[0] as String }.compactMap { try self.synced(session, $0)?.synced } }
    }

    private func id(_ session: Session, of uid: String) throws -> Int64? {
        try session.one("SELECT id FROM edition WHERE uid = ?", uid) { $0[0] as Int64 }
    }

    private func hasCopy(_ session: Session, _ edition: Int64) throws -> Bool { try session.has("SELECT 1 FROM copy WHERE edition_id = ?", edition) }

    private func tracks(_ session: Session, _ edition: Int64) throws -> [(hash: String?, id: Int64)] {
        try session.all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { ($0[0], $0[1]) }
    }

    private func synced(_ session: Session, _ uid: String) throws -> (book: Book, synced: SyncedBook)? {
        guard let id = try id(session, of: uid), let book = try library.readBook(session, id) else { return nil }
        let conflict = try session.one("SELECT question, proposal FROM conflict WHERE edition_id = ?", id) {
            Conflict(question: $0[0], proposal: try ($0[1] as String?).map { try fromJson($0) })
        }
        let copy = try session.one("SELECT fingerprint FROM edition WHERE id = ?", id) { $0[0] as String? }
        let index = Dictionary(uniqueKeysWithValues: book.tracks.enumerated().map { ($1.id, $0) })
        let cycles = try session.all("SELECT id, furthest_track, furthest_ms, finished_at FROM cycle WHERE edition_id = ? AND id <> ?", id, book.listening.cycle) {
            ($0[0] as String, PastCycle(furthest: TrackPosition(track: index[$0[1]]!, offsetMs: $0[2]), finishedAtMs: $0[3]))
        }
        let synced = SyncedBook(
            uid: uid, copy: copy, hashes: try tracks(session, id).map { $0.hash ?? "" }, durationsMs: book.durationsMs,
            hasCopy: try hasCopy(session, id), listening: book.listening, conflict: conflict ?? Conflict(),
            cycles: Dictionary(uniqueKeysWithValues: cycles))
        return (book, synced)
    }

    /// Reads, decides and saves as one step. Without a change from `edit` nothing is written.
    public func change<T: Sendable>(_ uid: String, _ edit: @escaping @Sendable (SyncedBook) -> (SyncChange?, T)) async throws -> T? {
        try await library.saving { session in
            guard let (book, synced) = try self.synced(session, uid) else { return nil }
            let (change, result) = edit(synced)
            if let change { try self.save(session, book, change, isPlaying: false) }
            return result
        }
    }

    /// For the book in the player, which knows its newest listening. Queued at once, in the order of the other saves.
    public func saveOpen(_ book: Book, _ change: SyncChange, isPlaying: Bool) -> Task<Void, any Error> {
        library.savingLater { try self.save($0, book, change, isPlaying: isPlaying) }
    }

    private func save(_ session: Session, _ book: Book, _ change: SyncChange, isPlaying: Bool) throws {
        // The end of the previous cycle can have come before this change, when nothing could take it yet.
        if try !session.has("SELECT 1 FROM listening WHERE edition_id = ? AND cycle = ?", book.id, change.listening.cycle) {
            try library.receiveAgain(session)
        }
        try library.writeListening(session, book, change.listening, change.history, isPlaying: isPlaying)
        if change.conflict.isEmpty {
            try session.run("DELETE FROM conflict WHERE edition_id = ?", book.id)
        } else {
            try session.run(
                "INSERT OR REPLACE INTO conflict (edition_id, question, proposal) VALUES (?, ?, ?)", book.id, change.conflict.question,
                try change.conflict.proposal.map { try json($0) })
        }
        if let command = change.command, let outcome = change.outcome { try keep(session, command, outcome) }
    }

    // MARK: Results of commands

    public func outcome(_ command: String) async throws -> SyncResult? {
        try await library.read { try $0.one("SELECT body FROM outcome WHERE id = ? AND kind = 'sync'", command) { try fromJson($0[0]) } }
    }

    public func keep(_ command: String, _ result: SyncResult) async throws { try await library.saving { try self.keep($0, command, result) } }

    private func keep(_ session: Session, _ command: String, _ result: SyncResult) throws {
        try session.run("DELETE FROM outcome WHERE at < ?", now() - resultsMs)
        try session.run("INSERT OR REPLACE INTO outcome (id, kind, at, body) VALUES (?, 'sync', ?, ?)", command, now(), try json(result))
    }

    /// Open questions belong to the pair. A book without files here still tells where they were.
    public func forgetPartner() async throws {
        try await library.write { session in
            try session.run("DELETE FROM conflict")
            try session.run("UPDATE edition SET partner_copy = 'unknown' WHERE id IN (SELECT edition_id FROM copy)")
        }
    }

    // MARK: Sending

    public func received() async throws -> [String: Int64] {
        try await library.read { session in
            Dictionary(uniqueKeysWithValues: try session.all("SELECT installation, seq FROM received") { ($0[0] as String, $0[1] as Int64) })
        }
    }

    public func copies() async throws -> [String: Copies] {
        try await library.read { session in
            let rows = try session.all(
                """
                SELECT e.uid, (SELECT count(*) FROM track WHERE edition_id = e.id) = (SELECT count(DISTINCT cf.track_id) FROM copy_file cf
                    JOIN file f ON f.id = cf.file_id JOIN source s ON s.id = f.source_id
                    WHERE cf.edition_id = e.id AND f.state IN ('new', 'ready') AND s.state NOT IN ('unavailable', 'no_permission'))
                FROM edition e WHERE e.uid IS NOT NULL AND EXISTS (SELECT 1 FROM copy WHERE edition_id = e.id)
                """
            ) { ($0[0] as String, $0[1] as Bool ? Copies.complete : .partial) }
            return Dictionary(uniqueKeysWithValues: rows)
        }
    }

    /// All changes after `seq`. The last part is always there, because its number ends the series.
    public func changed(since seq: Int64) async throws -> SharedSeries { try await library.read { try self.changed($0, since: seq) } }

    private func changed(_ session: Session, since seq: Int64) throws -> SharedSeries {
        struct Known {
            let uid: String
            let index: [Int64: Int]
            let hashes: [String]

            func place(_ track: Int64, _ offsetMs: Int64) -> SharedPlace {
                let index = index[track]!
                return SharedPlace(track: index, hash: hashes[index], offsetMs: offsetMs)
            }
        }
        var known: [Int64: Known?] = [:]
        func edition(_ id: Int64) throws -> Known? {
            if let found = known[id] { return found }
            let found = try session.one("SELECT uid FROM edition WHERE id = ? AND fingerprint IS NOT NULL", id) { $0[0] as String? }.map { uid in
                let tracks = try tracks(session, id)
                return Known(
                    uid: uid, index: Dictionary(uniqueKeysWithValues: tracks.enumerated().map { ($1.id, $0) }), hashes: tracks.map { $0.hash ?? "" })
            }
            known[id] = .some(found)
            return found
        }
        var parts = [SharedPart()]
        var size = 0
        func add<T: Encodable>(_ record: T, to list: WritableKeyPath<SharedPart, [T]>) throws {
            let bytes = try JSONEncoder().encode(record).count + 1
            if size + bytes > partBytes, size > 0 {
                parts.append(SharedPart())
                size = 0
            }
            size += bytes
            parts[parts.count - 1][keyPath: list].append(record)
        }

        for id in try session.all("SELECT id FROM edition WHERE seq > ? ORDER BY seq", seq, read: { $0[0] as Int64 }) {
            guard let found = try edition(id) else { continue }
            let tracks = try session.all("SELECT hash, size, duration_ms, duration_source FROM track WHERE edition_id = ? ORDER BY position", id) {
                SharedTrack(hash: $0[0], size: $0[1], durationMs: $0[2], durationSource: $0[3])
            }
            let record = try session.one(
                """
                SELECT e.tracks_revision, e.added_at, e.title, e.author, e.narrator, e.language, e.year, e.series, e.series_hundredths, e.cover, l.revision
                FROM edition e JOIN listening l ON l.edition_id = e.id WHERE e.id = ?
                """, id
            ) { row in
                var record = SharedEdition(uid: found.uid, tracks: tracks, addedAtMs: row[1], title: row[2])
                record.tracksRevision = try fromJson(row[0])
                (record.author, record.narrator, record.language, record.year) = (row[3], row[4], row[5], row[6])
                (record.series, record.seriesHundredths, record.cover) = (row[7], row[8], row[9])
                record.listening = try fromJson(row[10])
                return record
            }
            guard var record else { continue }
            record.hasCopy = try hasCopy(session, id)
            record.chapters = try session.all("SELECT key, title, track_id, offset_ms FROM chapter WHERE edition_id = ?", id) {
                SharedChapter(key: $0[0], title: $0[1], place: found.place($0[2], $0[3]))
            }
            try add(record, to: \.editions)
        }
        let overrides = try session.all("SELECT edition_id, field, value, revision FROM override WHERE seq > ? ORDER BY seq", seq) { row in
            try edition(row[0]).map { SharedOverride(uid: $0.uid, field: row[1], value: row[2], revision: try fromJson(row[3])) }
        }
        for record in overrides { if let record { try add(record, to: \.overrides) } }
        let chapters = try session.all(
            "SELECT edition_id, key, title, track_id, offset_ms, deleted, revision FROM chapter_edit WHERE seq > ? ORDER BY seq", seq
        ) { row in
            try edition(row[0]).map {
                SharedChapterEdit(
                    uid: $0.uid, key: row[1], title: row[2], place: $0.place(row[3], row[4]), isDeleted: row[5], revision: try fromJson(row[6]))
            }
        }
        for record in chapters { if let record { try add(record, to: \.chapters) } }
        // The current cycle goes with the state of the book.
        let cycles = try session.all(
            """
            SELECT c.edition_id, c.id, c.started_at, c.finished_at, c.furthest_track, c.furthest_ms
            FROM cycle c JOIN listening l ON l.edition_id = c.edition_id WHERE c.id <> l.cycle AND c.seq > ? ORDER BY c.seq
            """, seq
        ) { row in
            try edition(row[0]).map {
                SharedCycle(uid: $0.uid, id: row[1], startedAtMs: row[2], finishedAtMs: row[3], furthest: $0.place(row[4], row[5]))
            }
        }
        for record in cycles { if let record { try add(record, to: \.cycles) } }
        let history = try session.all(
            """
            SELECT edition_id, id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, undone FROM history WHERE seq > ? ORDER BY seq
            """, seq
        ) { row in
            try edition(row[0]).map {
                SharedHistory(
                    uid: $0.uid, id: row[1], cycle: row[2], place: $0.place(row[3], row[4]), furthest: $0.place(row[5], row[6]), atMs: row[7],
                    isUndone: row[8])
            }
        }
        for record in history { if let record { try add(record, to: \.history) } }
        let settings = try session.all("SELECT name, value, revision FROM setting WHERE seq > ?", seq) {
            SharedSetting(name: $0[0], value: $0[1], revision: try fromJson($0[2]))
        }
        for record in settings { try add(record, to: \.settings) }
        let removals = try session.all("SELECT uid, title, revision, removed_at FROM removal WHERE seq > ?", seq) {
            SharedRemoval(uid: $0[0], title: $0[1], revision: try fromJson($0[2]), removedAtMs: $0[3])
        }
        for record in removals { try add(record, to: \.removals) }

        let last = try session.long("SELECT seq FROM meta")
        (parts[parts.count - 1].since, parts[parts.count - 1].seq) = (seq, last)
        return SharedSeries(parts: parts, seq: last)
    }

    // MARK: Receiving

    public func cover(_ hash: String) async throws -> Data? { try await library.cover(hash) }

    public func missingCovers(_ part: SharedPart) async throws -> [String] {
        try await library.read { session in try part.covers.filter { try !self.hasCover(session, $0) } }
    }

    private func hasCover(_ session: Session, _ hash: String) throws -> Bool { try session.has("SELECT 1 FROM cover WHERE hash = ?", hash) }

    /// Leaves out a picture other than the promised one.
    public func saveCover(_ hash: String, _ jpeg: Data) async throws {
        guard jpeg.count <= maxCoverBytes, SHA256.hash(data: jpeg).hex == hash else { return }
        try await library.saving { try $0.run("INSERT OR IGNORE INTO cover (hash, jpeg) VALUES (?, ?)", hash, jpeg) }
    }

    /// Books that stay here against a removal. Their listening has to outlast it before `apply`.
    public func refused(_ part: SharedPart) async throws -> [SharedRemoval] {
        try await library.read { session in
            try part.removals.filter { removal in
                guard let id = try self.id(session, of: removal.uid) else { return false }
                let own = try self.revision(session, id)
                return try !removes(removal.revision, listening: own, hasCopy: self.hasCopy(session, id)) && own.compared(to: removal.revision) != .newer
            }
        }
    }

    private func revision(_ session: Session, _ edition: Int64) throws -> Revision {
        try session.one("SELECT revision FROM listening WHERE edition_id = ?", edition) { try fromJson($0[0]) } ?? Revision()
    }

    /// Saves the whole part together with the number that came with it.
    public func apply(_ part: SharedPart, from installation: String) async throws {
        try await library.write { session in
            try session.run("INSERT OR IGNORE INTO received (installation, seq) VALUES (?, 0)", installation)
            for record in part.editions { try self.take(session, record) }
            for record in part.overrides { try self.take(session, record) }
            for record in part.chapters { try self.take(session, record) }
            for record in part.cycles { try self.take(session, record) }
            for record in part.settings { try self.take(session, record) }
            // Before the history, because entries of a merged book here can come back under the name of the other one.
            let known = part.removals.isEmpty ? [] : try session.all("SELECT id, undone FROM history") { (id: $0[0] as String, isUndone: $0[1] as Bool) }
            let undone = Set(known.filter(\.isUndone).map(\.id))
            for record in part.removals { try self.take(session, record) }
            for record in part.history { try self.take(session, record, wasUndone: undone.contains(record.id)) }
            // The entries of a removed book could have come in an earlier part, when they still belonged to it.
            if try known.contains(where: { try !session.has("SELECT 1 FROM history WHERE id = ?", $0.id) }) { try self.library.receiveAgain(session) }
            if part.areCopiesComplete { try session.run("UPDATE edition SET partner_copy = 'none'") }
            for (uid, copies) in part.copies {
                try session.run("UPDATE edition SET partner_copy = ? WHERE uid = ?", copies.rawValue.lowercased(), uid)
            }
            // Not for a series that began before `receiveAgain`, because it lacks what has to come again.
            if let seq = part.seq { try session.run("UPDATE received SET seq = ? WHERE installation = ? AND seq >= ?", seq, installation, part.since) }
        }
    }

    private func removal(_ session: Session, _ uid: String) throws -> Revision? {
        try session.one("SELECT revision FROM removal WHERE uid = ?", uid) { try fromJson($0[0]) }
    }

    private func take(_ session: Session, _ theirs: SharedEdition) throws {
        if let removal = try removal(session, theirs.uid) {
            // Sent before the other device has learned about the removal.
            if removes(removal, listening: theirs.listening, hasCopy: false) { return }
            try session.run("DELETE FROM removal WHERE uid = ?", theirs.uid)
        }
        let copy = copyFingerprint(theirs.tracks.map(\.hash))
        if side == .mac { try giveName(session, theirs.uid, copy) }
        var found = try id(session, of: theirs.uid)
        if found == nil {
            if let same = try session.one("SELECT id FROM edition WHERE fingerprint = ?", copy, read: { $0[0] as Int64 }) {
                // The same files under two names. The name from the phone holds, so the phone waits for the Mac to take it.
                if side == .phone { return }
                try library.leaveName(session, same)
                try session.run("UPDATE edition SET uid = ? WHERE id = ?", theirs.uid, same)
                try library.renumber(session, same)
                found = same
            }
        }
        guard let id = found else { return try insert(session, theirs) }
        let before = try editionRow(session, id)
        if try hasCopy(session, id) {
            try takeOrder(session, id, theirs)
            if let cover = theirs.cover, try hasCover(session, cover) {
                try session.run("UPDATE edition SET cover = coalesce(cover, ?) WHERE id = ?", cover, id)
            }
            if try !session.has("SELECT 1 FROM chapter WHERE edition_id = ?", id) { try replaceChapters(session, id, theirs.chapters) }
        } else if theirs.hasCopy {
            try session.run(
                """
                UPDATE edition SET title = ?, author = ?, narrator = ?, language = ?, year = ?, series = ?, series_hundredths = ?, cover = ?,
                    tracks_revision = ? WHERE id = ?
                """,
                theirs.title, theirs.author, theirs.narrator, theirs.language, theirs.year, theirs.series, theirs.seriesHundredths,
                try known(session, theirs.cover), try json(theirs.tracksRevision), id)
            try replaceTracks(session, id, theirs.tracks)
            try replaceChapters(session, id, theirs.chapters)
        }
        if try editionRow(session, id) != before { try session.run("UPDATE edition SET seq = ? WHERE id = ?", try session.nextSeq(), id) }
    }

    /// Two books here, and the one with another set of files holds the name that the phone uses for the files of the second.
    /// They exchange their names, because only the same files can share a place (D-03).
    private func giveName(_ session: Session, _ uid: String, _ copy: String?) throws {
        let holder = try session.one("SELECT id FROM edition WHERE uid = ? AND fingerprint IS NOT ?", uid, copy) { $0[0] as Int64 }
        let same = try session.one("SELECT id, uid FROM edition WHERE fingerprint = ? AND uid IS NOT NULL", copy) { (id: $0[0] as Int64, uid: $0[1] as String) }
        guard let holder, let same, try hasCopy(session, holder), try hasCopy(session, same.id) else { return }
        try session.run("UPDATE edition SET uid = NULL WHERE id = ?", holder)
        try session.run("UPDATE edition SET uid = ? WHERE id = ?", uid, same.id)
        try session.run("UPDATE edition SET uid = ? WHERE id = ?", same.uid, holder)
        try library.renumber(session, holder)
        try library.renumber(session, same.id)
        try library.receiveAgain(session)
    }

    private func known(_ session: Session, _ cover: String?) throws -> String? { try cover.flatMap { try hasCover(session, $0) ? $0 : nil } }

    /// Everything that the other device learns from a `SharedEdition`.
    private func editionRow(_ session: Session, _ id: Int64) throws -> [[DatabaseValue]] {
        try [
            "SELECT title, author, narrator, language, year, series, series_hundredths, cover, tracks_revision, fingerprint FROM edition WHERE id = ?",
            "SELECT position, hash, size, duration_ms, duration_source FROM track WHERE edition_id = ? ORDER BY position",
            "SELECT key, title, track_id, offset_ms FROM chapter WHERE edition_id = ? ORDER BY key",
        ].flatMap { sql in try session.all(sql, id) { Array($0.databaseValues) } + [[]] }
    }

    private func insert(_ session: Session, _ theirs: SharedEdition) throws {
        let id = try session.nextSeq()
        try session.run(
            """
            INSERT INTO edition (id, uid, fingerprint, tracks_revision, added_at, title, author, narrator, language, year, series, series_hundredths, cover, seq)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, theirs.uid, copyFingerprint(theirs.tracks.map(\.hash)), try json(theirs.tracksRevision), theirs.addedAtMs, theirs.title, theirs.author,
            theirs.narrator, theirs.language, theirs.year, theirs.series, theirs.seriesHundredths, try known(session, theirs.cover), id)
        let first = try theirs.tracks.enumerated().map { try insertTrack(session, id, $0, $1) }.first
        try session.run(
            "INSERT INTO cycle (edition_id, id, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, 0, ?)", id, firstCycle, first, try session.nextSeq())
        try session.run("INSERT INTO listening (edition_id, place_track, place_ms, paused_at) VALUES (?, ?, 0, ?)", id, first, now())
        try replaceChapters(session, id, theirs.chapters)
    }

    private func insertTrack(_ session: Session, _ edition: Int64, _ position: Int, _ track: SharedTrack) throws -> Int64 {
        try session.insert(
            "INSERT INTO track (edition_id, position, hash, size, duration_ms, duration_source) VALUES (?, ?, ?, ?, ?, ?)", edition, position,
            track.hash, track.size, track.durationMs, track.durationSource)
    }

    private func takeOrder(_ session: Session, _ edition: Int64, _ theirs: SharedEdition) throws {
        let mine = try tracks(session, edition)
        let own = try session.one("SELECT tracks_revision FROM edition WHERE id = ?", edition) { try fromJson($0[0]) as Revision } ?? Revision()
        let hashes = theirs.tracks.map(\.hash)
        guard let settled = settleOrder(mine.map(\.hash), own, hashes, theirs.tracksRevision, side: side, me: library.installation) else { return }
        if settled.change == .take, hashes != mine.map(\.hash) {
            var free = Dictionary(grouping: mine, by: \.hash).mapValues { $0.map(\.id)[...] }
            try session.run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
            for (position, hash) in hashes.enumerated() {
                try session.run("UPDATE track SET position = ? WHERE id = ?", position, free[hash]?.popFirst())
            }
            try session.run("UPDATE edition SET fingerprint = ? WHERE id = ?", copyFingerprint(hashes), edition)
        }
        try session.run("UPDATE edition SET tracks_revision = ? WHERE id = ?", try json(settled.revision), edition)
    }

    /// The files of a book that only the other device has. A replaced file keeps its place in the book, as it does there.
    private func replaceTracks(_ session: Session, _ edition: Int64, _ theirs: [SharedTrack]) throws {
        let mine = try tracks(session, edition)
        var free = Dictionary(grouping: mine, by: \.hash).mapValues { $0.map(\.id)[...] }
        let kept = theirs.map { free[$0.hash]?.popFirst() }
        var spare = mine.map(\.id).filter { !kept.contains($0) }[...]
        try session.run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
        var last: Int64?
        for (position, track) in theirs.enumerated() {
            guard let id = kept[position] ?? spare.popFirst() else {
                last = try insertTrack(session, edition, position, track)
                continue
            }
            try session.run(
                "UPDATE track SET position = ?, hash = ?, size = ?, duration_ms = ?, duration_source = ? WHERE id = ?", position, track.hash,
                track.size, track.durationMs, track.durationSource, id)
            last = id
        }
        for gone in spare {
            try session.run("DELETE FROM chapter WHERE track_id = ?", gone)
            try session.run("DELETE FROM chapter_edit WHERE track_id = ?", gone)
            try session.run("DELETE FROM history WHERE place_track = ? OR furthest_track = ?", gone, gone)
            try session.run("UPDATE cycle SET furthest_track = ?, furthest_ms = 0 WHERE furthest_track = ?", last, gone)
            try session.run("UPDATE listening SET place_track = ?, place_ms = 0 WHERE place_track = ?", last, gone)
            try session.run("UPDATE listening SET interruption_track = NULL, interruption_ms = NULL WHERE interruption_track = ?", gone)
            try session.run("DELETE FROM track WHERE id = ?", gone)
        }
        try session.run("UPDATE edition SET fingerprint = ? WHERE id = ?", copyFingerprint(theirs.map(\.hash)), edition)
    }

    private func replaceChapters(_ session: Session, _ edition: Int64, _ chapters: [SharedChapter]) throws {
        try session.run("DELETE FROM chapter WHERE edition_id = ?", edition)
        for chapter in chapters {
            guard let track = try track(session, edition, chapter.place) else { continue }
            try session.run(
                "INSERT OR REPLACE INTO chapter (edition_id, key, title, track_id, offset_ms) VALUES (?, ?, ?, ?, ?)", edition, chapter.key,
                chapter.title, track, chapter.place.offsetMs)
        }
    }

    private func track(_ session: Session, _ edition: Int64, _ place: SharedPlace) throws -> Int64? {
        let tracks = try tracks(session, edition)
        return place.track(in: tracks.map(\.hash)).map { tracks[$0].id }
    }

    private func take(_ session: Session, _ theirs: SharedOverride) throws {
        guard let id = try id(session, of: theirs.uid) else { return }
        let mine = try session.one("SELECT revision FROM override WHERE edition_id = ? AND field = ?", id, theirs.field) {
            try fromJson($0[0]) as Revision
        }
        let settled = settleRecord(mine, theirs.revision, side: side, me: library.installation)
        if settled.change == .keep { return }
        try session.run(
            "INSERT OR REPLACE INTO override (edition_id, field, value, revision, seq) VALUES (?, ?, ?, ?, ?)", id, theirs.field, theirs.value,
            try json(settled.revision), try session.nextSeq())
    }

    private func take(_ session: Session, _ theirs: SharedChapterEdit) throws {
        guard let id = try id(session, of: theirs.uid) else { return }
        let mine = try session.one("SELECT revision, deleted FROM chapter_edit WHERE edition_id = ? AND key = ?", id, theirs.key) {
            (revision: try fromJson($0[0]) as Revision, isDeleted: $0[1] as Bool)
        }
        let settled = settleRecord(
            mine?.revision, theirs.revision, side: side, me: library.installation, mineDeleted: mine?.isDeleted ?? false,
            theirsDeleted: theirs.isDeleted)
        switch settled.change {
        case .keep: break
        case .join:
            try session.run(
                "UPDATE chapter_edit SET revision = ?, seq = ? WHERE edition_id = ? AND key = ?", try json(settled.revision), try session.nextSeq(), id,
                theirs.key)
        case .take:
            guard let track = try track(session, id, theirs.place) else { return }
            try session.run(
                """
                INSERT OR REPLACE INTO chapter_edit (edition_id, key, title, track_id, offset_ms, deleted, revision, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, theirs.key, theirs.title, track, theirs.place.offsetMs, theirs.isDeleted, try json(settled.revision), try session.nextSeq())
        }
    }

    /// The current cycle follows the state of the book, which knows whose change is newer.
    private func take(_ session: Session, _ theirs: SharedCycle) throws {
        guard let id = try id(session, of: theirs.uid), let track = try track(session, id, theirs.furthest),
            try !session.has("SELECT 1 FROM listening WHERE edition_id = ? AND cycle = ?", id, theirs.id)
        else { return }
        let mine = try session.one(
            """
            SELECT c.started_at, c.finished_at, t.position, c.furthest_ms FROM cycle c JOIN track t ON t.id = c.furthest_track
            WHERE c.edition_id = ? AND c.id = ?
            """, id, theirs.id
        ) { (startedAt: $0[0] as Int64?, finishedAt: $0[1] as Int64?, furthest: TrackPosition(track: $0[2], offsetMs: $0[3])) }
        guard let mine else {
            return try session.run(
                "INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)", id,
                theirs.id, theirs.startedAtMs, theirs.finishedAtMs, track, theirs.furthest.offsetMs, try session.nextSeq())
        }
        let position = try session.long("SELECT position FROM track WHERE id = ?", track)
        let isFurther = TrackPosition(track: Int(position), offsetMs: theirs.furthest.offsetMs) > mine.furthest
        let (startedAt, finishedAt) = (mine.startedAt ?? theirs.startedAtMs, mine.finishedAt ?? theirs.finishedAtMs)
        if !isFurther, startedAt == mine.startedAt, finishedAt == mine.finishedAt { return }
        try session.run(
            "UPDATE cycle SET started_at = ?, finished_at = ?, seq = ? WHERE edition_id = ? AND id = ?", startedAt, finishedAt,
            try session.nextSeq(), id, theirs.id)
        if isFurther {
            try session.run(
                "UPDATE cycle SET furthest_track = ?, furthest_ms = ? WHERE edition_id = ? AND id = ?", track, theirs.furthest.offsetMs, id, theirs.id)
        }
    }

    private func take(_ session: Session, _ theirs: SharedHistory, wasUndone: Bool) throws {
        guard let id = try id(session, of: theirs.uid) else { return }
        if let isUndone = try session.one("SELECT undone FROM history WHERE id = ?", theirs.id, read: { $0[0] as Bool }) {
            // It stays with its book here, also when the other device has merged that book into another one.
            if theirs.isUndone, !isUndone {
                try session.run("UPDATE history SET undone = 1, seq = ? WHERE id = ?", try session.nextSeq(), theirs.id)
            }
            return
        }
        guard theirs.atMs >= now() - historyMs, let place = try track(session, id, theirs.place), let furthest = try track(session, id, theirs.furthest)
        else { return }
        try session.run(
            """
            INSERT INTO history (id, edition_id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, undone, seq)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            theirs.id, id, theirs.cycle, place, theirs.place.offsetMs, furthest, theirs.furthest.offsetMs, theirs.atMs,
            theirs.isUndone || wasUndone, try session.nextSeq())
    }

    private func take(_ session: Session, _ theirs: SharedSetting) throws {
        guard let value = ownForm(theirs) else { return }
        let mine = try session.one("SELECT revision FROM setting WHERE name = ?", theirs.name) { try fromJson($0[0]) as Revision }
        let settled = settleRecord(mine, theirs.revision, side: side, me: library.installation)
        if settled.change == .keep { return }
        try session.run(
            "INSERT OR REPLACE INTO setting (name, value, revision, seq) VALUES (?, ?, ?, ?)", theirs.name, value, try json(settled.revision),
            try session.nextSeq())
    }

    /// Nil for a value that this app cannot use. The other device can write the same JSON in another order.
    private func ownForm(_ setting: SharedSetting) -> String? {
        switch setting.name {
        case "skip_back_ms", "skip_forward_ms":
            return (try? fromJson(setting.value) as Int64).flatMap { (1_000...600_000).contains($0) ? String($0) : nil }
        case "default_rate_percent":
            return (try? fromJson(setting.value) as Int).flatMap { (50...300).contains($0) && $0.isMultiple(of: 5) ? String($0) : nil }
        case "rewind":
            guard let rule = try? fromJson(setting.value) as RewindRule else { return nil }
            let isUsable = [rule.short, rule.medium, rule.long].allSatisfy { (0...dayMs).contains($0.afterMs) && (0...dayMs).contains($0.backMs) }
            return isUsable ? try? json(rule) : nil
        default: return nil
        }
    }

    private func take(_ session: Session, _ theirs: SharedRemoval) throws {
        if let id = try id(session, of: theirs.uid) {
            // It stays, and its newer listening brings it back to the other device, which has deleted everything about it.
            guard try removes(theirs.revision, listening: revision(session, id), hasCopy: hasCopy(session, id)) else {
                return try library.renumber(session, id)
            }
            try session.run("DELETE FROM edition WHERE id = ?", id)
        }
        let mine = try removal(session, theirs.uid)
        if let mine, mine == theirs.revision { return }
        try library.leave(session, theirs.uid, theirs.title, mine?.joined(with: theirs.revision) ?? theirs.revision)
    }

    // MARK: Removal by the user

    /// **Usuń dane książki**. `false` when either device of the pair has its files.
    public func remove(_ id: Int64, isPaired: Bool) async throws -> Bool {
        try await library.write { session in
            let row = try session.one("SELECT uid, title, partner_copy FROM edition WHERE id = ?", id) {
                (uid: $0[0] as String?, title: $0[1] as String, copy: $0[2] as String)
            }
            guard let row, try !self.hasCopy(session, id), !isPaired || !["partial", "complete"].contains(row.copy) else { return false }
            if let uid = row.uid, var listening = try self.library.readBook(session, id)?.listening {
                listening.touch(by: self.library.installation)
                try self.library.leave(session, uid, row.title, listening.revision)
            }
            try session.run("DELETE FROM edition WHERE id = ?", id)
            return true
        }
    }
}

extension Library {
    /// A book starts with the default speed. When it is not 1.0×, it counts as a choice made here, because two devices could
    /// never settle different speeds without revisions.
    func claimRates(_ session: Session) throws {
        try session.run(
            "UPDATE listening SET rate_revision = ? WHERE rate_percent <> 100 AND rate_revision = '{}'", try json(Revision([installation: 1])))
    }

    /// At the next connection everything comes again. Every call goes below all numbers used before, so the end of a series
    /// that is already on its way cannot cancel it.
    func receiveAgain(_ session: Session) throws { try session.run("UPDATE received SET seq = min(seq, 0) - 1") }

    /// Everything about the book goes to the other device again, for example under a new name.
    func renumber(_ session: Session, _ edition: Int64) throws {
        try session.run("UPDATE edition SET seq = ? WHERE id = ?", try session.nextSeq(), edition)
        for table in ["override", "chapter_edit", "cycle", "history"] {
            try session.run("UPDATE \(table) SET seq = ? WHERE edition_id = ?", try session.nextSeq(), edition)
        }
    }

    func leave(_ session: Session, _ uid: String, _ title: String, _ revision: Revision) throws {
        try session.run(
            "INSERT OR REPLACE INTO removal (uid, title, revision, removed_at, seq) VALUES (?, ?, ?, ?, ?)", uid, title, try json(revision),
            now(), try session.nextSeq())
    }

    /// The other device may know a merged book by its own name, and there it has to disappear too.
    func leaveName(_ session: Session, _ edition: Int64) throws {
        let row = try session.one("SELECT e.uid, e.title, l.revision FROM edition e JOIN listening l ON l.edition_id = e.id WHERE e.id = ?", edition) {
            ($0[0] as String?, $0[1] as String, try fromJson($0[2]) as Revision)
        }
        if let (uid, title, revision) = row, let uid { try leave(session, uid, title, revision) }
    }

    /// A book added again after its removal is newer than the removal.
    func outlastRemoval(_ session: Session, _ edition: Int64, _ uid: String?) throws {
        let removal = try session.one("SELECT revision FROM removal WHERE uid = ?", uid) { try fromJson($0[0]) as Revision }
        guard let removal, let book = try readBook(session, edition) else { return }
        var listening = book.listening
        listening.outlast(removal, by: installation)
        try writeListening(session, book, listening, [], isPlaying: false)
        try session.run("DELETE FROM removal WHERE uid = ?", uid)
    }
}
