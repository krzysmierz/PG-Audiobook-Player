import CryptoKit
import Domain
import Foundation
import Link

func simulatedHash(_ name: String) -> String {
    SHA256.hash(data: Data(name.utf8)).map { String(format: "%02x", $0) }.joined()
}

/// Follows the rules of the real player without sound. Time moves only by `listen`.
@MainActor final class SimulatedPlayer: SyncedPlayer {
    private(set) var library = Library()
    private var loadedBook: String?
    var openBook: String? { isRecognizing ? nil : loadedBook }
    private(set) var isRecognizing = false
    private(set) var isPlaying = false
    var onChange: ((PlayerChange) -> Void)?
    var onPlayRequest: (() -> Bool)?
    var isDiskFull = false
    /// What `checkReadiness` answers.
    var refusal: SyncRefusal?
    /// Checks that wait for `answerChecks`. Nil answers at once.
    private var heldChecks: [@MainActor () -> Void]?
    /// Whether the position advances after `begin`. Nil leaves it to `grow`.
    var hasSound: Bool? = true
    private(set) var begins = 0
    private var begun: (place: TrackPosition, grows: @MainActor () -> Void)?
    private var position = TrackPosition.start
    private var furthest = TrackPosition.start
    private var anchor = TrackPosition.start

    var openRecord: BookRecord? { openBook.flatMap { library.books[$0] } }
    var durationsMs: [Int64?] { openRecord?.hashes?.map { _ in 3_600_000 } ?? [] }

    func open(_ hashes: [String]) {
        let book = copyFingerprint(hashes)!
        _ = commit { library in
            var record = library.books[book] ?? BookRecord(pausedAtMs: nowMs)
            record.hashes = hashes
            library.books[book] = record
        }
        loadedBook = book
        load()
        onChange?(.opened)
    }

    /// As after a restart, while the files are checked again.
    func startRecognizing() { isRecognizing = true }

    func recognize() {
        isRecognizing = false
        _ = capture()
        onChange?(.recognized)
    }

    func seek(to place: TrackPosition) {
        position = place
        anchor = place
        _ = capture()
        onChange?(.moved)
    }

    /// Periodic saves happen every 5 s, so a shorter stretch stays unsaved until the next event.
    func listen(_ ms: Int64) {
        position = TrackPosition(track: position.track, offsetMs: position.offsetMs + ms)
        furthest = furthestProgress(furthest, anchor: anchor, position: position, durationsMs: durationsMs)
        guard ms >= 5_000 else { return }
        _ = capture()
        onChange?(.progress)
    }

    func play() {
        anchor = position
        isPlaying = true
        onChange?(.started)
    }

    /// The play button.
    func press() {
        if !isPlaying, onPlayRequest?() != true { play() }
    }

    func startListening() { play() }

    func checkReadiness(at place: TrackPosition, _ answer: @escaping @MainActor (SyncRefusal?) -> Void) {
        let result = refusal
        if heldChecks == nil { answer(result) } else { heldChecks?.append { answer(result) } }
    }

    func holdChecks() { heldChecks = [] }

    /// Returns the checks held so far. The next ones are answered at once.
    func answerChecks() -> [@MainActor () -> Void] {
        defer { heldChecks = nil }
        return heldChecks ?? []
    }

    func begin(at place: TrackPosition, ratePercent: Int, grows: @escaping @MainActor () -> Void) {
        begins += 1
        begun = (place, grows)
        if hasSound == true { grows() }
    }

    func grow() { begun?.grows() }

    func keepBegun(_ change: (inout Library) -> Void) -> Bool {
        guard begun != nil, commit(change) else { return false }
        begun = nil
        play()
        return true
    }

    func stopBegun() { begun = nil }

    /// As after the app was killed. The rest of the memory lives in `MacSync`.
    func crash() {
        begun = nil
        isPlaying = false
        load()
    }

    func pause() {
        if begun != nil { onChange?(.paused) }
        guard isPlaying else { return }
        isPlaying = false
        _ = capture()
        onChange?(.paused)
    }

    func setRate(_ percent: Int) {
        edit { $0.setRate(percent, by: $1) }
        onChange?(.rate)
    }

    func edit(_ change: (inout BookRecord, String) -> Void) {
        let me = library.installation
        guard let openBook, commit({ change(&$0.books[openBook]!, me) }) else { return }
        onChange?(.moved)
    }

    func becomeNewInstallation() { library.becomeNewInstallation() }

    func capture() -> Bool {
        guard let openBook else { return true }
        let me = library.installation
        var next = library
        next.books[openBook]?.move(to: position, furthest: furthest, interruption: nil, pausedAtMs: nowMs, by: me)
        return save(next)
    }

    func commit(_ change: (inout Library) -> Void) -> Bool {
        var next = library
        change(&next)
        let before = openRecord
        guard save(next) else { return false }
        if openRecord?.place != before?.place || openRecord?.cycle != before?.cycle { load() }
        furthest = max(furthest, openRecord?.furthest ?? furthest)
        return true
    }

    private func save(_ next: Library) -> Bool {
        guard !isDiskFull else { return false }
        library = next
        return true
    }

    private func load() {
        guard let openRecord else { return }
        (position, anchor, furthest) = (openRecord.place, openRecord.place, openRecord.furthest)
    }

    private var nowMs: Int64 { Int64(Date.now.timeIntervalSince1970 * 1000) }
}

struct Shown: Encodable {
    let record: BookRecord?
    let playing, connected, syncing, needsConfirmation: Bool
    let notice: String?
    let questions: Int
    let phonePlace: TrackPosition?
    let phoneIsSameBook: Bool
    let transfer, transferNotice, handedOver: String?
    let begins: Int

    @MainActor init(_ player: SimulatedPlayer, _ sync: MacSync) {
        record = player.openRecord
        playing = player.isPlaying
        connected = sync.isConnected
        syncing = sync.isSyncing
        needsConfirmation = sync.needsConfirmation
        notice = sync.notice.map { "\($0)" }
        questions = sync.questions.count
        phonePlace = sync.phone?.place
        transfer = sync.transfer.progress.map { "\($0)" }
        transferNotice = sync.transfer.notice.map { "\($0)" }
        handedOver = player.library.handedOver
        begins = player.begins
        phoneIsSameBook = sync.phone?.book != nil && sync.phone?.book == player.openBook
    }
}
