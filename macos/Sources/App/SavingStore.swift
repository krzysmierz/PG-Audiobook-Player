import Domain
import Library
import Media
import Observation
import os

/// `Library.save`, which ends the saves in the order they began.
typealias SaveListening = (Book, Listening, [HistoryEntry], Bool) -> Task<Void, any Error>

/// Repeats refused saves until they succeed, also for a book that is no longer open.
@MainActor @Observable final class SavingStore: ListeningStore {
    /// The newest state of a book that is not known to be on disk.
    private final class Unsaved {
        var book: Book
        var listening: Listening
        var isPlaying = false
        /// Of the last write, also a repeated one. Only its success proves that nothing is left to save.
        var number = 0
        var isRefused = false
        /// From refused saves, with the book whose files it points to.
        var history: [(book: Book, entry: HistoryEntry)] = []

        init(_ book: Book, _ listening: Listening) {
            self.book = book
            self.listening = listening
        }
    }

    /// The place lives only in memory.
    private(set) var isNotSaved = false
    @ObservationIgnored private let saveToDisk: SaveListening
    @ObservationIgnored private let ownInstallation: () -> String
    @ObservationIgnored private let retryAfter: Duration
    @ObservationIgnored private var unsaved: [Int64: Unsaved] = [:]
    @ObservationIgnored private var retry: Task<Void, Never>?
    @ObservationIgnored private var lastOutcome: Task<Void, Never>?
    /// Raised when another library takes over, so that nothing meant for the previous one is repeated.
    @ObservationIgnored private var generation = 0

    init(retryAfter: Duration = .seconds(5), installation: @escaping () -> String, saveToDisk: @escaping SaveListening) {
        self.retryAfter = retryAfter
        self.saveToDisk = saveToDisk
        ownInstallation = installation
    }

    var installation: String { ownInstallation() }

    func save(_ book: Book, _ listening: Listening, _ history: [HistoryEntry], isPlaying: Bool) {
        let state = unsaved[book.id] ?? Unsaved(book, listening)
        unsaved[book.id] = state
        state.book = book
        state.listening = listening
        // Until it is on disk, a pause must not hide that the user has listened.
        state.isPlaying = state.isPlaying || isPlaying
        write(state, history)
    }

    /// The book as the user left it, even when the disk still has an older place.
    func withUnsaved(_ book: Book) -> Book {
        guard let state = unsaved[book.id], let listening = state.listening.moved(from: state.book.tracks, to: book.tracks) else { return book }
        var book = book
        book.listening = listening
        return book
    }

    /// Also while the save is still on its way.
    func isUnsaved(_ book: Int64) -> Bool { unsaved[book] != nil }

    func retryNow() {
        retry?.cancel()
        retry = nil
        for state in unsaved.values where state.isRefused { write(state, []) }
    }

    func clear() {
        generation += 1
        retry?.cancel()
        retry = nil
        unsaved = [:]
        isNotSaved = false
    }

    private func write(_ state: Unsaved, _ history: [HistoryEntry]) {
        state.number += 1
        let (book, number, started) = (state.book, state.number, generation)
        let whole = state.history.compactMap { $0.entry.moved(from: $0.book.tracks, to: book.tracks) } + history
        state.history = []
        // Queued before this returns, so the last pause is saved even when the app ends soon.
        let saving = saveToDisk(book, state.listening, whole, state.isPlaying)
        // Tasks may resume in any order, and a success handled before an older refusal would lose its history.
        lastOutcome = Task { [lastOutcome] in
            await lastOutcome?.value
            let result = await saving.result
            guard started == generation else { return }
            switch result {
            case .success:
                state.isRefused = !state.history.isEmpty
                if !state.isRefused, state.number == number { unsaved[book.id] = nil }
            case .failure(is BookGone):
                unsaved[book.id] = nil
            case .failure(let error):
                Logger.app.error("The place was not saved: \(error)")
                state.isRefused = true
                state.history += whole.map { (book, $0) }
                repeatLater()
            }
            isNotSaved = unsaved.values.contains(where: \.isRefused)
        }
    }

    private func repeatLater() {
        guard retry == nil else { return }
        retry = Task {
            try? await Task.sleep(for: retryAfter)
            if !Task.isCancelled { retryNow() }
        }
    }
}

extension Logger {
    static let app = Logger(subsystem: "pg.audiobook.player", category: "app")
}
