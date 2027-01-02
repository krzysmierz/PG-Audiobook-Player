import Domain
import Foundation
import Testing
@testable import Library

/// 1 s of an MP3 is 38.28 frames.
private let frames = 100
private let durationMs: Int64 = 2_612

private final class FakeTags: TagReader, @unchecked Sendable {
    /// By file name, changed only between imports.
    var known: [String: FileInfo] = [:]

    func read(_ url: URL) async -> FileInfo? { known[url.lastPathComponent] ?? FileInfo() }
    func durationMs(_ url: URL) async -> Int64? { known[url.lastPathComponent]?.durationMs }
    func cover(_ url: URL) async -> Data? { nil }
}

private func place(_ track: Int, _ offsetMs: Int64) -> TrackPosition { TrackPosition(track: track, offsetMs: offsetMs) }

@MainActor final class ImporterTests {
    private let folder, root: URL
    private let tags = FakeTags()
    private let library: Library
    private let importer: Importer

    init() async throws {
        folder = try temporaryFolder()
        root = folder.appending(path: "audio")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        library = Library(Database(folder: folder.appending(path: "db"), migrations: try Migrations(folder: released)))
        importer = Importer(library, tags: tags, unnamedChapter: { "Rozdział \($0)" })
        try await library.open()
    }

    deinit { try? FileManager.default.removeItem(at: folder) }

    /// The letter makes the content of every file different.
    private func mp3(_ path: String, _ content: Character, frames: Int = frames) throws {
        let frame = Data([0xFF, 0xFB, 0x90, 0]) + Data(repeating: content.asciiValue!, count: 413)
        try write(path, (0..<frames).reduce(into: Data()) { data, _ in data.append(frame) })
    }

    private func write(_ path: String, _ data: Data) throws {
        let file = root.appending(path: path)
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try data.write(to: file)
    }

    private func move(_ from: String, _ to: String) throws {
        try FileManager.default.moveItem(at: root.appending(path: from), to: root.appending(path: to))
    }

    private func source() async throws -> Int64 {
        try await importer.addSource(.library, root)
        return try #require(try await importer.sources().first { $0.location == root.path }).id
    }

    private func books() async throws -> [LibraryBook] { try await library.books().sorted { $0.title < $1.title } }

    private func book(_ title: String) async throws -> Book {
        // Some tests ask from a report, before the book exists, and only an error they let through is a failure.
        guard let id = try await books().first(where: { $0.title == title })?.id else { throw CocoaError(.fileNoSuchFile) }
        return try #require(try await library.book(id))
    }

    private func query(_ sql: String) async throws -> [String?] {
        try await library.read { try $0.all(sql) { String?.fromDatabaseValue($0[0]) ?? (($0[0] as Int64?).map { String($0) }) } }
    }

    private func listen(_ title: String, _ place: TrackPosition) async throws {
        let book = try await book(title)
        var listening = book.listening
        listening.move(to: place, furthest: place, interruption: nil, pausedAtMs: Date.now.ms, by: library.installation)
        try await library.save(book, listening, isPlaying: true).value
    }

    @Test func folderBecomesABookWithExactLengthsAndAnIdentity() async throws {
        try mp3("Lalka/02.mp3", "b")
        try mp3("Lalka/01.mp3", "a")
        try mp3("Lalka/.ukryty.mp3", "c")
        try await importer.refresh(source())
        let book = try await book("Lalka")
        #expect(book.tracks.map(\.path) == ["Lalka/01.mp3", "Lalka/02.mp3"])
        #expect(book.durationsMs == [durationMs, durationMs])
        #expect(book.chapters.map(\.title) == ["01", "02"])
        #expect(try await query("SELECT uid FROM edition")[0] != nil)
        #expect(try await query("SELECT fingerprint FROM edition")[0] != nil)
        #expect(try await books().map(\.problem) == [nil])
    }

    @Test func unchangedFolderIsNotReadAgain() async throws {
        try mp3("Lalka/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await importer.refresh(id) { _, total in #expect(total == 0) }
        #expect(try await books().count == 1)
    }

    @Test func interruptedImportGoesOnWithoutDuplicates() async throws {
        for (index, content) in "abc".enumerated() { try mp3("Lalka/0\(index).mp3", content) }
        let id = try await source()
        let importing = Task {
            try await importer.refresh(id) { done, _ in if done == 1 { withUnsafeCurrentTask { $0?.cancel() } } }
        }
        await #expect(throws: CancellationError.self) { try await importing.value }
        #expect(try await importer.sources().map(\.state) == [.cancelled])
        #expect(try await book("Lalka").lengthMs == nil)
        try await importer.refresh(id) { _, total in #expect(total == 2) }
        #expect(try await book("Lalka").lengthMs == 3 * durationMs)
        #expect(try await books().count == 1)
    }

    @Test func fileCopiedLaterJoinsItsBookAndThePlaceStaysInTheSameFile() async throws {
        try mp3("Lalka/02.mp3", "b")
        try mp3("Lalka/03.mp3", "c")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(0, 500))
        let uid = try await query("SELECT uid FROM edition")
        try mp3("Lalka/01.mp3", "a")
        try await importer.refresh(id)
        let book = try await book("Lalka")
        #expect(book.chapters.map(\.title) == ["01", "02", "03"])
        #expect(book.listening.place == place(1, 500))
        #expect(try await query("SELECT uid FROM edition") == uid)
    }

    @Test func renamedFolderKeepsTheProgress() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("Lalka/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(1, 700))
        try move("Lalka", "Lalka Prus")
        try await importer.refresh(id)
        let book = try await book("Lalka")
        #expect(book.listening.place == place(1, 700))
        #expect(book.tracks[0].path == "Lalka Prus/01.mp3")
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await query("SELECT id FROM file").count == 2)
    }

    @Test func renamedFilesKeepTheirBookAndProgress() async throws {
        for (name, content) in [("1", "a"), ("2", "b"), ("3", "c")] { try mp3("Lalka/\(name).mp3", Character(content)) }
        try mp3("Solo/stary.mp3", "d")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(1, 700))
        try await listen("Solo", place(0, 300))
        try move("Lalka/2.mp3", "Lalka/02.mp3")
        try move("Solo/stary.mp3", "Solo/nowy.mp3")
        try await importer.refresh(id)
        #expect(try await books().map(\.title) == ["Lalka", "Solo"])
        #expect(try await books().map(\.problem) == [nil, nil])
        #expect(try await book("Lalka").tracks.map(\.path) == ["Lalka/1.mp3", "Lalka/02.mp3", "Lalka/3.mp3"])
        #expect(try await book("Lalka").listening.place == place(1, 700))
        #expect(try await book("Solo").tracks.map(\.path) == ["Solo/nowy.mp3"])
        #expect(try await book("Solo").listening.place == place(0, 300))
    }

    @Test func fileSharedByTwoRecordingsDoesNotJoinThem() async throws {
        try mp3("Tom/01.mp3", "w")
        try mp3("Tom/02.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Tom", place(1, 700))
        try FileManager.default.removeItem(at: root.appending(path: "Tom"))
        try mp3("Drugi/01.mp3", "w")
        try mp3("Drugi/02.mp3", "b")
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil, .gone])
        #expect(try await book("Drugi").listening.place == .start)

        // The same in one folder, with other names.
        try FileManager.default.removeItem(at: root.appending(path: "Drugi"))
        try mp3("Tom/1 wstęp.mp3", "w")
        try mp3("Tom/2 tekst.mp3", "c")
        try await importer.refresh(id)
        #expect(try await books().count == 3)
        #expect(try await query("SELECT id FROM track WHERE edition_id = (SELECT min(id) FROM edition)").count == 2)
    }

    @Test func listeningBetweenAMergeAndItsNewsGoesToTheMergedBook() async throws {
        try mp3("A/01.mp3", "a")
        try mp3("A/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("A", place(1, 300))
        try mp3("B/01.mp3", "b")
        try mp3("B/02.mp3", "a")
        var open: Book?
        try await importer.refresh(id) { _, _ in if open == nil { open = try? await self.book("B") } }
        let late = try #require(open)
        var listening = late.listening
        listening.move(to: place(1, 800), furthest: place(1, 800), interruption: nil, pausedAtMs: 0, by: library.installation)
        try await library.save(late, listening, isPlaying: true).value
        // B has these files in the other order.
        #expect(try await book("A").listening.place == place(0, 800))
        #expect(try await book("A").listening.furthest == place(1, 300))
        #expect(try await query("SELECT place_ms FROM history") == ["300"])
    }

    @Test func lateSaveOfAJoinedCopyKeepsTheFinishedCycle() async throws {
        try mp3("A/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        let kept = try await book("A")
        var finished = kept.listening
        finished.finish(by: library.installation, nowMs: 2_000)
        try await library.save(kept, finished, isPlaying: true).value
        try mp3("B/01.mp3", "a")
        var open: Book?
        try await importer.refresh(id) { _, _ in if open == nil { open = try? await self.book("B") } }
        let late = try #require(open)
        #expect(try await query("SELECT id FROM cycle") == ["1"])
        for offset in [800, 900] as [Int64] {
            var listening = late.listening
            listening.move(to: place(0, offset), furthest: place(0, offset), interruption: nil, pausedAtMs: 0, by: library.installation)
            try await library.save(late, listening, isPlaying: true).value
        }
        #expect(try await book("A").listening.place == place(0, 900))
        #expect(try await book("A").listening.finishedAtMs == nil)
        #expect(try await query("SELECT finished_at FROM cycle ORDER BY finished_at") == [nil, "2000"])
    }

    @Test func lateSaveOfTheKeptBookKeepsTheFinishedCycleOfTheJoinedCopy() async throws {
        try mp3("A/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        let open = try await book("A")
        try mp3("B/01.mp3", "a")
        try await importer.refresh(id) { _, _ in
            guard let copy = try? await self.book("B") else { return }
            var finished = copy.listening
            finished.finish(by: self.library.installation, nowMs: 2_000)
            try? await self.library.save(copy, finished, isPlaying: true).value
        }
        #expect(try await book("A").listening.finishedAtMs == 2_000)
        var listening = open.listening
        listening.move(to: place(0, 800), furthest: place(0, 800), interruption: nil, pausedAtMs: 0, by: library.installation)
        try await library.save(open, listening, isPlaying: true).value
        #expect(try await query("SELECT finished_at FROM cycle WHERE finished_at IS NOT NULL") == ["2000"])
    }

    @Test func bookFinishedAfterAMergeStaysFinishedAfterALateSave() async throws {
        try mp3("A/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try mp3("B/01.mp3", "a")
        var open: Book?
        try await importer.refresh(id) { _, _ in if open == nil { open = try? await self.book("B") } }
        let kept = try await book("A")
        var finished = kept.listening
        finished.finish(by: library.installation, nowMs: 2_000)
        try await library.save(kept, finished).value
        let late = try #require(open)
        for offset in [800, 900] as [Int64] {
            var listening = late.listening
            listening.move(to: place(0, offset), furthest: place(0, offset), interruption: nil, pausedAtMs: 0, by: library.installation)
            try await library.save(late, listening, isPlaying: true).value
        }
        #expect(try await book("A").listening.place == place(0, 900))
        #expect(try await query("SELECT finished_at FROM cycle ORDER BY finished_at") == [nil, "2000"])
    }

    @Test func furthestPlaceOfAnOlderCopyIsKept() async throws {
        try mp3("A/01.mp3", "a")
        try mp3("A/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try mp3("B/01.mp3", "a")
        try mp3("B/02.mp3", "b")
        try await importer.refresh(id) { done, _ in
            guard done == 0 else { return }
            try? await self.listen("B", place(1, 900))
            try? await Task.sleep(for: .milliseconds(5))
            try? await self.listen("A", place(0, 500))
        }
        #expect(try await book("A").listening.place == place(0, 500))
        #expect(try await book("A").listening.furthest == place(1, 900))
    }

    @Test func twoEqualFilesInOneFolderAreCopiesOfOneBook() async throws {
        try mp3("X/Lalka.mp3", "a")
        try mp3("X/Inna.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await importer.decide(try #require(try await importer.undecided().first), .bookPerFile)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await query("SELECT id FROM copy").count == 2)
    }

    @Test func onlyThePresentFilesDecideWhetherABookIsACopy() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("Lalka/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try mp3("Lalka/02.mp3", "x", frames: frames * 2)
        try await importer.refresh(id)
        try await importer.acceptChanged(books()[0].id)
        try await importer.refresh(id)
        try mp3("Dawna/01.mp3", "a")
        try mp3("Dawna/02.mp3", "b")
        try mp3("Kopia/01.mp3", "a")
        try mp3("Kopia/02.mp3", "x", frames: frames * 2)
        try await importer.refresh(id)
        #expect(try await books().map(\.title) == ["Dawna", "Lalka"])
        #expect(try await query("SELECT id FROM copy").count == 3)
    }

    @Test func joinedCopyBringsItsFinishedCycleHistoryAndThePlaceInARepeatedFile() async throws {
        func copy(_ folder: String) throws { for (index, content) in "aba".enumerated() { try mp3("\(folder)/0\(index).mp3", content) } }
        try copy("A")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("A", place(1, 400))
        try copy("B")
        try await importer.refresh(id) { done, _ in
            guard done == 0, let book = try? await self.book("B") else { return }
            let me = self.library.installation
            var finished = book.listening
            finished.move(to: place(2, 2_000), furthest: place(2, 2_000), interruption: nil, pausedAtMs: 0, by: me)
            finished.finish(by: me, nowMs: 5_000)
            var again = finished
            again.startCycle("drugi", by: me, nowMs: 0)
            again.move(to: place(2, 900), furthest: place(2, 900), interruption: nil, pausedAtMs: 0, by: me)
            try? await Task.sleep(for: .milliseconds(5))
            try? await self.library.save(book, finished, isPlaying: true).value
            try? await self.library.save(book, again, [finished.history(nowMs: Date.now.ms)], isPlaying: true).value
        }
        let listening = try await book("A").listening
        #expect(listening.cycle == "drugi" && listening.place == place(2, 900))
        #expect(try await query("SELECT finished_at FROM cycle WHERE finished_at IS NOT NULL") == ["5000"])
        #expect(try await query("SELECT id FROM cycle").count == 3)
        #expect(try await query("SELECT place_ms FROM history ORDER BY place_ms") == ["400", "2000"])
    }

    @Test func sameFilesInAnotherOrderAndFolderAreOneEdition() async throws {
        try mp3("A/01.mp3", "a")
        try mp3("A/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("A", place(1, 300))
        try mp3("B/01.mp3", "b")
        try mp3("B/02.mp3", "a")
        try await importer.refresh(id)
        #expect(try await books().map(\.title) == ["A"])
        #expect(try await query("SELECT id FROM copy").count == 2)
        #expect(try await book("A").listening.place == place(1, 300))
    }

    @Test func listeningToTheNewCopyBeforeItIsRecognizedIsNotLost() async throws {
        try mp3("A/01.mp3", "a")
        try mp3("A/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("A", place(0, 400))
        try mp3("B/01.mp3", "b")
        try mp3("B/02.mp3", "a")
        try await Task.sleep(for: .milliseconds(5))
        try await importer.refresh(id) { done, _ in if done == 0 { try? await self.listen("B", place(0, 900)) } }
        #expect(try await book("A").listening.place == place(1, 900))
        #expect(try await query("SELECT place_ms FROM history") == ["400"])
    }

    @Test func missingFolderKeepsTheBooksAndComingBackRestoresThem() async throws {
        try mp3("Lalka/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(0, 400))
        let away = folder.appending(path: "gdzie indziej")
        try FileManager.default.moveItem(at: root, to: away)
        try await importer.refresh(id)
        #expect(try await importer.sources().map(\.state) == [.unavailable])
        #expect(try await books().map(\.problem) == [.gone])
        #expect(try await library.files(books()[0].id) == [])
        try FileManager.default.moveItem(at: away, to: root)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Lalka").listening.place == place(0, 400))

        try FileManager.default.moveItem(at: root, to: away)
        try await importer.moveSource(id, to: away)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await library.files(books()[0].id).map(\.url.path) == [away.appending(path: "Lalka/01.mp3").path])
    }

    /// An unplugged disk ends the reading in the middle, and its files are not damaged because of that.
    @Test func diskUnpluggedDuringTheImportDamagesNothing() async throws {
        for (index, content) in "abc".enumerated() { try mp3("Lalka/0\(index).mp3", content) }
        let id = try await source()
        let away = folder.appending(path: "odłączony")
        try await importer.refresh(id) { [root] done, _ in
            if done == 1 { try? FileManager.default.moveItem(at: root, to: away) }
        }
        #expect(try await importer.sources().map(\.state) == [.unavailable])
        try FileManager.default.moveItem(at: away, to: root)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Lalka").lengthMs == 3 * durationMs)
    }

    @Test func folderWithoutPermissionKeepsItsBooks() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("Faraon/01.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        let closed = root.appending(path: "Lalka").path
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: closed)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: closed) }
        try await importer.refresh(id)
        #expect(try await importer.sources().map(\.state) == [.noPermission])
        #expect(try await query("SELECT DISTINCT state FROM file") == ["ready"])
    }

    @Test func removingTheSourceKeepsTheProgressAndAddingItAgainFindsTheBook() async throws {
        try mp3("Lalka/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(0, 400))
        try await importer.removeSource(id)
        #expect(try await books().map(\.problem) == [.gone])
        try await importer.refresh(source())
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Lalka").listening.place == place(0, 400))
    }

    @Test func changedFileWaitsForTheUser() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("Lalka/02.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(1, 400))
        try mp3("Lalka/02.mp3", "x", frames: frames * 2)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [.changed])
        #expect(try await book("Lalka").lengthMs == 2 * durationMs)
        // Another recording must not play with this progress.
        #expect(try await library.files(books()[0].id).map(\.url.lastPathComponent) == ["01.mp3"])

        try await importer.acceptChanged(books()[0].id)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Lalka").lengthMs == durationMs + 5_224)
        #expect(try await book("Lalka").listening.place == place(1, 400))
        #expect(try await query("SELECT place_ms FROM history") == ["400"])
    }

    @Test func fileReplacedBeforeItsFirstReadingWaitsForTheUser() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("Lalka/02.mp3", "b")
        let id = try await source()
        let importing = Task {
            try await importer.refresh(id) { done, _ in if done == 1 { withUnsafeCurrentTask { $0?.cancel() } } }
        }
        await #expect(throws: CancellationError.self) { try await importing.value }
        try await listen("Lalka", place(1, 1_500))
        try mp3("Lalka/02.mp3", "x", frames: frames * 2)
        // Also before the import has noticed.
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [true, false])
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [.changed])
        #expect(try await library.files(books()[0].id).map(\.url.lastPathComponent) == ["01.mp3"])
        try await importer.acceptChanged(books()[0].id)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Lalka").listening.place == place(1, 1_500))
    }

    @Test func fileReplacedAfterTheListingIsReadWithTheNextImport() async throws {
        try mp3("Lalka/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id) { done, _ in
            guard done == 0, (try? await self.listen("Lalka", place(0, 1_500))) != nil else { return }
            try? self.mp3("Lalka/01.mp3", "x", frames: frames * 2)
        }
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [false])
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [.changed])
    }

    /// Two files of one book, the second replaced before its first reading.
    private func replaceSecond(_ steps: [Data]) async throws {
        for (name, title) in [("cz 1.m4b", "Pierwszy"), ("cz 2.m4b", "Drugi")] {
            try write("Solaris/\(name)", mp4(title, 200))
            tags.known[name] = FileInfo(chapters: [FileChapter(title: title, startMs: 0)], durationMs: 120_000)
        }
        let id = try await source()
        let importing = Task {
            try await importer.refresh(id) { done, _ in if done == 1 { withUnsafeCurrentTask { $0?.cancel() } } }
        }
        await #expect(throws: CancellationError.self) { try await importing.value }
        try await listen("Solaris", place(1, 90_000))
        tags.known["cz 2.m4b"] = FileInfo(chapters: [FileChapter(title: "Obcy", startMs: 0)], durationMs: 60_000)
        for step in steps {
            try write("Solaris/cz 2.m4b", step)
            try await importer.refresh(id)
        }
    }

    private func mp4(_ content: String, _ count: Int) -> Data {
        let sound = Data(content.utf8) + Data(count: count - content.utf8.count)
        return Data([0, 0, 0, 16]) + Data("ftypM4B ".utf8) + Data(count: 4) + withUnsafeBytes(of: UInt32(count + 8).bigEndian) { Data($0) }
            + Data("mdat".utf8) + sound
    }

    @Test(arguments: [false, true]) func nothingOfAnotherRecordingIsUsedBeforeTheDecision(isCutFirst: Bool) async throws {
        let other = mp4("Obcy", 400)
        try await replaceSecond(isCutFirst ? [other.dropLast(50), other] : [other])
        #expect(try await books().map(\.problem) == [.changed])
        let book = try await book("Solaris")
        #expect(book.chapters.map(\.title) == ["Pierwszy", "Drugi"] && book.durationsMs == [120_000, 120_000])
        #expect(book.listening.place == place(1, 90_000))
        try await importer.acceptChanged(book.id)
        try await importer.refresh(source())
        let accepted = try await self.book("Solaris")
        #expect(accepted.chapters.map(\.title) == ["Pierwszy", "Obcy"] && accepted.durationsMs == [120_000, 60_000])
        #expect(accepted.listening.place == place(1, 60_000))
    }

    @Test func missingFileKeepsItsChaptersWhileAnotherIsAccepted() async throws {
        for (name, title) in [("cz 1.m4b", "Pierwszy"), ("cz 2.m4b", "Drugi")] {
            try write("Solaris/\(name)", mp4(title, 200))
            tags.known[name] = FileInfo(chapters: [FileChapter(title: title, startMs: 0)], durationMs: 120_000)
        }
        let id = try await source()
        try await importer.refresh(id)
        try move("Solaris/cz 1.m4b", "odłożony.tmp")
        try write("Solaris/cz 2.m4b", mp4("Nowy", 400))
        tags.known["cz 2.m4b"] = FileInfo(chapters: [FileChapter(title: "Nowy", startMs: 0)], durationMs: 60_000)
        try await importer.refresh(id)
        try await importer.acceptChanged(books()[0].id)
        try await importer.refresh(id)
        try move("odłożony.tmp", "Solaris/cz 1.m4b")
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await book("Solaris").chapters.map(\.title) == ["Pierwszy", "Nowy"])
    }

    @Test func movedSourceDoesNotPlayAnotherRecordingBeforeItIsRead() async throws {
        try mp3("Lalka/01.mp3", "a")
        try mp3("inny/Lalka/01.mp3", "x", frames: frames * 2)
        try await importer.addSource(.book, root.appending(path: "Lalka"))
        let id = try await importer.sources()[0].id
        try await importer.refresh(id)
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [true])
        try await importer.moveSource(id, to: root.appending(path: "inny/Lalka"))
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [false])
    }

    @Test func acceptedFileBringsItsChaptersAndLimitsThePlace() async throws {
        func write(_ content: Character, _ count: Int, _ start: Int64, _ durationMs: Int64) throws {
            try self.write("plik.m4b", Data(repeating: content.asciiValue!, count: count))
            tags.known["plik.m4b"] = FileInfo(
                tags: Tags(title: "Solaris"), chapters: [FileChapter(title: "\(content)", startMs: start)], durationMs: durationMs)
        }
        try write("a", 100, 90_000, 120_000)
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Solaris", place(0, 100_000))
        try write("b", 200, 30_000, 60_000)
        try await importer.refresh(id)
        try await importer.acceptChanged(books()[0].id)
        try await importer.refresh(id)
        let book = try await book("Solaris")
        #expect(book.embeddedChapters == [ChapterStart(title: "b", place: place(0, 30_000))])
        #expect(book.listening.place == place(0, 60_000) && book.listening.furthest == place(0, 60_000))
        #expect(try await books()[0].furthestMs == 60_000)
        #expect(try await query("SELECT place_ms FROM history") == ["100000"])
    }

    @Test func anotherRecordingUnderTheOldNameBecomesANewBook() async throws {
        try mp3("Lalka/01.mp3", "a")
        let id = try await source()
        try await importer.refresh(id)
        try await listen("Lalka", place(0, 400))
        try mp3("Lalka/01.mp3", "x", frames: frames * 2)
        try await importer.refresh(id)
        try await importer.separateChanged(books()[0].id)
        try await importer.refresh(id)
        let found = try await books().sorted { $0.id < $1.id }
        #expect(found.map(\.problem) == [.gone, nil])
        #expect(found.map(\.placeMs) == [400, 0])
    }

    @Test func uncertainFilesWaitUntilTheUserDecides() async throws {
        try mp3("X/Lalka.mp3", "a")
        try mp3("X/Faraon.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        #expect(try await books().isEmpty)
        let undecided = try #require(try await importer.undecided().first)
        #expect(undecided.path == "X" && undecided.files == 2)
        try await importer.decide(undecided, .bookPerFile)
        try await importer.refresh(id)
        #expect(try await books().map(\.title) == ["Faraon", "Lalka"])
        #expect(try await importer.undecided().isEmpty)
    }

    @Test func skippedFilesStayOut() async throws {
        try mp3("X/Lalka.mp3", "a")
        try mp3("X/Faraon.mp3", "b")
        let id = try await source()
        try await importer.refresh(id)
        try await importer.decide(try #require(try await importer.undecided().first), .skip)
        try mp3("Y/01.mp3", "c")
        try await importer.refresh(id)
        #expect(try await books().map(\.title) == ["Y"])
        #expect(try await importer.undecided().isEmpty)
    }

    @Test func unreadableFileIsMarkedAndTheRestOfTheBookWorks() async throws {
        try mp3("Lalka/01.mp3", "a")
        try write("Lalka/02.mp3", Data("to nie jest dźwięk".utf8))
        let id = try await source()
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [.damaged])
        #expect(try await book("Lalka").durationsMs == [durationMs, nil])
        tags.known["02.mp3"] = FileInfo(durationMs: 5_000)
        try await importer.retryDamaged(books()[0].id)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
    }

    /// The header of an unfinished copy still says the full length.
    @Test func cutM4bIsDamagedAndNotPlayed() async throws {
        let whole = Data([0, 0, 0, 16]) + Data("ftypM4B ".utf8) + Data(count: 4) + Data([0, 0, 1, 0]) + Data("mdat".utf8) + Data(count: 248)
        try write("Solaris.m4b", whole.dropLast(100))
        tags.known["Solaris.m4b"] = FileInfo(durationMs: 120_000)
        let id = try await source()
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [.damaged])
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [false])
        #expect(try await books()[0].lengthMs == nil)
        try write("Solaris.m4b", whole)
        tags.known["Solaris.m4b"] = FileInfo(chapters: [FileChapter(title: "Przybysz", startMs: 0)], durationMs: 180_000)
        try await importer.refresh(id)
        #expect(try await books().map(\.problem) == [nil])
        #expect(try await library.files(books()[0].id).map(\.canPlay) == [true])
        #expect(try await book("Solaris").lengthMs == 180_000)
        #expect(try await book("Solaris").chapters.map(\.title) == ["Przybysz"])
    }

    /// Swift takes both forms as one name, and SQLite as two.
    @Test func nameInTwoUnicodeFormsDoesNotEndTheApp() async throws {
        try mp3("Książki/Lalka.mp3", "a")
        try mp3("Książki/Faraon.mp3", "b")
        let id = try await source()
        for path in ["Książki".decomposedStringWithCanonicalMapping, "Książki".precomposedStringWithCanonicalMapping] {
            try await importer.decide(Undecided(sourceId: id, sourceName: "", path: path, files: 2, folders: 1), .bookPerFile)
        }
        try await importer.refresh(id)
        #expect(try await books().count == 2)
    }

    @Test func tagsDescribeTheBookAndEmbeddedChaptersAreKept() async throws {
        try write("plik.m4b", Data("ftyp".utf8))
        tags.known["plik.m4b"] = FileInfo(
            tags: Tags(title: "Solaris", author: "Stanisław Lem", narrator: "Jan Nowak"),
            chapters: [FileChapter(title: "Przybysz", startMs: 0), FileChapter(title: nil, startMs: 60_000)], durationMs: 120_000)
        try await importer.refresh(source())
        let book = try await book("Solaris")
        #expect(book.author == "Stanisław Lem" && book.narrator == "Jan Nowak")
        #expect(book.chapters.map(\.title) == ["Przybysz", "Rozdział 2"])
        #expect(book.chapterStarts.map(\.offsetMs) == [0, 60_000])
        #expect(book.lengthMs == 120_000)
    }

    @Test func wholeStateOfListeningSurvivesARestart() async throws {
        for (index, content) in "abc".enumerated() { try mp3("Lalka/0\(index).mp3", content) }
        try await importer.refresh(source())
        let book = try await book("Lalka")
        let me = library.installation
        var next = book.listening
        next.move(to: place(1, 100), furthest: place(2, 50), interruption: place(1, 900), pausedAtMs: 5_000, by: me)
        next.setRate(125, by: me)
        next.finish(by: me, nowMs: 6_000)
        let entry = HistoryEntry(cycle: "1", place: place(2, 5), furthest: place(2, 50), atMs: Date.now.ms)
        try await library.save(book, next, [entry]).value
        #expect(try await self.book("Lalka").listening == next)
        let row = try await books()[0]
        #expect(row.placeMs == durationMs + 100 && row.furthestMs == 2 * durationMs + 50)
        #expect(row.isStarted && row.isFinished && row.ratePercent == 125)

        next.startCycle("drugi", by: me, nowMs: 7_000)
        try await library.save(book, next).value
        #expect(try await self.book("Lalka").listening == next)
        #expect(try await query("SELECT finished_at FROM cycle ORDER BY id") == ["6000", nil])
    }

    @Test func failedSaveLeavesNoTraceAndDoesNotStopTheNextOne() async throws {
        try mp3("Lalka/01.mp3", "a")
        try await importer.refresh(source())
        let gone = Book(id: 99, title: "", tracks: [Track(id: 1, path: "", durationMs: nil)], listening: Listening(pausedAtMs: 0))
        await #expect(throws: BookGone.self) { try await library.save(gone, gone.listening).value }
        #expect(try await query("SELECT id FROM cycle").count == 1)
        try await listen("Lalka", place(0, 900))
        #expect(try await book("Lalka").listening.place == place(0, 900))
    }

    @Test func settingsAndNewBooksUseTheChosenValues() async throws {
        var chosen = PlaybackSettings()
        (chosen.skipBackMs, chosen.skipForwardMs, chosen.defaultRatePercent, chosen.rewind.on) = (30_000, 60_000, 150, false)
        try await library.save(chosen)
        #expect(try await library.settings() == chosen)
        try mp3("Lalka/01.mp3", "a")
        try await importer.refresh(source())
        #expect(try await book("Lalka").listening.ratePercent == 150)
        let own = Revision([library.installation: 1])
        #expect(try await book("Lalka").listening.rateRevision == own)

        // From an app that did not count the default speed as a change yet.
        try await library.write { try $0.run("UPDATE listening SET rate_revision = '{}'") }
        library.closeNow()
        try await library.open()
        #expect(try await book("Lalka").listening.rateRevision == own)
    }
}
