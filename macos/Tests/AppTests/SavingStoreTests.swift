import Domain
@testable import Library
import Testing
@testable import App

private func place(_ track: Int, _ offsetMs: Int64) -> TrackPosition { TrackPosition(track: track, offsetMs: offsetMs) }

@MainActor private final class Disk {
    struct Full: Error {}
    struct Save {
        let book: Book
        let listening: Listening
        let history: [HistoryEntry]
        let isPlaying: Bool
    }

    var failure: (any Error)?
    /// Saves wait until released, in the order they began.
    var isSlow = false
    var saves: [Save] = []
    private(set) var waiting: [CheckedContinuation<Void, Never>] = []
    private(set) var ended = 0

    func save(_ book: Book, _ listening: Listening, _ history: [HistoryEntry], _ isPlaying: Bool) -> Task<Void, any Error> {
        saves.append(Save(book: book, listening: listening, history: history, isPlaying: isPlaying))
        let (failure, isSlow) = (failure, isSlow)
        return Task {
            if isSlow { await withCheckedContinuation { waiting.append($0) } }
            ended += 1
            if let failure { throw failure }
        }
    }

    func release() {
        isSlow = false
        for save in waiting { save.resume() }
        waiting = []
    }
}

@MainActor struct SavingStoreTests {
    private let disk = Disk()
    private let store: SavingStore
    private let book = Book(
        id: 1, title: "Lalka", tracks: [Track(id: 1, path: "1", durationMs: 9_000), Track(id: 2, path: "2", durationMs: 9_000)],
        listening: Listening(pausedAtMs: 0))

    init() {
        let disk = disk
        store = SavingStore(retryAfter: .milliseconds(50), installation: { "mac" }) { disk.save($0, $1, $2, $3) }
    }

    private func listening(_ place: TrackPosition) -> Listening {
        var listening = Listening(pausedAtMs: 0)
        listening.place = place
        return listening
    }

    private func until(_ condition: () -> Bool) async throws {
        for _ in 0..<200 where !condition() { try await Task.sleep(for: .milliseconds(10)) }
        #expect(condition())
    }

    @Test func refusedSaveIsShownAndRepeatedWithTheNewestPlace() async throws {
        disk.failure = Disk.Full()
        let entry = HistoryEntry(cycle: "1", place: place(0, 5), furthest: place(0, 5), atMs: 1)
        store.save(book, listening(place(0, 100)), [entry], isPlaying: true)
        try await until { store.isNotSaved }
        store.save(book, listening(place(0, 200)), [], isPlaying: false)
        #expect(store.withUnsaved(book).listening.place == place(0, 200))
        try await until { disk.saves.count >= 3 }
        disk.failure = nil
        try await until { !store.isNotSaved }
        let last = try #require(disk.saves.last)
        #expect(last.listening.place == place(0, 200) && last.history == [entry] && last.isPlaying)
        #expect(store.withUnsaved(book).listening.place == .start)
    }

    @Test func laterSuccessDoesNotLoseTheHistoryOfARefusedSave() async throws {
        disk.failure = Disk.Full()
        let entry = HistoryEntry(cycle: "1", place: place(1, 5), furthest: place(1, 5), atMs: 1)
        disk.isSlow = true
        store.save(book, listening(place(0, 100)), [entry], isPlaying: false)
        disk.failure = nil
        disk.isSlow = false
        store.save(book, listening(place(0, 200)), [], isPlaying: false)
        // The refusal is the last to arrive.
        try await until { disk.ended == 1 && disk.waiting.count == 1 }
        disk.release()
        try await until { disk.saves.contains { $0.history == [entry] && $0.listening.place == place(0, 200) } }
        try await until { !store.isNotSaved }
    }

    @Test func successDoesNotHideARepetitionThatIsRefusedAfterIt() async throws {
        disk.failure = Disk.Full()
        let entry = HistoryEntry(cycle: "1", place: place(1, 5), furthest: place(1, 5), atMs: 1)
        store.save(book, listening(place(0, 100)), [entry], isPlaying: false)
        (disk.failure, disk.isSlow) = (nil, true)
        store.save(book, listening(place(0, 200)), [], isPlaying: false)
        try await until { store.isNotSaved }
        disk.failure = Disk.Full()
        store.retryNow()
        #expect(disk.saves.map(\.history.count) == [1, 0, 1])
        disk.failure = nil
        try await until { disk.waiting.count == 2 }
        disk.release()
        try await until { disk.saves.count == 4 }
        #expect(disk.saves.last?.history == [entry])
        try await until { !store.isNotSaved }
    }

    @Test func historyFollowsItsFileWhenTheOrderChanges() async throws {
        disk.failure = Disk.Full()
        store.save(book, listening(place(1, 100)), [HistoryEntry(cycle: "1", place: place(1, 5), furthest: place(1, 5), atMs: 1)], isPlaying: false)
        try await until { store.isNotSaved }
        disk.failure = nil
        var reordered = book
        reordered.tracks.reverse()
        #expect(store.withUnsaved(reordered).listening.place == place(0, 100))
        store.save(reordered, listening(place(0, 300)), [], isPlaying: false)
        #expect(disk.saves.last?.history.map(\.place) == [place(0, 5)])
    }

    @Test func nothingReachesTheLibraryThatHasTakenOver() async throws {
        disk.failure = Disk.Full()
        store.save(book, listening(place(0, 100)), [], isPlaying: false)
        try await until { store.isNotSaved }
        disk.isSlow = true
        store.save(book, listening(place(0, 200)), [], isPlaying: false)
        store.clear()
        let count = disk.saves.count
        disk.release()
        try await Task.sleep(for: .milliseconds(150))
        #expect(disk.saves.count == count && !store.isNotSaved)
        #expect(store.withUnsaved(book).listening.place == .start)
    }

    @Test func bookThatIsGoneIsNotRepeated() async throws {
        disk.failure = BookGone()
        store.save(book, listening(place(0, 100)), [], isPlaying: false)
        try await Task.sleep(for: .milliseconds(150))
        #expect(disk.saves.count == 1 && !store.isNotSaved)
    }
}
