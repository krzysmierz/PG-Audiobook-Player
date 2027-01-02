import AppKit
import Domain
import Library
import Link
import Media
import Observation

private let askBeforeMs: Int64 = 5 * 60_000

/// Where the user is and what the buttons do.
@MainActor @Observable final class Navigation {
    enum Page: Hashable {
        case player, settings
        case library(LibraryView)
    }

    enum Dialog: Equatable {
        case details(Int64), files(Int64)
        case startOver(LibraryBook), changed(LibraryBook)
        case jump(TrackPosition)
        case accept, speed, defaultSpeed, rewind, add, sources, backups, storage
        case source(Int64), removeSource(Source)
        case split(Undecided)
        case restore(Backup)
        case history(Int64), removeBook(LibraryBook)
        case devices, pair, unpair
        // Questions about the phone, which come up by themselves too.
        case conflict(MacSync.Question), syncActive
        // Questions of the player, which come up by themselves.
        case lostBook(Int64), changedBook(LibraryBook), brokenFile(Int64, Int), finished(TrackPosition)
    }

    var page: Page {
        didSet { if case .library(let view) = page { model.local.view = view } }
    }
    private var chosen: Dialog?
    private var dismissed: Dialog?
    /// Conflicts that the user wants to decide later.
    private var postponed: Set<String> = []
    let model: AppModel
    var player: BookPlayer { model.player }

    init(_ model: AppModel) {
        self.model = model
        page = model.local.lastBook == nil ? .library(model.local.view ?? .all) : .player
    }

    /// The one that the user has opened goes before the questions of the player. A question about the phone goes before its
    /// own dialog, where it was asked.
    var dialog: Dialog? {
        get {
            let sync = model.phone.sync
            if sync.needsConfirmation { return .syncActive }
            if chosen == .devices, let conflict { return conflict }
            return chosen ?? question
        }
        set {
            if newValue == .devices { postponed = [] }
            if newValue == nil {
                switch dialog {
                case .syncActive: return model.phone.sync.cancel()
                case .conflict(let question): postponed.insert(question.id)
                case let shown where chosen == nil: dismissed = shown
                default: break
                }
            }
            chosen = newValue
        }
    }

    /// Closes the question and opens another dialog.
    func answer(with next: Dialog) {
        dismissed = question
        chosen = next
    }

    private var question: Dialog? {
        if let asked = playerQuestion, asked != dismissed { return asked }
        return conflict
    }

    private var conflict: Dialog? { model.phone.sync.questions.first { !postponed.contains($0.id) }.map(Dialog.conflict) }

    private var playerQuestion: Dialog? {
        let state = player.state
        guard let book = state.book else { return nil }
        if let broken = state.brokenTrack {
            let row = model.shelf.books.first { $0.id == book.id }
            return switch row?.problem {
            case .gone: .lostBook(book.id)
            case .changed: row.map(Dialog.changedBook)
            default: .brokenFile(book.id, broken)
            }
        }
        return state.asksToFinish ? (state.listening?.place).map(Dialog.finished) : nil
    }

    // MARK: Listening

    func openBook(_ id: Int64) {
        dialog = nil
        Task { if await model.open(id) { page = .player } }
    }

    /// What cannot be kept only in memory has to wait until the disk takes writes again.
    func writing(_ action: () -> Void) { if model.store.isNotSaved { dialog = .storage } else { action() } }

    /// The button in a row of the list.
    func listen(_ book: LibraryBook) {
        if player.state.book?.id == book.id { return togglePlay() }
        if book.isFinished { return dialog = .startOver(book) }
        Task { if await model.open(book.id) { model.play() } }
    }

    /// The button of the open book.
    func togglePlay() {
        if player.state.isPlaying { return player.pause() }
        let id = player.state.book?.id
        if player.state.listening?.finishedAtMs != nil, let row = model.shelf.books.first(where: { $0.id == id }) {
            dialog = .startOver(row)
        } else {
            dismissed = nil
            model.play()
        }
    }

    func startOver(_ book: Int64) {
        writing {
            dialog = nil
            Task {
                // Another book could be open, and it must keep its progress.
                guard await model.open(book) else { return }
                player.startOver()
                page = .player
                model.play()
            }
        }
    }

    /// A far place picked with one click can be a mistake.
    func jump(to place: TrackPosition) {
        if let distance = distanceMs(player.place, place, player.durationsMs), abs(distance) <= askBeforeMs {
            jumpNow(to: place)
        } else {
            dialog = .jump(place)
        }
    }

    func jumpNow(to place: TrackPosition) {
        dialog = nil
        player.jump(to: place)
    }

    func setFinished(_ book: Int64, _ isFinished: Bool) {
        writing {
            if player.state.book?.id == book {
                if isFinished { player.finish() } else { player.unfinish() }
            } else {
                model.change(book) { if isFinished { $0.finish(by: $1, nowMs: Date.now.ms) } else { $0.unfinish(by: $1) } }
            }
            dialog = nil
        }
    }

    func setShelved(_ book: Int64, _ isShelved: Bool) {
        writing {
            if isShelved, player.state.book?.id == book { player.pause() }
            model.setShelved(book, isShelved)
            dialog = nil
        }
    }

    func undo(_ book: Int64, _ past: PastPlace) {
        writing {
            dialog = nil
            Task {
                guard await model.open(book) else { return }
                model.undo(past)
                page = .player
            }
        }
    }

    // MARK: Folders

    func add(_ kind: Source.Kind) {
        writing {
            dialog = nil
            pickFolder(tr(kind == .library ? "add_library_text" : "add_book_text")) { self.model.add(kind, $0) }
        }
    }

    func move(_ source: Source) {
        writing {
            dialog = nil
            pickFolder(source.name) { self.model.move(source.id, to: $0) }
        }
    }

    /// The files are gone. The same folder can be pointed to again, also in a new place.
    func restoreAccess(_ book: Int64) {
        Task { if let source = await model.source(of: book) { move(source) } else { add(.library) } }
    }

    private func pickFolder(_ message: String, _ use: @escaping (URL) -> Void) {
        let panel = NSOpenPanel()
        (panel.canChooseDirectories, panel.canChooseFiles) = (true, false)
        (panel.message, panel.prompt) = (message, tr("choose"))
        panel.begin { if $0 == .OK, let folder = panel.url { use(folder) } }
    }
}
