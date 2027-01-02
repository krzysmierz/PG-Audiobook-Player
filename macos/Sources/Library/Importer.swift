import CryptoKit
import Domain
import Foundation

private let parallelReads = 4
private let hashedAtOnce = 1 << 20

public struct Source: Identifiable, Equatable, Hashable, Sendable {
    public enum Kind: String, Sendable { case library, book }
    public enum State: String, Sendable {
        case ready, scanning, cancelled, unavailable
        case noPermission = "no_permission"
    }

    public let id: Int64
    public let kind: Kind
    public let location, name: String
    public let state: State
    public let books: Int
}

/// Files that wait for the user to say how to split them.
public struct Undecided: Equatable, Hashable, Sendable {
    public let sourceId: Int64
    public let sourceName, path: String
    public let files, folders: Int
}

/// One book has turned out to be another copy of `into`.
public struct Merged: Equatable, Sendable {
    public let from, into: Int64
}

/// Finds books in the folders of the user. First the new files become books that can be played, then each file is read
/// whole for its hash and the exact MP3 length. Every step is saved, so an interrupted import goes on where it stopped.
public final class Importer: Sendable {
    public typealias Report = @MainActor @Sendable (_ done: Int, _ total: Int) async -> Void

    public let merged: AsyncStream<Merged>
    private let didMerge: AsyncStream<Merged>.Continuation
    private let library: Library
    private let tags: any TagReader
    private let unnamedChapter: @Sendable (Int) -> String
    private let now: @Sendable () -> Int64

    public init(
        _ library: Library, tags: any TagReader, unnamedChapter: @escaping @Sendable (Int) -> String,
        now: @escaping @Sendable () -> Int64 = { Date.now.ms }
    ) {
        (self.library, self.tags, self.unnamedChapter, self.now) = (library, tags, unnamedChapter, now)
        (merged, didMerge) = AsyncStream.makeStream()
    }

    // MARK: Sources

    public func sources() async throws -> [Source] {
        try await library.read { session in
            try session.all(
                """
                SELECT id, kind, location, name, state, (SELECT count(DISTINCT edition_id) FROM copy WHERE source_id = source.id)
                FROM source ORDER BY id
                """
            ) {
                Source(
                    id: $0[0], kind: Source.Kind(rawValue: $0[1]) ?? .library, location: String(decoding: $0[2] as Data, as: UTF8.self),
                    name: $0[3], state: Source.State(rawValue: $0[4]) ?? .ready, books: $0[5])
            }
        }
    }

    /// Nothing new when this folder is already in the library.
    public func addSource(_ kind: Source.Kind, _ folder: URL) async throws {
        try await library.write { session in
            let location = Self.location(folder)
            if try session.has("SELECT 1 FROM source WHERE location = ?", location) { return }
            try session.run("INSERT INTO source (kind, location, name) VALUES (?, ?, ?)", kind.rawValue, location, folder.lastPathComponent)
        }
    }

    /// The books stay, with their progress.
    public func removeSource(_ id: Int64) async throws { try await library.write { try $0.run("DELETE FROM source WHERE id = ?", id) } }

    /// The files are recognized again by their paths and contents.
    public func moveSource(_ id: Int64, to folder: URL) async throws {
        try await library.write {
            try $0.run(
                "UPDATE source SET location = ?, name = ?, state = 'ready' WHERE id = ?", Self.location(folder), folder.lastPathComponent, id)
        }
    }

    /// A link into a disk would hide that the files go away with it.
    private static func location(_ folder: URL) -> Data { Data(folder.resolvingSymlinksInPath().path.utf8) }

    public func undecided() async throws -> [Undecided] {
        try await library.read { session in
            try session.all("SELECT id, name FROM source ORDER BY id") { (id: $0[0] as Int64, name: $0[1] as String) }.flatMap { source in
                let skipped = Set(try session.all("SELECT path FROM source_rule WHERE source_id = ? AND rule = 'skip'", source.id) { $0[0] as String })
                let paths = try session.all("SELECT path FROM file WHERE source_id = ? AND state = 'undecided'", source.id) { $0[0] as String }
                return undecidedFolders(paths).filter { !skipped.contains($0.path) }.map {
                    Undecided(
                        sourceId: source.id, sourceName: source.name, path: $0.path, files: $0.files.count,
                        folders: Set($0.files.map(folderOf)).count)
                }
            }
        }
    }

    /// Takes effect with the next `refresh`.
    public func decide(_ undecided: Undecided, _ rule: SplitRule) async throws {
        try await library.write { session in
            try session.run(
                "INSERT OR REPLACE INTO source_rule (source_id, path, rule) VALUES (?, ?, ?)", undecided.sourceId, undecided.path, rule.rawValue)
            if rule == .skip { return }
            let files = try session.all("SELECT id, path FROM file WHERE source_id = ? AND state = 'undecided'", undecided.sourceId) {
                (id: $0[0] as Int64, path: $0[1] as String)
            }
            for file in files where undecided.path.isEmpty || file.path.hasPrefix(undecided.path + "/") {
                try session.run("UPDATE file SET state = 'new' WHERE id = ?", file.id)
            }
        }
    }

    // MARK: Import

    /// Only one at a time. Reports the number of read files and all files to read.
    public func refresh(_ sourceId: Int64, _ report: @escaping Report = { _, _ in }) async throws {
        guard let source = try await sources().first(where: { $0.id == sourceId }) else { return }
        try await setState(sourceId, .scanning)
        do {
            let listing = try await Self.list(source.location)
            try await compare(sourceId, listing.audio)
            try await findRenamed(source, listing, report)
            try await findBooks(source, listing, report)
            try await readFiles(source, listing, report)
            try await library.write { [now] in
                try $0.run("UPDATE source SET state = 'ready', scanned_at = ? WHERE id = ?", now(), sourceId)
            }
        } catch is CancellationError {
            try await setState(sourceId, .cancelled)
            throw CancellationError()
        } catch let problem as SourceProblem {
            try await setState(sourceId, problem == .noPermission ? .noPermission : .unavailable)
        }
    }

    private func setState(_ id: Int64, _ state: Source.State) async throws {
        try await library.write { try $0.run("UPDATE source SET state = ? WHERE id = ?", state.rawValue, id) }
    }

    @concurrent private static func list(_ location: String) async throws -> Listing { try FileTree.list(location) }

    /// Marks new and changed files to be read. A missing file stays known, because it can come back.
    private func compare(_ sourceId: Int64, _ listed: [SourceFile]) async throws {
        struct Known {
            let id, size: Int64
            let modifiedMs: Int64?
            let state: String
        }
        try await library.write { session in
            var known = Dictionary(
                try session.all("SELECT id, path, size, modified_at, state FROM file WHERE source_id = ?", sourceId) {
                    ($0[1] as String, Known(id: $0[0], size: $0[2], modifiedMs: $0[3], state: $0[4]))
                }, uniquingKeysWith: { first, _ in first })
            for file in listed {
                guard let old = known.removeValue(forKey: file.path) else {
                    try session.run(
                        "INSERT INTO file (source_id, path, size, modified_at) VALUES (?, ?, ?, ?)", sourceId, file.path, file.size, file.modifiedMs)
                    continue
                }
                if old.size != file.size || old.modifiedMs != file.modifiedMs || old.state == "missing" {
                    try session.run("UPDATE file SET size = ?, modified_at = ?, state = 'new' WHERE id = ?", file.size, file.modifiedMs, old.id)
                }
            }
            for file in known.values {
                try session.run("DELETE FROM file WHERE id = ? AND id NOT IN (SELECT file_id FROM copy_file)", file.id)
                try session.run("UPDATE file SET state = 'missing' WHERE id = ?", file.id)
            }
        }
    }

    /// A new file with the content of a missing one from the same folder is the same file, so its book keeps everything.
    /// Different books can share a file, such as the introduction of a publisher, so that is not enough when nothing else
    /// is left of the copy. Folders that moved are recognized later by all their files.
    private func findRenamed(_ source: Source, _ listing: Listing, _ report: Report) async throws {
        struct Known {
            let id, size, copy, track: Int64
            let path: String
            let hash: String?
            let isMissing: Bool
        }
        struct Added {
            let id, size: Int64
            let path: String
            let modifiedMs: Int64?
        }
        struct Place: Hashable {
            let folder: String
            let size: Int64
        }
        let known = try await library.read { session in
            try session.all(
                """
                SELECT f.id, f.path, f.size, CASE WHEN f.hash = t.hash THEN f.hash END, cf.copy_id, t.id, f.state = 'missing'
                FROM file f JOIN copy_file cf ON cf.file_id = f.id JOIN track t ON t.id = cf.track_id WHERE f.source_id = ? ORDER BY t.position
                """, source.id
            ) { Known(id: $0[0], size: $0[2], copy: $0[4], track: $0[5], path: $0[1], hash: $0[3], isMissing: $0[6]) }
        }
        let missing = known.filter { $0.isMissing && $0.hash != nil }
        if missing.isEmpty { return }
        let places = Set(missing.map { Place(folder: folderOf($0.path), size: $0.size) })
        let added = try await library.read { session in
            try session.all(
                """
                SELECT id, path, size, modified_at FROM file
                WHERE source_id = ? AND state = 'new' AND id NOT IN (SELECT file_id FROM copy_file) ORDER BY path
                """, source.id
            ) { Added(id: $0[0], size: $0[2], path: $0[1], modifiedMs: $0[3]) }
        }.filter { places.contains(Place(folder: folderOf($0.path), size: $0.size)) }
        let urls = listing.audioUrls
        var found: [Int64: Added] = [:]
        for (index, file) in added.enumerated() {
            await report(index, added.count)
            guard let url = urls[file.path], let hash = try await readContent(url, in: source)?.hash else { continue }
            let old = missing.first { found[$0.id] == nil && $0.hash == hash && folderOf($0.path) == folderOf(file.path) }
            if let old { found[old.id] = file }
        }
        for copy in Dictionary(grouping: known, by: \.copy).values {
            let hasFound = copy.contains { found[$0.id] != nil }
            if !hasFound || copy.allSatisfy(\.isMissing) && copy.contains(where: { found[$0.id] == nil }) { continue }
            try await library.write { [found] session in
                for old in copy {
                    guard let file = found[old.id] else { continue }
                    try session.run("DELETE FROM file WHERE id = ?", file.id)
                    try session.run("UPDATE file SET path = ?, modified_at = ? WHERE id = ?", file.path, file.modifiedMs, old.id)
                    try Self.setState(session, file: old.id, track: old.track)
                }
            }
        }
    }

    private struct Loose {
        let id: Int64
        let path: String
        let edition: Int64?
    }

    /// Files without a book become books. A file added to the folder of a present book joins it.
    private func findBooks(_ source: Source, _ listing: Listing, _ report: Report) async throws {
        let hasNew = try await library.read {
            try $0.has("SELECT 1 FROM file WHERE source_id = ? AND state = 'new' AND id NOT IN (SELECT file_id FROM copy_file)", source.id)
        }
        if !hasNew { return }
        let files = try await library.read { session in
            try session.all(
                """
                SELECT f.id, f.path, cf.edition_id FROM file f LEFT JOIN copy_file cf ON cf.file_id = f.id
                WHERE f.source_id = ? AND f.state <> 'missing'
                """, source.id
            ) { Loose(id: $0[0], path: $0[1], edition: $0[2]) }
        }
        let loose = files.filter { $0.edition == nil }
        // Reading the tags can take long, and the user can stop only an import that shows itself.
        await report(0, loose.count)
        let folders = Set(loose.map { folderOf($0.path) })
        let neighbours = files.filter { $0.edition != nil && (source.kind == .book || Self.isNear($0.path, folders)) }
        let read = try await readTags((loose + neighbours).map(\.path), listing.audioUrls)
        let rules = try await library.read { session in
            Dictionary(
                try session.all("SELECT path, rule FROM source_rule WHERE source_id = ?", source.id) {
                    ($0[0] as String, SplitRule(rawValue: $0[1]) ?? .skip)
                }, uniquingKeysWith: { first, _ in first })
        }
        let grouping = groupFiles(
            read.map { ScannedFile(path: $0, tags: $1?.tags ?? Tags()) }, rules: rules, wholeSource: source.kind == .book)
        // Swift takes two Unicode forms of one name as equal, and SQLite does not.
        let byPath = Dictionary(files.map { ($0.path, $0) }, uniquingKeysWith: { first, _ in first })
        var waiting = grouping.undecided.flatMap(\.files)
        for found in grouping.books {
            try Task.checkCancellation()
            let inside = found.files.map { byPath[$0]! }
            let owners = Set(inside.compactMap(\.edition))
            if !inside.contains(where: { $0.edition == nil }) { continue }
            if owners.isEmpty {
                try await create(source, found, inside, read, listing)
            } else if let owner = owners.first, owners.count == 1,
                files.count(where: { $0.edition == owner }) == inside.count(where: { $0.edition != nil })
            {
                try await extend(source, owner, found, inside, read)
            } else {
                waiting += found.files
            }
        }
        // Files of a skipped folder wait too, or they would count as new every time.
        let placed = Set(grouping.books.flatMap(\.files))
        waiting += loose.map(\.path).filter { !placed.contains($0) }
        let undecided = waiting.compactMap { byPath[$0] }.filter { $0.edition == nil }.map(\.id)
        try await library.write { session in
            for id in undecided { try session.run("UPDATE file SET state = 'undecided' WHERE id = ?", id) }
        }
    }

    /// In the same folder or on another disc of the same book.
    private static func isNear(_ path: String, _ folders: Set<String>) -> Bool {
        let folder = folderOf(path)
        return folders.contains(folder)
            || folders.contains { !$0.isEmpty && (folderOf($0) == folder || !folder.isEmpty && folderOf(folder) == folderOf($0)) }
    }

    private func readTags(_ paths: [String], _ urls: [String: URL]) async throws -> [String: FileInfo?] {
        var queue = paths.compactMap { path in urls[path].map { (path, $0) } }[...]
        return try await withThrowingTaskGroup(of: (String, FileInfo?).self) { [tags] group in
            var read: [String: FileInfo?] = [:]
            func startNext() {
                guard let (path, url) = queue.popFirst() else { return }
                group.addTask { (path, await tags.read(url)) }
            }
            for _ in 0..<parallelReads { startNext() }
            for try await (path, info) in group {
                try Task.checkCancellation()
                read.updateValue(info, forKey: path)
                startNext()
            }
            return read
        }
    }

    private func create(_ source: Source, _ found: FoundBook, _ files: [Loose], _ read: [String: FileInfo?], _ listing: Listing) async throws {
        let infos = found.files.map { read[$0] ?? nil }
        // Some disks give the names with separate marks.
        let description = describeBook((found.name ?? source.name).precomposedStringWithCanonicalMapping, infos.map { $0?.tags ?? Tags() })
        let cover = await findCover(found, listing, title: description.title)
        try await library.write { [self] session in
            if let cover { try session.run("INSERT OR IGNORE INTO cover (hash, jpeg) VALUES (?, ?)", cover.hash, cover.jpeg) }
            // SQLite gives the id of a merged edition to the next one, and a late save would land in another book.
            let edition = try session.nextSeq()
            try session.run(
                "INSERT INTO edition (id, added_at, title, author, narrator, language, year, cover, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                edition, now(), description.title, description.author, description.narrator, description.language, description.year, cover?.hash,
                edition)
            let copy = try session.insert("INSERT INTO copy (edition_id, source_id, path) VALUES (?, ?, ?)", edition, source.id, found.path)
            var tracks: [Int64] = []
            for (position, file) in files.enumerated() {
                tracks.append(try Self.addTrack(session, edition, copy, position, file, infos[position]?.durationMs))
            }
            try session.run(
                "INSERT INTO cycle (edition_id, id, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, 0, ?)", edition, firstCycle, tracks[0],
                try session.nextSeq())
            try session.run(
                "INSERT INTO listening (edition_id, place_track, place_ms, paused_at, rate_percent) VALUES (?, ?, 0, ?, ?)", edition, tracks[0],
                now(), try library.readSettings(session).defaultRatePercent)
            try library.claimRates(session)
            try saveChapters(session, edition, Self.byTrack(tracks, infos))
        }
    }

    private static func byTrack(_ tracks: [Int64], _ infos: [FileInfo?]) -> [Int64: FileInfo] {
        zip(tracks, infos).reduce(into: [:]) { $0[$1.0] = $1.1 }
    }

    private static func addTrack(
        _ session: Session, _ edition: Int64, _ copy: Int64, _ position: Int, _ file: Loose, _ durationMs: Int64?
    ) throws -> Int64 {
        let track = try session.insert(
            "INSERT INTO track (edition_id, position, size, duration_ms, duration_source) SELECT ?, ?, size, ?, ? FROM file WHERE id = ?",
            edition, position, durationMs, durationMs == nil ? nil : "container", file.id)
        try session.run("INSERT INTO copy_file (file_id, edition_id, copy_id, track_id) VALUES (?, ?, ?, ?)", file.id, edition, copy, track)
        return track
    }

    /// The other files, also those missing now, keep their chapters.
    private func saveChapters(_ session: Session, _ edition: Int64, _ read: [Int64: FileInfo]) throws {
        guard let book = try library.readBook(session, edition) else { return }
        let files = book.tracks.enumerated().map { index, track in
            let known = book.embeddedChapters.filter { $0.place.track == index }.map { FileChapter(title: $0.title, startMs: $0.place.offsetMs) }
            let info = read[track.id] ?? FileInfo(chapters: known)
            return ChapterSource(path: track.path.precomposedStringWithCanonicalMapping, tags: info.tags, chapters: info.chapters)
        }
        try session.run("DELETE FROM chapter WHERE edition_id = ?", edition)
        for (index, chapter) in chaptersOf(files, unnamed: unnamedChapter).enumerated() {
            try session.run(
                "INSERT INTO chapter (edition_id, key, title, track_id, offset_ms) VALUES (?, ?, ?, ?, ?)", edition, "f:\(index)", chapter.title,
                book.tracks[chapter.place.track].id, chapter.place.offsetMs)
        }
    }

    /// The places stay with their files, whatever the new order.
    private func extend(_ source: Source, _ edition: Int64, _ found: FoundBook, _ files: [Loose], _ read: [String: FileInfo?]) async throws {
        let infos = found.files.map { read[$0] ?? nil }
        try await library.write { [self] session in
            let copy = try session.long(
                "SELECT cf.copy_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.source_id = ?", edition,
                source.id)
            try session.run("UPDATE copy SET path = ? WHERE id = ?", found.path, copy)
            try session.run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
            var tracks: [Int64] = []
            for (position, file) in files.enumerated() {
                if file.edition == nil {
                    tracks.append(try Self.addTrack(session, edition, copy, position, file, infos[position]?.durationMs))
                } else {
                    tracks.append(try session.long("SELECT track_id FROM copy_file WHERE file_id = ?", file.id))
                    try session.run("UPDATE track SET position = ? WHERE id = ?", position, tracks[position])
                }
            }
            // Tracks whose files are missing now go last in their old order.
            let missing = try session.all("SELECT id FROM track WHERE edition_id = ? AND position < 0 ORDER BY position DESC", edition) {
                $0[0] as Int64
            }
            for (index, track) in missing.enumerated() {
                try session.run("UPDATE track SET position = ? WHERE id = ?", files.count + index, track)
            }
            try saveChapters(session, edition, Self.byTrack(tracks, infos))
            try session.run("UPDATE edition SET fingerprint = NULL, seq = ? WHERE id = ?", try session.nextSeq(), edition)
        }
    }

    private func findCover(_ found: FoundBook, _ listing: Listing, title: String) async -> Cover? {
        let urls = listing.audioUrls
        for path in found.files.prefix(3) {
            if let url = urls[path], let cover = await tags.cover(url).flatMap(shrinkCover) { return cover }
        }
        let file = coverFile(listing.images, bookPath: found.path, files: found.files, title: title)
        return file.flatMap { try? Data(contentsOf: $0.url) }.flatMap(shrinkCover)
    }

    // MARK: Contents

    private struct Unread {
        let fileId: Int64
        let path: String
        let edition, track: Int64
        let hasDuration: Bool
        /// Another file has taken the place of the one that gave the known length and chapters.
        let isReplaced: Bool
    }

    private func readFiles(_ source: Source, _ listing: Listing, _ report: Report) async throws {
        let unread = try await library.read { session in
            try session.all(
                """
                SELECT f.id, f.path, cf.edition_id, cf.track_id, t.duration_ms IS NOT NULL, t.hash IS NULL AND (f.hash IS NOT NULL OR f.size <> t.size)
                FROM file f JOIN copy_file cf ON cf.file_id = f.id JOIN track t ON t.id = cf.track_id
                WHERE f.source_id = ? AND f.state = 'new' ORDER BY cf.edition_id, t.position
                """, source.id
            ) { Unread(fileId: $0[0], path: $0[1], edition: $0[2], track: $0[3], hasDuration: $0[4], isReplaced: $0[5]) }
        }
        let urls = listing.audioUrls
        let sizes = Dictionary(listing.audio.map { ($0.path, $0.size) }, uniquingKeysWith: { first, _ in first })
        await report(0, unread.count)
        for (index, file) in unread.enumerated() {
            try Task.checkCancellation()
            var content: Content?
            var info: FileInfo?
            if let url = urls[file.path] {
                content = try await readContent(url, in: source)
                // Changed since the listing, perhaps into another recording. The next import sees it with its new size.
                if let content, content.size != sizes[file.path] { continue }
                if content != nil, content?.durationMs == nil, !file.hasDuration || file.isReplaced, let duration = await tags.durationMs(url) {
                    content?.durationMs = duration
                    content?.durationSource = "container"
                }
                if content != nil, file.isReplaced { info = await tags.read(url) }
            }
            let isLastOfBook = index + 1 == unread.count || unread[index + 1].edition != file.edition
            try await identifying { [self, content, info] session in
                if try saveContent(session, file, content), let info { try saveChapters(session, file.edition, [file.track: info]) }
                return isLastOfBook ? [try identify(session, file.edition)] : []
            }
            await report(index + 1, unread.count)
        }
        // An import interrupted between two files of a book leaves nothing unread but no identity either.
        try await identifying { [self] session in
            try session.all(
                "SELECT DISTINCT e.id FROM edition e JOIN copy c ON c.edition_id = e.id WHERE e.fingerprint IS NULL AND c.source_id = ?", source.id
            ) { $0[0] as Int64 }.map { try identify(session, $0) }
        }
    }

    /// The player must hear about every merged book.
    private func identifying(_ block: @escaping @Sendable (Session) throws -> [Merged?]) async throws {
        for merged in try await library.write(block) { if let merged { didMerge.yield(merged) } }
    }

    private struct Content {
        let hash: String
        let size: Int64
        var durationMs: Int64?
        var durationSource: String?
    }

    /// Nil when the file itself cannot be read, which says nothing about the files of an unplugged disk.
    private func readContent(_ url: URL, in source: Source) async throws -> Content? {
        do {
            return try await Self.readContent(url)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if !URL(filePath: source.location).exists { throw SourceProblem.unavailable }
            return nil
        }
    }

    @concurrent private static func readContent(_ url: URL) async throws -> Content {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        var digest = SHA256()
        var size = 0
        while true {
            try Task.checkCancellation()
            let count = try autoreleasepool {
                let part = try file.read(upToCount: hashedAtOnce) ?? Data()
                digest.update(data: part)
                return part.count
            }
            if count == 0 { break }
            size += count
        }
        let window = ByteWindow(count: size) { offset, count in
            try autoreleasepool {
                try file.seek(toOffset: UInt64(offset))
                return try file.read(upToCount: count) ?? Data()
            }
        }
        let index = indexMp3(window)
        if let error = window.error { throw error }
        if index == nil, try file.isCut(size: size) { throw CocoaError(.fileReadCorruptFile) }
        return Content(hash: digest.finalize().hex, size: Int64(size), durationMs: index?.durationMs, durationSource: index == nil ? nil : "mp3_frames")
    }

    /// False when the file is damaged or waits for the user.
    private func saveContent(_ session: Session, _ file: Unread, _ content: Content?) throws -> Bool {
        guard let content else {
            // A cut file declares its full length.
            try session.run(
                """
                UPDATE track SET duration_ms = NULL, duration_source = NULL
                WHERE id = ? AND hash IS NULL AND size = (SELECT size FROM file WHERE id = ?)
                """, file.track, file.fileId)
            try session.run("UPDATE file SET state = 'damaged' WHERE id = ?", file.fileId)
            return false
        }
        try session.run("UPDATE file SET hash = ? WHERE id = ?", content.hash, file.fileId)
        // Without a hash the size is all that is known about the file that the user has listened to.
        if try session.has("SELECT 1 FROM track t JOIN file f ON f.id = ? WHERE t.id = ? AND t.hash IS NULL AND t.size <> f.size", file.fileId, file.track),
            try library.readBook(session, file.edition)?.listening.isUntouched == false
        {
            try session.run("UPDATE file SET state = 'changed' WHERE id = ?", file.fileId)
            return false
        }
        if let duration = content.durationMs {
            try session.run(
                "UPDATE track SET duration_ms = ?, duration_source = ? WHERE id = ? AND (hash IS NULL OR hash = ?)", duration,
                content.durationSource, file.track, content.hash)
        }
        try session.run(
            "UPDATE track SET hash = ?, size = (SELECT size FROM file WHERE id = ?) WHERE id = ? AND hash IS NULL", content.hash, file.fileId,
            file.track)
        try Self.setState(session, file: file.fileId, track: file.track)
        return try session.has("SELECT 1 FROM file WHERE id = ? AND state = 'ready'", file.fileId)
    }

    private static func setState(_ session: Session, file: Int64, track: Int64) throws {
        try session.run(
            """
            UPDATE file SET state = (SELECT CASE WHEN t.hash <> file.hash THEN 'changed' WHEN t.duration_ms IS NULL THEN 'damaged' ELSE 'ready' END
                FROM track t WHERE t.id = ?) WHERE id = ?
            """, track, file)
    }

    private func hashes(_ session: Session, _ edition: Int64) throws -> [String?] {
        try session.all("SELECT hash FROM track WHERE edition_id = ? ORDER BY position", edition) { $0[0] as String? }
    }

    /// Gives the edition its identity once all files are read. The same files under another edition are its copy.
    private func identify(_ session: Session, _ edition: Int64) throws -> Merged? {
        let hashes = try hashes(session, edition)
        guard let fingerprint = copyFingerprint(hashes) else { return nil }
        let isNew = try session.has("SELECT 1 FROM edition WHERE id = ? AND uid IS NULL", edition)
        if isNew, var uid = editionUid(hashes) {
            let similar = try session.all("SELECT id FROM edition WHERE id <> ? AND (uid = ? OR fingerprint = ?)", edition, uid, fingerprint) {
                $0[0] as Int64
            }
            // The uid outlives a replaced file, so only the present files tell whether the recording is the same.
            if let same = try similar.first(where: { editionUid(try self.hashes(session, $0)) == uid }) {
                return try merge(session, edition, into: same)
            }
            // Another book can hold this name since its files were replaced.
            while try session.has("SELECT 1 FROM edition WHERE uid = ?", uid), let next = editionUid([uid]) { uid = next }
            try session.run("UPDATE edition SET uid = ? WHERE id = ?", uid, edition)
            try library.outlastRemoval(session, edition, uid)
        } else {
            // The other device has had these files all along, and here they were not complete.
            let same = try session.one(
                "SELECT id FROM edition WHERE id <> ? AND fingerprint = ? AND NOT EXISTS (SELECT 1 FROM copy WHERE edition_id = edition.id)", edition,
                fingerprint
            ) { $0[0] as Int64 }
            if let same { return try merge(session, edition, into: same) }
        }
        // Until now both devices have left out what concerns these files.
        if try isNew || session.has("SELECT 1 FROM edition WHERE id = ? AND fingerprint IS NOT ?", edition, fingerprint) {
            try library.receiveAgain(session)
            try library.renumber(session, edition)
        }
        try session.run("UPDATE edition SET fingerprint = ?, seq = ? WHERE id = ?", fingerprint, try session.nextSeq(), edition)
        return nil
    }

    private func merge(_ session: Session, _ from: Int64, into: Int64) throws -> Merged {
        func tracks(_ edition: Int64) throws -> [(hash: String, id: Int64)] {
            try session.all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { ($0[0], $0[1]) }
        }
        // The same file can be in a book twice, so every track gets its own pair.
        var free = Dictionary(grouping: try tracks(into), by: \.hash).mapValues { $0.map(\.id)[...] }
        var pairs: [Int64: Int64] = [:]
        for track in try tracks(from) { pairs[track.id] = free[track.hash]?.popFirst() }
        try library.joinListening(session, from: from, into: into, tracks: pairs)
        let copies = try session.all("SELECT id, source_id, path FROM copy WHERE edition_id = ?", from) {
            (id: $0[0] as Int64, source: $0[1] as Int64, path: $0[2] as String)
        }
        let files = try session.all(
            """
            SELECT cf.copy_id, cf.file_id, cf.track_id, f.path FROM copy_file cf JOIN file f ON f.id = cf.file_id
            WHERE cf.edition_id = ? ORDER BY cf.file_id
            """, from
        ) { (copy: $0[0] as Int64, file: $0[1] as Int64, track: $0[2] as Int64, path: $0[3] as String) }
        try library.leaveName(session, from)
        try session.run("DELETE FROM edition WHERE id = ?", from)
        for (id, source, path) in copies {
            let inside = files.filter { $0.copy == id }
            // Two copies can lie in one folder, but the path of a file belongs to one of them only.
            let isTaken = try session.has("SELECT 1 FROM copy WHERE source_id = ? AND path = ? AND edition_id = ?", source, path, into)
            guard let free = isTaken ? inside.first?.path : path else { continue }
            let copy = try session.insert("INSERT INTO copy (edition_id, source_id, path) VALUES (?, ?, ?)", into, source, free)
            for file in inside {
                try session.run(
                    "INSERT INTO copy_file (file_id, edition_id, copy_id, track_id) VALUES (?, ?, ?, ?)", file.file, into, copy, pairs[file.track])
            }
        }
        try forgetMovedCopies(session, into)
        return Merged(from: from, into: into)
    }

    /// After a folder was renamed, its old copy has no files left and only looks like a problem.
    private func forgetMovedCopies(_ session: Session, _ edition: Int64) throws {
        let gone = try session.all(
            """
            SELECT c.id FROM copy c WHERE c.edition_id = ?
                AND NOT EXISTS (SELECT 1 FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.copy_id = c.id AND f.state <> 'missing')
            """, edition
        ) { $0[0] as Int64 }
        for copy in gone {
            try session.run("DELETE FROM file WHERE id IN (SELECT file_id FROM copy_file WHERE copy_id = ?)", copy)
            try session.run("DELETE FROM copy WHERE id = ?", copy)
        }
    }

    // MARK: Changed files

    /// The user confirmed that a changed file is the same recording. The place before that goes to the history.
    public func acceptChanged(_ edition: Int64) async throws {
        try await library.write { [library, now] session in
            guard let book = try library.readBook(session, edition) else { return }
            try library.remember(session, book, book.listening.history(nowMs: now()))
            let changed = try session.all(
                "SELECT cf.file_id, cf.track_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.state = 'changed'",
                edition
            ) { (file: $0[0] as Int64, track: $0[1] as Int64) }
            for (file, track) in changed {
                try session.run(
                    """
                    UPDATE track SET hash = NULL, size = (SELECT size FROM file WHERE id = ?), duration_ms = NULL, duration_source = NULL WHERE id = ?
                    """, file, track)
                try session.run("UPDATE file SET state = 'new' WHERE id = ?", file)
            }
            try session.run("UPDATE edition SET fingerprint = NULL WHERE id = ?", edition)
        }
    }

    /// Reads the unreadable files of a book again with the next `refresh`.
    public func retryDamaged(_ edition: Int64) async throws {
        try await library.write {
            try $0.run(
                "UPDATE file SET state = 'new' WHERE state = 'damaged' AND id IN (SELECT file_id FROM copy_file WHERE edition_id = ?)", edition)
        }
    }

    /// The files are another recording. They become a book of their own and this one keeps its progress without them.
    public func separateChanged(_ edition: Int64) async throws {
        try await library.write { session in
            let copies = try session.all(
                "SELECT DISTINCT cf.copy_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.state = 'changed'",
                edition
            ) { $0[0] as Int64 }
            for copy in copies {
                try session.run("UPDATE file SET state = 'new', hash = NULL WHERE id IN (SELECT file_id FROM copy_file WHERE copy_id = ?)", copy)
                try session.run("DELETE FROM copy WHERE id = ?", copy)
            }
        }
    }
}

extension Listing {
    fileprivate var audioUrls: [String: URL] { Dictionary(audio.map { ($0.path, $0.url) }, uniquingKeysWith: { first, _ in first }) }
}
