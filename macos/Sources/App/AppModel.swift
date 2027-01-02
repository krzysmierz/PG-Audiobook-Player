import AppKit
import Domain
import Foundation
import Library
import Link
import Media
import Observation
import os

struct ImportProgress: Equatable {
    var done, total: Int
    var isRunning: Bool
}

/// Everything the lists show.
struct Shelf: Equatable {
    var books: [LibraryBook] = []
    var sources: [Source] = []
    var undecided: [Undecided] = []

    var problems: Int { undecided.count + books.count { $0.problem != nil } }
}

/// Connects the library with the player and the window. Lives as long as the app.
@MainActor @Observable final class AppModel {
    enum Startup {
        case opening, ready
        case blocked(DatabaseProblem, [Backup])
    }

    private(set) var startup = Startup.opening
    private(set) var shelf = Shelf()
    private(set) var settings = PlaybackSettings()
    private(set) var importing: ImportProgress?
    /// An operation asked for by the user has failed.
    var message: String?
    /// Nobody looks at the lists in a hidden window, where only the player works.
    var isVisible = false { didSet { if isVisible, !oldValue { Task { await showListening() } } } }

    let player: BookPlayer
    let store: SavingStore
    let local = LocalSettings()
    let phone: PhoneLink

    @ObservationIgnored private let library: Library
    @ObservationIgnored private let importer: Importer
    @ObservationIgnored private let shared: SharedLibrary
    /// Raised when the phone has changed the listening of a book outside the player.
    @ObservationIgnored private var changesByPhone = 0
    @ObservationIgnored private var opening: Task<Void, Never>?
    /// The running import and those that wait for it.
    @ObservationIgnored private var imports: [UUID: Task<Void, Never>] = [:]
    @ObservationIgnored private var lastImport: Task<Void, Never>?
    /// Raised by every request for a book, so a slow one cannot replace the next.
    @ObservationIgnored private var requests = 0
    /// Where the files of the book in the player were found.
    @ObservationIgnored private var openFiles: [BookFile] = []
    @ObservationIgnored private let covers = NSCache<NSString, NSImage>()

    init(folder: URL, port: UInt16, migrations: Migrations) {
        let library = Library(Database(folder: folder.appending(path: "biblioteka"), migrations: migrations))
        self.library = library
        shared = SharedLibrary(library)
        importer = Importer(library, tags: MediaTagReader(), unnamedChapter: { tr("chapter_number", $0) })
        store = SavingStore(installation: { library.installation }) { library.save($0, $1, $2, isPlaying: $3) }
        player = BookPlayer(store: store)
        let books = BookSync(library: library, shared: shared, player: player, isNotSaved: { [store] in store.isNotSaved })
        phone = PhoneLink(folder: folder, port: port, books: books)
        player.onChange = { [phone] in phone.sync.playerChanged($0) }
        books.onChanged = { [weak self] in self?.followPhone($0) }
    }

    func start() {
        open { try await self.library.open() }
        Task {
            for await _ in library.changes {
                try? await Task.sleep(for: .milliseconds(300))
                if isReady { await showChanges() }
            }
        }
        Task {
            for await _ in library.saves {
                try? await Task.sleep(for: .milliseconds(300))
                if isVisible { await showListening() }
            }
        }
        Task { for await _ in library.sharedChanges { phone.sync.libraryChanged() } }
        Task { for await merged in importer.merged { await attempt("merged book") { try await self.follow(merged) } } }
        Task {
            while true {
                try? await Task.sleep(for: .seconds(3600))
                await backUpDaily()
            }
        }
    }

    /// The last place must be on disk before the app ends.
    func end() {
        player.pause()
        player.saveNow()
        store.retryNow()
        library.closeNow()
    }

    private var isReady: Bool { if case .ready = startup { true } else { false } }

    private func open(_ open: @escaping () async throws -> Void) {
        guard opening == nil else { return }
        startup = .opening
        opening = Task {
            defer { opening = nil }
            do {
                try await open()
            } catch {
                Logger.app.error("The library cannot be opened: \(error)")
                guard await library.isOpen() else {
                    startup = .blocked(error as? DatabaseProblem ?? .unavailable(error), await library.backups())
                    return
                }
                message = tr("restore_failed")
            }
            await attempt("settings") { self.use(try await self.library.settings()) }
            await showChanges()
            startup = .ready
            phone.start()
            if let last = local.lastBook { await self.open(last) }
            startImport()
            await backUpDaily()
        }
    }

    func retryOpening() { open { try await self.library.open() } }
    func restore(_ backup: Backup) { replaceLibrary { try await self.library.restore(backup) } }
    func startEmpty() { replaceLibrary { try await self.library.startEmpty() } }

    private func replaceLibrary(_ replace: @escaping () async throws -> Void) {
        guard opening == nil else { return }
        requests += 1
        // The phone has to hear the numbers of the other library.
        phone.stop()
        player.close()
        store.clear()
        open {
            await self.cancelImport()
            try await replace()
        }
    }

    /// A book that is not in the player has another listening now. It can have been opened in the meantime.
    private func followPhone(_ book: Int64) {
        changesByPhone += 1
        if player.state.book?.id == book { Task { await attempt("change by the phone") { try await self.reopen(book) } } }
    }

    /// Once a day, whenever the app happens to work.
    private func backUpDaily() async {
        if isReady { await attempt("daily copy") { try await self.library.backUpDaily() } }
    }

    func backups() async -> [Backup] { await library.backups() }
    func backUp() async -> Bool { await attempt("copy") { try await self.library.backUp() } }

    // MARK: Lists

    private func showListening() async {
        guard isReady else { return }
        await attempt("lists") {
            let books = try await self.library.books()
            if books != self.shelf.books { self.shelf.books = books }
        }
    }

    private func showChanges() async {
        await attempt("lists") {
            let (books, sources, undecided) = try await (self.library.books(), self.importer.sources(), self.importer.undecided())
            let shelf = Shelf(books: books, sources: sources, undecided: undecided)
            if shelf != self.shelf { self.shelf = shelf }
            // The phone can have changed them.
            let settings = try await self.library.settings()
            if settings != self.settings { self.use(settings) }
            try await self.closeRemovedBook()
            try await self.refreshOpenBook()
        }
    }

    private func closeRemovedBook() async throws {
        guard let open = player.state.book?.id, try await library.book(open) == nil else { return }
        // A merged copy takes its place a moment later.
        guard await !library.isJoined(open), player.state.book?.id == open else { return }
        player.close()
        local.lastBook = nil
    }

    /// An import can learn lengths and chapters of the book being played, or find out that its files moved, changed or are gone.
    private func refreshOpenBook() async throws {
        guard let open = player.state.book else { return }
        let files = try await library.files(open.id)
        guard let found = try await library.book(open.id) else { return }
        let isSame = found.tracks == open.tracks.map { Track(id: $0.id, path: $0.path, durationMs: $0.durationMs) }
            && found.embeddedChapters == open.embeddedChapters && files == openFiles
        let unopened = open.tracks.filter { $0.url == nil }.map(\.id)
        // After an error the same path can lead to another file.
        if isSame, !files.contains(where: { unopened.contains($0.trackId) }), player.state.brokenTrack == nil { return }
        guard let loaded = try await load(open.id), player.state.book?.id == open.id else { return }
        openFiles = loaded.files
        if loaded.book.tracks != open.tracks || !isSame { player.open(loaded.book) }
    }

    private func follow(_ merged: Merged) async throws {
        if local.lastBook == merged.from { local.lastBook = merged.into }
        store.retryNow()
        let open = player.state.book?.id
        // The place could have come from the other copy. While this one plays, its own is the newer one.
        if open == merged.from || open == merged.into && !player.state.isPlaying { try await reopen(merged.into) }
    }

    /// Drops what the player knows, because the library knows better.
    private func reopen(_ id: Int64) async throws {
        let open = player.state.book?.id
        guard var loaded = try await load(id) else { return }
        var seen: Listening?
        repeat {
            guard player.state.book?.id == open else { return }
            // Saves of a merged book reach the other one, so what the user has done meanwhile is read from there.
            if open != id { player.saveNow() }
            seen = player.state.listening
            guard let newest = try await describe(id), let listening = newest.listening.moved(from: newest.tracks, to: loaded.book.tracks) else {
                return
            }
            loaded.book.listening = listening
        } while player.state.listening != seen
        let wasPlaying = player.state.isPlaying
        player.close()
        openFiles = loaded.files
        player.open(loaded.book)
        if wasPlaying { player.play() }
    }

    /// Scaled to `side` pixels, because the lists show many of them.
    func cover(_ hash: String, side: Int) async -> NSImage? {
        let key = "\(hash)-\(side)" as NSString
        if let known = covers.object(forKey: key) { return known }
        guard let jpeg = try? await library.cover(hash), let image = await scaled(jpeg, side: side) else { return nil }
        covers.setObject(image, forKey: key)
        return image
    }

    func source(of book: Int64) async -> Source? {
        let id = try? await library.sourceOf(book)
        return shelf.sources.first { $0.id == id }
    }

    func files(_ book: Int64) async -> [TrackFile] { (try? await library.trackFiles(book)) ?? [] }

    // MARK: Books

    /// Without looking for its files.
    func describe(_ id: Int64) async throws -> Book? { try await library.book(id).map(store.withUnsaved) }

    private func load(_ id: Int64) async throws -> (book: Book, files: [BookFile])? {
        let files = try await library.files(id)
        let urls = await present(files)
        // Read last, so that it has the newest place.
        guard var book = try await describe(id) else { return nil }
        for index in book.tracks.indices { book.tracks[index].url = urls[book.tracks[index].id] }
        return (book, files)
    }

    /// Puts the book in the player without starting it. `false` when it is gone or the user has chosen another one since.
    @discardableResult
    func open(_ id: Int64) async -> Bool {
        requests += 1
        let request = requests
        if player.state.book?.id == id { return true }
        var loaded: (book: Book, files: [BookFile])
        var seen: Int
        repeat {
            seen = changesByPhone
            guard let found = try? await load(id), request == requests else { return false }
            loaded = found
        } while seen != changesByPhone
        openFiles = loaded.files
        player.open(loaded.book)
        local.lastBook = id
        return true
    }

    /// For every play button, also on the keyboard.
    func play() {
        player.play()
        if player.state.isPlaying, let id = player.state.book?.id, shelf.books.contains(where: { $0.id == id && $0.isShelved }) {
            setShelved(id, false)
        }
    }

    /// Changes a book that does not have to be open.
    func change(_ id: Int64, _ edit: @escaping @Sendable (inout Listening, String) -> Void) {
        editing("change") {
            let installation = self.library.installation
            if self.store.isUnsaved(id) {
                guard let book = try await self.describe(id) else { return }
                var listening = book.listening
                edit(&listening, installation)
                self.store.save(book, listening, [], isPlaying: false)
            } else {
                try await self.library.change(id) { edit(&$0, installation) }
            }
            if let uid = try await self.shared.uid(of: id) { self.phone.sync.bookChanged(uid) }
            await self.showChanges()
        }
    }

    func history(_ book: Int64) async -> [PastPlace] { (try? await library.history(book)) ?? [] }

    /// **Cofnij** to a place from the history, in the book that is open in the player.
    func undo(_ past: PastPlace) {
        player.undo(past.entry, finishedAtMs: past.finishedAtMs, cycleFurthest: past.cycleFurthest)
        editing("undo") { try await self.library.markUndone(past.id) }
    }

    func setLinked(_ id: Int64, _ uid: String?) { editing("link") { try await self.library.setLinked(id, uid) } }

    /// **Usuń dane książki**, on both devices.
    func removeBook(_ id: Int64) { editing("removal") { if try await !self.shared.remove(id, isPaired: self.phone.isPaired) { self.message = tr("remove_refused") } } }

    func setShelved(_ id: Int64, _ isShelved: Bool) { editing("shelving") { try await self.library.setShelved(id, isShelved) } }

    func save(_ settings: PlaybackSettings) {
        use(settings)
        editing("settings") { try await self.library.save(settings) }
    }

    private func use(_ settings: PlaybackSettings) {
        self.settings = settings
        player.settings = settings
    }

    /// A change asked for by the user, who must learn when the disk refuses it.
    private func editing(_ what: String, _ block: @escaping () async throws -> Void) {
        Task { if !(await attempt(what, block)) { message = tr("change_failed") } }
    }

    /// A refused write must not end the app. The place itself is repeated by `SavingStore`.
    @discardableResult
    private func attempt(_ what: String, _ block: () async throws -> Void) async -> Bool {
        do {
            try await block()
            return true
        } catch {
            Logger.app.error("Failed: \(what): \(error)")
            return false
        }
    }

    // MARK: Import

    func add(_ kind: Source.Kind, _ folder: URL) { importing("new folder") { try await self.importer.addSource(kind, folder) } }
    func move(_ source: Int64, to folder: URL) { importing("moved folder") { try await self.importer.moveSource(source, to: folder) } }

    func remove(_ source: Source) {
        editing("removed folder") {
            let wasImporting = !self.imports.isEmpty
            await self.cancelImport()
            try await self.importer.removeSource(source.id)
            self.importing = nil
            // The other folders must not stay cancelled.
            if wasImporting { self.startImport(isManual: true) }
        }
    }

    func decide(_ undecided: Undecided, _ rule: SplitRule) { importing("split") { try await self.importer.decide(undecided, rule) } }
    func acceptChanged(_ book: Int64) { importing("changed files") { try await self.importer.acceptChanged(book) } }
    func separateChanged(_ book: Int64) { importing("changed files") { try await self.importer.separateChanged(book) } }
    func retryDamaged(_ book: Int64) { importing("damaged files") { try await self.importer.retryDamaged(book) } }

    /// Changes what the next import does and starts it.
    private func importing(_ what: String, _ block: @escaping () async throws -> Void) {
        editing(what) {
            try await block()
            self.startImport(isManual: true)
        }
    }

    /// Looks for changes in all folders. After the user has cancelled one, only a manual request goes on with it. A running
    /// import is enough for the other requests, unless they bring news that it can have missed.
    func startImport(isManual: Bool = false, hasNews: Bool = false) {
        guard isReady, isManual || hasNews || imports.isEmpty else { return }
        let (id, previous) = (UUID(), lastImport)
        // Below the priority of playing.
        let task = Task(priority: .utility) {
            await previous?.value
            if !Task.isCancelled { await runImport(isManual: isManual) }
            imports[id] = nil
        }
        imports[id] = task
        lastImport = task
    }

    /// A disk with books has come or gone.
    func refresh(volume: URL) {
        if shelf.sources.contains(where: { URL(filePath: $0.location).isInside(volume) }) { startImport(hasNews: true) }
    }

    private func runImport(isManual: Bool) async {
        do {
            for source in try await importer.sources() where isManual || source.state != .cancelled {
                try await importer.refresh(source.id) { done, total in
                    self.importing = total == 0 ? nil : ImportProgress(done: done, total: total, isRunning: true)
                }
            }
            importing = nil
        } catch {
            if !(error is CancellationError) { Logger.app.error("The import stopped: \(error)") }
            importing?.isRunning = false
        }
    }

    func cancelImport() async {
        let running = Array(imports.values)
        for task in running { task.cancel() }
        for task in running { await task.value }
    }

    func dismissImport() { importing = nil }
}

@concurrent private func present(_ files: [BookFile]) async -> [Int64: URL] {
    Dictionary(files.filter(\.canPlay).map { ($0.trackId, $0.url) }, uniquingKeysWith: { first, _ in first })
}

@concurrent private func scaled(_ jpeg: Data, side: Int) async -> NSImage? {
    let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: side]
    guard let source = CGImageSourceCreateWithData(jpeg as CFData, nil),
        let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    else { return nil }
    return NSImage(cgImage: image, size: .zero)
}
