import AVFoundation
import Domain
import Foundation
import Testing
@testable import Media

func temporaryFolder() throws -> URL {
    let folder = FileManager.default.temporaryDirectory.appending(path: "pg-\(UUID())", directoryHint: .isDirectory)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    return folder
}

func writeSilence(_ url: URL, seconds: Double) throws {
    let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 1)!
    let file = try AVAudioFile(
        forWriting: url,
        settings: [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 44_100, AVNumberOfChannelsKey: 1, AVLinearPCMBitDepthKey: 16])
    let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(44_100 * seconds))!
    buffer.frameLength = buffer.frameCapacity
    try file.write(from: buffer)
}

private func place(_ track: Int, _ offsetMs: Int64) -> TrackPosition { TrackPosition(track: track, offsetMs: offsetMs) }

@MainActor private final class Store: ListeningStore {
    let installation = "mac"
    var saves: [(book: Int64, listening: Listening, isPlaying: Bool)] = []
    var history: [HistoryEntry] = []

    func save(_ book: Book, _ listening: Listening, _ history: [HistoryEntry], isPlaying: Bool) {
        saves.append((book.id, listening, isPlaying))
        self.history += history
    }
}

/// Real AVFoundation with muted files. The clock stands still unless a test moves it.
@MainActor @Suite(.serialized) final class BookPlayerTests {
    private let folder: URL
    private let store = Store()
    private var nowMs: Int64 = 1_000_000
    private var player: BookPlayer!

    init() throws {
        folder = try temporaryFolder()
        player = BookPlayer(store: store, isMuted: true) { [unowned self] in nowMs }
    }

    deinit { try? FileManager.default.removeItem(at: folder) }

    /// The declared lengths can be longer than the files, so a big jump needs no big files.
    private func book(
        _ id: Int64 = 1, seconds: [Double], declaredMs: [Int64?]? = nil, chapters: [ChapterStart] = [], at start: TrackPosition = .start,
        pausedAtMs: Int64? = nil
    ) throws -> Book {
        let tracks = try seconds.enumerated().map { index, length in
            let url = folder.appending(path: "\(id)-\(index).wav")
            if !FileManager.default.fileExists(atPath: url.path) { try writeSilence(url, seconds: length) }
            return Track(id: id * 100 + Int64(index), path: url.lastPathComponent, durationMs: declaredMs.map { $0[index] } ?? Int64(length * 1000), url: url)
        }
        var listening = Listening(pausedAtMs: pausedAtMs ?? nowMs)
        listening.place = start
        listening.furthest = start
        return Book(id: id, title: "Lalka", tracks: tracks, embeddedChapters: chapters, listening: listening)
    }

    private func until(_ what: String, seconds: Double = 8, _ condition: () -> Bool) async throws {
        let end = Date.now.addingTimeInterval(seconds)
        while !condition() {
            guard Date.now < end else {
                Issue.record("Nie doczekano: \(what)")
                return
            }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    @Test func playsThroughTheFilesAndFinishesTheBook() async throws {
        player.open(try book(seconds: [1, 1, 1], at: place(0, 500)))
        #expect(!player.state.isPlaying)
        player.play()
        try await until("trzeci plik") { player.place.track == 2 }
        #expect(player.state.isPlaying)
        try await until("koniec") { !player.state.isPlaying }
        #expect(player.place == place(2, 1_000))
        #expect(player.state.listening?.furthest == place(2, 1_000))
        #expect(player.state.listening?.finishedAtMs == nowMs)
        #expect(store.saves.last?.listening == player.state.listening)
        player.play()
        #expect(!player.state.isPlaying)
    }

    @Test func placeFromTheOtherDeviceIsShownWithoutAChangeOfItsOwn() async throws {
        player.open(try book(seconds: [1, 5], at: place(0, 500)))
        var theirs = try #require(player.openListening)
        (theirs.place, theirs.furthest, theirs.ratePercent, theirs.revision) = (place(1, 1_000), place(1, 2_000), 125, Revision(["phone": 1]))
        player.take(theirs)
        player.saveNow()
        #expect(player.place == place(1, 1_000) && player.state.listening == theirs && !player.state.isPlaying)
        #expect(store.saves.isEmpty && store.history.isEmpty)
        player.play()
        try await until("dalsze słuchanie") { player.place.offsetMs > 2_500 }
        player.pause()
        #expect(store.saves.last?.listening.revision["phone"] == 1)
        #expect(store.saves.last.map { $0.listening.furthest > place(1, 2_400) } == true)
    }

    @Test func jointResultDoesNotInterruptAPlayingBook() async throws {
        player.open(try book(seconds: [5, 1]))
        player.play()
        try await until("odtwarzanie") { player.place.offsetMs > 500 }
        player.saveNow()
        var joint = try #require(player.openListening)
        (joint.furthest, joint.spent, joint.revision) = (place(1, 500), 9, Revision(["phone": 1, "mac": 9]))
        player.take(joint)
        #expect(player.state.isPlaying)
        try await until("dalsze odtwarzanie") { player.place.offsetMs > 1_500 }
        player.pause()
        #expect(store.saves.last?.listening.furthest == place(1, 500))
        #expect(store.saves.last?.listening.revision["mac"] == 10)
    }

    @Test func jointResultTakenBackLeavesNothingBehind() throws {
        player.open(try book(seconds: [5, 1], at: place(0, 500)))
        let before = try #require(player.openListening)
        var joint = before
        (joint.furthest, joint.revision) = (place(1, 500), Revision(["phone": 1]))
        player.take(joint)()
        player.saveNow()
        #expect(player.openListening == before)
    }

    @Test func undoReturnsToAPlaceAndLeavesTheCurrentOneInTheHistory() throws {
        player.open(try book(seconds: [1, 1], declaredMs: [600_000, 600_000], at: place(1, 300_000)))
        player.jump(to: place(0, 1_000))
        player.undo(try #require(store.history.first), finishedAtMs: nil, cycleFurthest: nil)
        #expect(player.place == place(1, 300_000))
        #expect(store.history.map(\.place) == [place(1, 300_000), place(0, 1_000)])
        #expect(store.saves.last?.listening.furthest == place(1, 300_000))
    }

    @Test func pauseKeepsThePlaceAndTheNextStartGoesOnFromIt() async throws {
        player.open(try book(seconds: [1, 5]))
        player.jump(to: place(1, 2_000))
        player.play()
        try await until("dźwięk") { player.place > place(1, 2_300) }
        player.pause()
        let stopped = player.place
        #expect(store.saves.last?.listening.place == stopped)
        try await Task.sleep(for: .milliseconds(200))
        #expect(player.place == stopped)
        player.play()
        try await until("dalszy dźwięk") { player.place > place(1, stopped.offsetMs + 200) }
        #expect(player.place < place(1, stopped.offsetMs + 2_000))
    }

    @Test func resumingGoesBackOnceAndRemembersWhereTheUserStopped() async throws {
        let chapters = [ChapterStart(title: "A", place: .start), ChapterStart(title: "B", place: place(0, 4_000))]
        // The chapter began in the previous file, so the rewind crosses the files and stops at its start.
        player.open(try book(seconds: [5, 5], chapters: chapters, at: place(1, 3_000), pausedAtMs: nowMs - 600_000))
        player.play()
        #expect(player.place == place(0, 4_000))
        #expect(player.state.listening?.interruption == place(1, 3_000))
        player.pause()
        nowMs += 600_000
        player.play()
        #expect(player.state.listening?.interruption == place(1, 3_000))
        #expect(player.place.track == 0)
        player.pause()
    }

    @Test func chosenPlaceIsNeverRewound() throws {
        player.open(try book(seconds: [5, 5], at: place(1, 3_000), pausedAtMs: 0))
        player.jump(to: place(1, 2_000))
        player.play()
        #expect(player.place == place(1, 2_000))
        player.pause()
    }

    @Test func skipsAndChaptersCrossTheFiles() throws {
        player.open(try book(seconds: [10, 10, 10], at: place(0, 9_000)))
        player.skip(byMs: 15_000)
        #expect(player.place == place(2, 4_000))
        player.previousChapter()
        #expect(player.place == place(1, 0))
        player.nextChapter()
        #expect(player.place == place(2, 0))
        #expect(player.state.chapter == 2)
        #expect(player.nextChapterStart == nil)
        player.skipBack()
        #expect(player.place == place(0, 5_000))
        #expect(!player.state.isPlaying)
    }

    @Test func onlyAMoveOfAMinuteGoesToTheHistory() throws {
        player.open(try book(seconds: [1, 1], declaredMs: [600_000, 600_000], at: place(0, 200_000)))
        player.jump(to: place(0, 259_999))
        #expect(store.history.isEmpty)
        player.jump(to: place(0, 100_000))
        #expect(store.history.map(\.place) == [place(0, 259_999)])
    }

    @Test func bigJumpWaitsForConfirmation() throws {
        player.open(try book(seconds: [1, 1], declaredMs: [600_000, 600_000]))
        player.jump(to: place(1, 0))
        #expect(player.state.needsConfirmation)
        #expect(player.state.listening?.furthest == .start)
        player.acceptProgress()
        #expect(!player.state.needsConfirmation)
        #expect(player.state.listening?.furthest == place(1, 0))
    }

    @Test func smallJumpsAddUpAfterAVisitToAnotherBook() throws {
        let first = try book(seconds: [1, 1], declaredMs: [600_000, 600_000])
        player.open(first)
        player.jump(to: place(0, 200_000))
        #expect(!player.state.needsConfirmation)
        var again = first
        again.listening = try #require(player.state.listening)
        player.open(try book(2, seconds: [1]))
        player.open(again)
        player.jump(to: place(0, 400_000))
        #expect(player.state.needsConfirmation)
    }

    @Test func endAfterABigJumpAsksInsteadOfFinishing() async throws {
        player.open(try book(seconds: [1, 1], declaredMs: [600_000, 1_000]))
        player.jump(to: place(1, 800))
        player.play()
        try await until("koniec") { !player.state.isPlaying }
        #expect(player.state.asksToFinish)
        #expect(player.state.listening?.finishedAtMs == nil)
        player.finish()
        #expect(!player.state.asksToFinish)
        #expect(player.state.listening?.finishedAtMs != nil)
    }

    @Test func jumpToTheVeryEndWhilePlayingEndsTheBook() async throws {
        player.open(try book(seconds: [2, 2]))
        player.play()
        try await until("dźwięk") { player.place > place(0, 100) }
        player.jump(to: place(1, 2_000))
        #expect(!player.state.isPlaying)
        #expect(player.state.listening?.finishedAtMs != nil)
    }

    @Test func startingOverOpensANewCycleAndKeepsTheOldPlace() throws {
        player.open(try book(seconds: [5], at: place(0, 3_000)))
        player.startOver()
        #expect(player.place == .start)
        #expect(player.state.listening?.cycle != firstCycle)
        #expect(player.state.listening?.furthest == .start)
        #expect(store.history.map(\.place) == [place(0, 3_000)])
    }

    @Test func missingFileStopsTheBookAndCanBeSkipped() async throws {
        let book = try book(seconds: [1, 1, 3])
        try FileManager.default.removeItem(at: folder.appending(path: "1-1.wav"))
        player.open(book)
        player.play()
        try await until("brakujący plik") { player.state.brokenTrack != nil }
        #expect(player.state.brokenTrack == 1)
        #expect(!player.state.isPlaying)
        #expect(player.place == place(1, 0))
        player.skipBrokenTrack()
        try await until("trzeci plik") { player.place > place(2, 100) }
        #expect(player.state.isPlaying && player.state.brokenTrack == nil)

        // The file is back, so the same button plays it.
        try writeSilence(folder.appending(path: "1-1.wav"), seconds: 1)
        player.jump(to: place(1, 0))
        try await until("odzyskany plik") { player.place > place(1, 100) && player.place.track == 1 }
        player.pause()
    }

    @Test func fileWithoutAccessIsReportedAtOnce() async throws {
        var book = try book(seconds: [1, 1])
        book.tracks[1].url = nil
        player.open(book)
        #expect(player.state.brokenTrack == nil)
        player.play()
        try await until("plik bez dostępu") { player.state.brokenTrack == 1 }
        #expect(!player.state.isPlaying)
        player.play()
        #expect(!player.state.isPlaying && player.state.brokenTrack == 1)
    }

    @Test func unpluggedDiskStopsTheBookAtItsPlace() async throws {
        player.open(try book(seconds: [5], at: place(0, 1_000)))
        player.play()
        try await until("dźwięk") { player.place > place(0, 1_200) }
        player.lose(volume: folder.appending(path: "inny dysk"))
        #expect(player.state.isPlaying)
        player.lose(volume: folder)
        #expect(!player.state.isPlaying && player.state.brokenTrack == 0)
        #expect(player.place > place(0, 1_200))
        let saved = try #require(store.saves.last).listening.place.offsetMs
        #expect(player.place.offsetMs - saved <= 100)
    }

    @Test func listeningIsSavedEveryFiveSecondsOfTheBook() async throws {
        player.open(try book(seconds: [30]))
        player.setRate(300)
        player.play()
        store.saves = []
        try await until("drugi zapis", seconds: 6) { store.saves.count >= 2 }
        let places = store.saves.map(\.listening.place.offsetMs)
        #expect(places[0] <= 5_500 && places[1] - places[0] <= 5_500, "\(places)")
        #expect(!store.saves.contains { !$0.isPlaying })
        player.pause()
    }

    @Test func fileAddedInFrontDoesNotMoveThePlace() async throws {
        let old = try book(seconds: [5, 5], at: place(1, 1_000))
        player.open(old)
        player.play()
        try await until("dźwięk") { player.place > place(1, 1_200) }
        let added = folder.appending(path: "nowy.wav")
        try writeSilence(added, seconds: 1)
        let new = Book(
            id: 1, title: "Lalka", tracks: [Track(id: 7, path: "nowy.wav", durationMs: 1_000, url: added)] + old.tracks, listening: old.listening)
        player.open(new)
        #expect(player.place.track == 2 && player.place.offsetMs >= 1_200)
        try await until("dalszy dźwięk") { player.place > place(2, 1_600) }
        player.pause()
    }

    @Test func lengthsLearnedLaterDoNotInterruptPlayback() async throws {
        let whole = try book(seconds: [2, 2, 2])
        player.open(try book(seconds: [2, 2, 2], declaredMs: [nil, nil, nil]))
        player.play()
        try await until("dźwięk") { player.place > place(0, 200) }
        #expect(player.durationsMs[0] == 2_000)
        player.open(whole)
        #expect(player.state.isPlaying && player.state.book?.lengthMs == 6_000)
        try await until("drugi plik") { player.place > place(1, 100) }
        player.pause()
    }

    /// The header of a cut MP3 can declare more than its frames hold.
    @Test func shorterLengthLearnedLaterEndsThePlayedFile() async throws {
        player.open(try book(seconds: [20, 20], declaredMs: [nil, nil]))
        player.play()
        try await until("dźwięk") { player.place > place(0, 200) }
        player.open(try book(seconds: [20, 20], declaredMs: [1_500, 1_500]))
        try await until("drugi plik") { player.place > place(1, 100) }
        #expect(player.state.isPlaying)
        try await until("koniec") { !player.state.isPlaying }
        #expect(player.state.listening?.furthest == place(1, 1_500) && player.state.listening?.finishedAtMs != nil)
    }

    @Test func shorterLengthLearnedInAPauseLimitsTheProgress() throws {
        player.open(try book(seconds: [20], declaredMs: [nil], at: place(0, 9_000)))
        player.open(try book(seconds: [20], declaredMs: [6_000]))
        #expect(player.place == place(0, 6_000) && player.state.listening?.furthest == place(0, 6_000))
        player.saveNow()
        #expect(store.saves.last.map { $0.listening.furthest == place(0, 6_000) } ?? true)
    }

    @Test func nextChapterInTheSameFileIsSavedAtOnce() async throws {
        let chapters = [ChapterStart(title: "A", place: .start), ChapterStart(title: "B", place: place(0, 1_000))]
        player.open(try book(seconds: [8], chapters: chapters))
        player.play()
        store.saves = []
        try await until("drugi rozdział") { player.state.chapter == 1 }
        #expect(store.saves.last.map { $0.listening.place >= place(0, 1_000) } == true)
        player.pause()
    }

    @Test func otherBookOpensPausedAtItsOwnPlace() async throws {
        player.open(try book(seconds: [5]))
        player.play()
        try await until("dźwięk") { player.place > place(0, 200) }
        player.open(try book(2, seconds: [5], at: place(0, 3_000)))
        #expect(!player.state.isPlaying)
        #expect(player.place == place(0, 3_000))
        let last = try #require(store.saves.last { $0.book == 1 })
        #expect(last.listening.place > place(0, 200))
        try await Task.sleep(for: .milliseconds(300))
        #expect(player.place == place(0, 3_000))
    }
}

@MainActor private final class FakeOutputs: AudioOutputs {
    var devices: [AudioDeviceID] = [1, 2]
    var standard: AudioDeviceID = 2
    var headphones: Set<AudioDeviceID> = []
    var changed: [@MainActor () -> Void] = []

    func hasHeadphones(_ device: AudioDeviceID) -> Bool { headphones.contains(device) }
    func observe(_ changed: @escaping @MainActor () -> Void) { self.changed.append(changed) }
    func observe(_ device: AudioDeviceID, _ changed: @escaping @MainActor () -> Void) { self.changed.append(changed) }
    func change(_ edit: (FakeOutputs) -> Void) {
        edit(self)
        for listener in changed { listener() }
    }
}

@MainActor struct OutputWatchTests {
    private let outputs = FakeOutputs()

    private func losses(_ edit: (FakeOutputs) -> Void) async throws -> Int {
        var count = 0
        let watch = OutputWatch(system: outputs, patience: .milliseconds(50)) { count += 1 }
        watch.start()
        edit(outputs)
        try await Task.sleep(for: .milliseconds(150))
        return withExtendedLifetime(watch) { count }
    }

    @Test func chosenOutputIsNotALoss() async throws { #expect(try await losses { $0.change { $0.standard = 1 } } == 0) }

    @Test func removedOutputIsALoss() async throws {
        let count = try await losses { outputs in
            outputs.change { $0.devices = [1] }
            outputs.change { $0.standard = 1 }
        }
        #expect(count >= 1)
    }

    @Test func outputChangedJustBeforeTheRemovalIsALoss() async throws {
        let count = try await losses { outputs in
            outputs.change { $0.standard = 1 }
            outputs.change { $0.devices = [1] }
        }
        #expect(count >= 1)
    }

    @Test func headphonesPulledFromASharedOutputAreALoss() async throws {
        outputs.headphones = [2]
        #expect(try await losses { $0.change { $0.headphones = [] } } >= 1)
    }

    @Test func headphonesPutInAreNotALoss() async throws { #expect(try await losses { $0.change { $0.headphones = [2] } } == 0) }
}
