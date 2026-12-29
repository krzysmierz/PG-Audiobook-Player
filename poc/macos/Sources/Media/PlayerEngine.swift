import AVFoundation
import CryptoKit
import Domain
import Foundation

public struct SavedState: Codable, Equatable, Sendable {
    public var files: [URL]
    public var track: Int
    public var offsetMs: Int64
    public var rate: Float
    public var interruptionMs: Int64?
    public var pausedAt: Date
    /// Missing in files written before synchronization existed.
    public var library: Library?
    public var openBook: String?
    public var record: BookRecord?
    public var digests: [FileDigest]?
    public var stamp: String?
    public var hasChosenPlace: Bool?
    public var hasChosenRate: Bool?
}

/// Lets a restart skip hashing files that have not changed.
public struct FileDigest: Codable, Equatable, Sendable {
    let size: Int
    let modified: Date
    let hash: String
}

private struct InvalidState: Error {}

/// What happened to a book before its files were recognized.
private struct Draft {
    let record: BookRecord
    /// The copy that the record belongs to, unless its files have changed since.
    let expectedBook: String?
    let hasChosenPlace, hasChosenRate: Bool
    let durationsMs: [Int64?]
}

@MainActor @Observable
public final class PlayerEngine: SyncedPlayer {
    public private(set) var files: [URL] = []
    public private(set) var durationsMs: [Int64?] = []
    public private(set) var position = TrackPosition(track: 0, offsetMs: 0)
    public private(set) var isPlaying = false
    public private(set) var isLoading = false
    public private(set) var rate: Float = 1
    public private(set) var library = Library()
    public private(set) var openBook: String?
    public private(set) var openRecord: BookRecord?
    @ObservationIgnored public var onChange: ((PlayerChange) -> Void)?
    @ObservationIgnored public var onPlayRequest: (() -> Bool)?
    private var stateError: String?
    private var playbackError: String?

    @ObservationIgnored private let player = AVQueuePlayer()
    @ObservationIgnored private let stateFile: URL
    @ObservationIgnored private var items: [(track: Int, item: AVPlayerItem)] = []
    @ObservationIgnored private var interruptionMs: Int64?
    @ObservationIgnored private var pausedAt = Date.now
    @ObservationIgnored private var lastSave = Date.distantPast
    @ObservationIgnored private var stateUnreadable = false
    @ObservationIgnored private var wasUnreadable = false
    private static let unreadableMessage = "Nie udało się odczytać zapisanej pozycji. Oryginalny plik zostanie zachowany."
    @ObservationIgnored private var loadRequest = 0
    @ObservationIgnored private var loadedBook = 0
    @ObservationIgnored private var playRequest = 0
    @ObservationIgnored private var pendingSeeks = 0
    /// Sound from another place that nothing has saved yet. `position` still tells the own place.
    @ObservationIgnored private var isBeginning = false
    /// The queue stands elsewhere than `position`.
    @ObservationIgnored private var isDisplaced = false
    @ObservationIgnored private let deviceRefusal: () -> SyncRefusal?
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var itemObserver: NSKeyValueObservation?
    @ObservationIgnored private var furthest = TrackPosition.start
    /// Where the current stretch of listening began.
    @ObservationIgnored private var anchor = TrackPosition.start
    /// Whether the user picked a place in this book since opening it. Pressing play alone picks nothing.
    @ObservationIgnored private var hasChosenPlace = false
    @ObservationIgnored private var hasChosenRate = false
    @ObservationIgnored private var digests: [FileDigest]?
    /// The copy that the saved record belongs to, until its files are checked again.
    @ObservationIgnored private var expectedBook: String?
    @ObservationIgnored private var identification: Task<Void, Never>?
    /// Books closed before they were recognized. Their identification goes on, and the next one waits for it.
    @ObservationIgnored private var closed: [Int: Draft] = [:]
    @ObservationIgnored private var closedIdentification: Task<Void, Never>?
    /// Written to the state and beside it on the first save. A restored older state no longer matches the second file.
    @ObservationIgnored private var stamp: String?

    /// Tests replace `deviceRefusal`, which by default asks the Mac about its output and lid.
    public init(stateFile: URL, muted: Bool = false, deviceRefusal: (() -> SyncRefusal?)? = nil) {
        self.stateFile = stateFile
        self.deviceRefusal = deviceRefusal ?? MacDevice.refusal
        player.isMuted = muted
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(value: 1, timescale: 4), queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
        // The time observer goes silent once the queue runs out, so the end is only visible here.
        itemObserver = player.observe(\.currentItem) { [weak self] _, _ in
            Task { @MainActor in self?.update() }
        }
        MacDevice.observe { [weak self] in
            self?.onChange?(.disturbed)
        } willSleep: { [weak self] in
            self?.onChange?(.disturbed)
            // Otherwise the sound would come back by itself after waking.
            self?.pause()
        }
    }

    isolated deinit {
        if let timeObserver { player.removeTimeObserver(timeObserver) }
    }

    public var isRecognizing: Bool { !files.isEmpty && openBook == nil }

    public var globalMs: Int64? { Domain.globalPosition(durationsMs: durationsMs, at: position) }

    public var error: String? {
        let unknownDuration = durationsMs.contains(nil) ? "Nieznana długość co najmniej jednego pliku" : nil
        let errors = [stateError, playbackError, unknownDuration].compactMap { $0 }
        return errors.isEmpty ? nil : errors.joined(separator: "\n")
    }

    public func open(_ urls: [URL]) async {
        guard let durations = await measure(urls) else { return }
        if isPlaying { pause() } else { save() }
        show(
            SavedState(files: urls, track: 0, offsetMs: 0, rate: rate, interruptionMs: nil, pausedAt: .now),
            durationsMs: durations)
        save()
        onChange?(.opened)
        identify()
        await move(to: position)
    }

    /// Does nothing once any book has been requested, so a slow restore never replaces the user's choice.
    public func restore() async {
        guard loadRequest == 0, FileManager.default.fileExists(atPath: stateFile.path) else { return }
        var state: SavedState
        do {
            state = try JSONDecoder().decode(SavedState.self, from: Data(contentsOf: stateFile))
            guard state.files.indices.contains(state.track) || state.files.isEmpty, state.offsetMs >= 0, state.rate > 0 else {
                throw InvalidState()
            }
        } catch {
            stateUnreadable = true
            wasUnreadable = true
            stateError = Self.unreadableMessage
            return
        }
        if let saved = state.library { library = saved }
        if state.library != nil, state.stamp != (try? String(contentsOf: stampFile, encoding: .utf8)) {
            library.becomeNewInstallation()
            state.record?.forgetSpentCounters()
        }
        guard !state.files.isEmpty, let durations = await measure(state.files) else { return }
        show(state, durationsMs: durations)
        limitPositionToFile()
        identify()
        await move(to: position)
    }

    public func play() async {
        guard !files.isEmpty, !isPlaying, onPlayRequest?() != true else { return }
        await start()
    }

    public func startListening() { Task { await start() } }

    private func start() async {
        guard !files.isEmpty, !isPlaying, !isBeginning else { return }
        playRequest += 1
        let request = playRequest
        let book = loadedBook
        playbackError = nil
        let recovered = await measureMissingFiles()
        guard book == loadedBook, request == playRequest else { return }
        use(recovered)
        // Only the last file decides, so an unknown duration elsewhere does not block starting over.
        if position.track == files.count - 1, let end = durationsMs[position.track], position.offsetMs >= end {
            _ = edit { $0.startCycle(UUID().uuidString, by: $1, nowMs: milliseconds(.now)) }
            await seek(toGlobal: 0)
        } else {
            let pauseMs = Int64(max(0, Date.now.timeIntervalSince(pausedAt)) * 1000)
            let resumed = resumeInBook(
                durationsMs: durationsMs, position: position, interruptionMs: interruptionMs, pauseMs: pauseMs)
            if let resumed {
                interruptionMs = resumed.interruptionMs
                if resumed.positionMs != globalMs,
                    let target = trackPosition(durationsMs: durationsMs, globalMs: resumed.positionMs)
                {
                    anchor = target
                    await move(to: target)
                }
            }
        }
        // The queue drops files it cannot read, so a retry has to put them back.
        if book == loadedBook, isDisplaced || needsNewQueue(for: position.track) { await move(to: position) }
        guard book == loadedBook, request == playRequest else { return }
        player.rate = rate
        isPlaying = true
        update()
        guard isPlaying else { return }
        save()
        onChange?(.started)
        if openBook == nil { identify() }
    }

    public func pause() {
        // Also cancels a start that still waits for its files.
        playRequest += 1
        if isBeginning { onChange?(.paused) }
        player.pause()
        update()
        if isPlaying { stop() }
    }

    // MARK: Start after a transfer

    public func checkReadiness(at place: TrackPosition, _ answer: @escaping @MainActor (SyncRefusal?) -> Void) {
        MacDevice.requestFullWake()
        guard files.indices.contains(place.track), let digest = digests?[place.track] else { return answer(.fileUnavailable) }
        let (url, book) = (files[place.track], loadedBook)
        Task {
            if let refusal = await Self.refusal(url, digest) ?? deviceRefusal() { return answer(refusal) }
            answer(nil)
            // The source plays on until it gets the answer, so opening the file now shortens the silence.
            if book == loadedBook, !isPlaying, !isBeginning { await displace(to: place) }
        }
    }

    public func begin(at place: TrackPosition, ratePercent: Int, grows: @escaping @MainActor () -> Void) {
        playRequest += 1
        let request = playRequest
        isBeginning = true
        playbackError = nil
        Task {
            await displace(to: place)
            guard request == playRequest, isBeginning else { return }
            if !hasUnreadableFile(from: place.track) { player.rate = Float(ratePercent) / 100 }
            // `stopBegun` ends the wait when the time runs out.
            while request == playRequest, isBeginning {
                // The queue silently jumps over files it cannot read and would play the next one.
                if hasUnreadableFile(from: place.track) {
                    player.pause()
                    onChange?(.disturbed)
                    return
                }
                if let track = currentTrack, let time = player.currentItem.flatMap({ milliseconds($0.currentTime()) }),
                    TrackPosition(track: track, offsetMs: time) > TrackPosition(track: place.track, offsetMs: place.offsetMs + 50)
                {
                    return grows()
                }
                try? await Task.sleep(for: .milliseconds(10))
            }
        }
    }

    /// Whether the queue has reached or passed a file that it cannot read.
    private func hasUnreadableFile(from track: Int) -> Bool {
        let reached = currentTrack ?? files.count
        return items.contains { (track...max(track, reached)).contains($0.track) && $0.item.status == .failed }
    }

    public func keepBegun(_ change: (inout Library) -> Void) -> Bool {
        var next = library
        change(&next)
        guard isBeginning, let openBook, let record = next.books[openBook] else { return false }
        let before = (position, furthest, anchor, interruptionMs, pausedAt, rate)
        position = record.place
        anchor = record.place
        furthest = record.furthest
        rate = Float(record.ratePercent) / 100
        interruptionMs = record.interruption.flatMap { globalPosition(durationsMs: durationsMs, at: $0) }
        pausedAt = .now
        guard persist(next, record) else {
            (position, furthest, anchor, interruptionMs, pausedAt, rate) = before
            return false
        }
        isBeginning = false
        isDisplaced = false
        isPlaying = true
        lastSave = .now
        update()
        onChange?(.started)
        return true
    }

    public func stopBegun() {
        guard isBeginning else { return }
        isBeginning = false
        playRequest += 1
        player.pause()
    }

    /// Moves only the queue. The next start from the own place moves it back.
    private func displace(to place: TrackPosition) async {
        isDisplaced = true
        await seekQueue(to: place)
    }

    @concurrent private nonisolated static func refusal(_ url: URL, _ digest: FileDigest) async -> SyncRefusal? {
        guard FileManager.default.isReadableFile(atPath: url.path) else { return .fileUnavailable }
        return Self.digest(url, known: digest)?.hash == digest.hash ? nil : .copyDiffers
    }

    public func skip(byMs delta: Int64) async {
        guard let target = skipTarget(durationsMs: durationsMs, from: position, byMs: delta) else { return }
        await seek(toGlobal: target)
    }

    public func seek(toGlobal target: Int64) async {
        guard let destination = trackPosition(durationsMs: durationsMs, globalMs: target) else { return }
        let book = loadedBook
        // The pause counts from the last chosen place, so resuming never rewinds away from it.
        interruptionMs = nil
        pausedAt = .now
        playbackError = nil
        anchor = destination
        hasChosenPlace = true
        await move(to: destination)
        guard book == loadedBook else { return }
        save()
        onChange?(.moved)
        if isPlaying {
            player.rate = rate
            update()
        }
    }

    public func setRate(_ value: Float) {
        rate = value
        hasChosenRate = true
        if isPlaying { player.rate = value }
        save()
        onChange?(.rate)
    }

    /// **Cofnij** returns to the place replaced last by the other device or by starting over.
    public func undo() {
        guard capture(), edit({ $0.undo(by: $1, nowMs: milliseconds(.now)) }) else { return }
        onChange?(.moved)
    }

    public func save() { _ = capture() }

    public func capture() -> Bool {
        guard !files.isEmpty, var record = openRecord else { return true }
        lastSave = .now
        record.move(
            to: position, furthest: furthest, interruption: interruptionPlace,
            pausedAtMs: milliseconds(isPlaying ? .now : pausedAt), by: library.installation)
        record.setRate(ratePercent, by: library.installation)
        return persist(library, record)
    }

    public func commit(_ change: (inout Library) -> Void) -> Bool {
        var next = library
        change(&next)
        return apply(next, openBook.flatMap { next.books[$0] } ?? openRecord)
    }

    private func edit(_ change: (inout BookRecord, String) -> Void) -> Bool {
        guard var record = openRecord else { return false }
        change(&record, library.installation)
        return apply(library, record)
    }

    /// Saves first, so the player never stands in a place that the disk refused.
    private func apply(_ next: Library, _ record: BookRecord?) -> Bool {
        guard let record, let old = openRecord, record != old else { return persist(next, record) }
        let before = (position, furthest, anchor, interruptionMs, pausedAt, rate)
        let moves = record.place != old.place || record.cycle != old.cycle
        rate = Float(record.ratePercent) / 100
        furthest = record.cycle == old.cycle ? max(furthest, record.furthest) : record.furthest
        if moves {
            position = record.place
            anchor = position
            interruptionMs = record.interruption.flatMap { globalPosition(durationsMs: durationsMs, at: $0) }
            pausedAt = Date(timeIntervalSince1970: Double(record.pausedAtMs) / 1000)
            limitPositionToFile()
        }
        guard persist(next, record) else {
            (position, furthest, anchor, interruptionMs, pausedAt, rate) = before
            return false
        }
        if moves {
            let (book, target) = (loadedBook, position)
            // Raised at once, because the time observer would otherwise put the old position back before the task runs.
            pendingSeeks += 1
            Task {
                defer { pendingSeeks -= 1 }
                guard book == loadedBook, target == position else { return }
                await move(to: target)
                if isPlaying { player.rate = rate }
            }
        } else if isPlaying {
            player.rate = rate
        }
        return true
    }

    private var ratePercent: Int { Int((rate * 100).rounded()) }

    private var interruptionPlace: TrackPosition? {
        interruptionMs.flatMap { trackPosition(durationsMs: durationsMs, globalMs: $0) }
    }

    private var stampFile: URL { stateFile.appendingPathExtension("stamp") }

    private func persist(_ library: Library, _ record: BookRecord?) -> Bool {
        var library = library
        if let openBook { library.books[openBook] = record }
        do {
            try FileManager.default.createDirectory(
                at: stateFile.deletingLastPathComponent(), withIntermediateDirectories: true)
            try setAsideUnreadableState()
            let state = SavedState(
                files: files, track: position.track, offsetMs: position.offsetMs, rate: rate,
                interruptionMs: interruptionMs, pausedAt: isPlaying ? .now : pausedAt, library: library,
                openBook: openBook ?? expectedBook, record: record, digests: digests, stamp: try currentStamp(),
                hasChosenPlace: hasChosenPlace, hasChosenRate: hasChosenRate)
            try JSONEncoder().encode(state).write(to: stateFile, options: .atomic)
            // Synchronization can save before the user opens anything, so the warning would vanish unseen.
            stateError = wasUnreadable && files.isEmpty ? Self.unreadableMessage : nil
        } catch {
            stateError = "Pozycja nie została zapisana: \(error.localizedDescription)"
            return false
        }
        self.library = library
        openRecord = record
        return true
    }

    private func currentStamp() throws -> String {
        if let stamp { return stamp }
        let new = UUID().uuidString
        try new.write(to: stampFile, atomically: true, encoding: .utf8)
        var file = stampFile
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try file.setResourceValues(values)
        stamp = new
        return new
    }

    // MARK: Recognizing the copy

    private func identify() {
        guard identification == nil else { return }
        let (urls, known, book, previous) = (files, digests ?? [], loadedBook, closedIdentification)
        identification = Task(priority: .utility) {
            await previous?.value
            let found = await Self.digest(urls, known: known)
            if book == loadedBook {
                identification = nil
                if let found { identified(found) }
            } else if let draft = closed.removeValue(forKey: book) {
                if let found {
                    keep(draft, found.map(\.hash))
                } else if let expected = draft.expectedBook, let hashes = library.books[expected]?.hashes,
                    await Self.hasNoOtherFiles(urls, than: known)
                {
                    keep(draft, hashes)
                }
            }
        }
    }

    private var draft: Draft? {
        openRecord.map {
            Draft(
                record: $0, expectedBook: expectedBook, hasChosenPlace: hasChosenPlace, hasChosenRate: hasChosenRate,
                durationsMs: durationsMs)
        }
    }

    /// Another book is about to open. What the user did to an unrecognized one is saved once its files are known.
    private func close() {
        if openBook == nil, let draft, draft.expectedBook != nil || draft.hasChosenPlace || draft.hasChosenRate
            || draft.record.place != .start
        {
            identify()
            closed[loadedBook] = draft
            closedIdentification = identification
        } else {
            identification?.cancel()
        }
        identification = nil
    }

    private func keep(_ draft: Draft, _ hashes: [String]) {
        guard let book = copyFingerprint(hashes) else { return }
        var next = library
        next.books[book] = resolved(draft, book, hashes)
        _ = persist(next, openRecord)
    }

    private func resolved(_ draft: Draft, _ book: String, _ hashes: [String]) -> BookRecord {
        let me = library.installation
        var record = draft.record
        if book == draft.expectedBook {
            // Nothing else changes the library during recognition, except that unpairing closes the question.
            record.proposal = library.books[book]?.proposal
            record.question = library.books[book]?.question
        } else if var known = library.books[book], known.fits(tracks: hashes.count) {
            // Otherwise the files were replaced with this copy, and the draft describes the previous one.
            if draft.expectedBook == nil {
                known.reopen(
                    record, hasChosenPlace: draft.hasChosenPlace, hasChosenRate: draft.hasChosenRate, by: me,
                    nowMs: milliseconds(.now), durationsMs: draft.durationsMs)
            }
            record = known
        } else if draft.expectedBook != nil || record.revision == Revision() {
            // Replaced files are another copy, so the revisions of the previous one say nothing about it.
            record = BookRecord(
                place: record.place, furthest: record.furthest, interruption: record.interruption,
                pausedAtMs: record.pausedAtMs)
            record.setRate(draft.record.ratePercent, by: me)
            if record.place != .start { record.touch(by: me) }
        }
        record.hashes = hashes
        return record
    }

    private func identified(_ found: [FileDigest]) {
        let hashes = found.map(\.hash)
        guard let book = copyFingerprint(hashes), capture(), let draft else { return }
        let record = resolved(draft, book, hashes)
        let before = (digests, openBook, expectedBook, furthest)
        // The progress counted so far can belong to another copy, and the record already holds what is valid.
        (digests, openBook, expectedBook, furthest) = (found, book, book, record.furthest)
        guard apply(library, record) else {
            (digests, openBook, expectedBook, furthest) = before
            return
        }
        onChange?(.recognized)
    }

    /// Nil when any file cannot be read.
    @concurrent private nonisolated static func digest(_ urls: [URL], known: [FileDigest]) async -> [FileDigest]? {
        var digests: [FileDigest] = []
        for (index, url) in urls.enumerated() {
            guard let digest = digest(url, known: known.indices.contains(index) ? known[index] : nil) else { return nil }
            digests.append(digest)
        }
        return digests
    }

    private nonisolated static func digest(_ url: URL, known: FileDigest?) -> FileDigest? {
        guard let values = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = values[.size] as? Int, let modified = values[.modificationDate] as? Date else { return nil }
        if let known, known.size == size, known.modified == modified { return known }
        return hash(url).map { FileDigest(size: size, modified: modified, hash: $0) }
    }

    /// A missing file does not make another copy, a changed one does.
    @concurrent private nonisolated static func hasNoOtherFiles(_ urls: [URL], than known: [FileDigest]) async -> Bool {
        urls.count == known.count && zip(urls, known).allSatisfy { url, digest in
            Self.digest(url, known: digest).map { $0.hash == digest.hash } ?? true
        }
    }

    private nonisolated static func hash(_ url: URL) -> String? {
        guard let file = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? file.close() }
        var hash = SHA256()
        while true {
            guard !Task.isCancelled, let count = autoreleasepool(invoking: { () -> Int? in
                guard let part = try? file.read(upToCount: 1 << 20) ?? Data() else { return nil }
                hash.update(data: part)
                return part.count
            }) else { return nil }
            if count == 0 { return hash.finalize().map { String(format: "%02x", $0) }.joined() }
        }
    }

    private func setAsideUnreadableState() throws {
        guard stateUnreadable else { return }
        if FileManager.default.fileExists(atPath: stateFile.path) {
            let name = "\(stateFile.lastPathComponent).uszkodzony-\(Int64(Date.now.timeIntervalSince1970 * 1000))"
            try FileManager.default.moveItem(
                at: stateFile, to: stateFile.deletingLastPathComponent().appending(path: name))
        }
        stateUnreadable = false
    }

    /// Nil when a newer request has replaced this one. The current book stays usable in the meantime.
    private func measure(_ urls: [URL]) async -> [Int64?]? {
        loadRequest += 1
        let request = loadRequest
        isLoading = true
        var durations: [Int64?] = []
        for url in urls {
            let duration = await durationMs(url)
            guard request == loadRequest else { return nil }
            durations.append(duration)
        }
        isLoading = false
        return durations
    }

    /// Files missing when the book was opened may be back by now.
    private func measureMissingFiles() async -> [Int: Int64] {
        var found: [Int: Int64] = [:]
        // A copy, because another book can be opened in the meantime.
        let known = durationsMs
        for (track, url) in files.enumerated() where known[track] == nil {
            found[track] = await durationMs(url)
        }
        return found
    }

    /// The queue has to be built again with the new ends, because AVFoundation can stall at an end set during playback.
    private func use(_ recovered: [Int: Int64]) {
        let recovered = recovered.filter { durationsMs[$0.key] == nil }
        guard !recovered.isEmpty else { return }
        for (track, duration) in recovered { durationsMs[track] = duration }
        limitPositionToFile()
        player.removeAllItems()
        items = []
    }

    /// An earlier version counted time past the real end of a cut MP3. The interruption point then lies there too.
    private func limitPositionToFile() {
        guard let end = durationsMs[position.track], position.offsetMs > end else { return }
        position = TrackPosition(track: position.track, offsetMs: end)
        interruptionMs = nil
    }

    private func durationMs(_ url: URL) async -> Int64? {
        if let indexed = await Self.measureMp3(url) { return indexed }
        // The whole asset can be reported shorter than its audio, by 25 ms in an M4A.
        guard let audio = try? await asset(url).loadTracks(withMediaType: .audio).first else { return nil }
        return (try? await audio.load(.timeRange)).flatMap { milliseconds($0.duration) }
    }

    /// Nil when the file is not an MP3. The duration in its header can describe a longer file than the one on disk.
    private nonisolated static func mp3DurationMs(_ url: URL) -> Int64? {
        (try? Data(contentsOf: url, options: .alwaysMapped)).flatMap(indexMp3)?.durationMs
    }

    @concurrent private nonisolated static func measureMp3(_ url: URL) async -> Int64? { mp3DurationMs(url) }

    private func show(_ state: SavedState, durationsMs: [Int64?]) {
        close()
        loadedBook += 1
        player.pause()
        player.removeAllItems()
        items = []
        isPlaying = false
        isBeginning = false
        isDisplaced = false
        playbackError = nil
        files = state.files
        self.durationsMs = durationsMs
        position = TrackPosition(track: state.track, offsetMs: state.offsetMs)
        rate = state.rate
        interruptionMs = state.interruptionMs
        pausedAt = state.pausedAt
        openBook = nil
        expectedBook = state.openBook
        digests = state.digests
        // Without a record the whole way to the saved position counts as listened, because nothing says otherwise.
        var record = state.record ?? BookRecord(place: position, pausedAtMs: milliseconds(pausedAt))
        record.setRate(ratePercent, by: library.installation)
        openRecord = record
        furthest = record.furthest
        hasChosenPlace = state.hasChosenPlace ?? false
        hasChosenRate = state.hasChosenRate ?? false
        anchor = position
    }

    private func move(to destination: TrackPosition) async {
        position = destination
        isDisplaced = false
        await seekQueue(to: destination)
    }

    private func seekQueue(to destination: TrackPosition) async {
        pendingSeeks += 1
        defer { pendingSeeks -= 1 }
        if needsNewQueue(for: destination.track) { queue(from: destination.track) }
        guard let item = items.first(where: { $0.track == destination.track })?.item else { return }
        await seek(item, to: CMTime(value: destination.offsetMs, timescale: 1000))
    }

    /// An item that failed to open never recovers, even when its file is back.
    private func needsNewQueue(for track: Int) -> Bool {
        currentTrack != track || items.contains { $0.item.status == .failed }
    }

    /// AVFoundation never completes a seek in a failed item, so the failure has to end the wait too.
    private func seek(_ item: AVPlayerItem, to time: CMTime) async {
        let (ended, continuation) = AsyncStream.makeStream(of: Never.self)
        let failure = item.observe(\.status, options: .initial) { item, _ in
            if item.status == .failed { continuation.finish() }
        }
        item.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { _ in continuation.finish() }
        for await _ in ended {}
        failure.invalidate()
    }

    private func queue(from track: Int) {
        player.removeAllItems()
        items = files.indices.dropFirst(track).map { index in
            let item = AVPlayerItem(asset: asset(files[index]))
            item.audioTimePitchAlgorithm = .timeDomain
            // AVFoundation trusts the header of a cut MP3 and would play silence up to the declared end.
            if let end = durationsMs[index] { item.forwardPlaybackEndTime = CMTime(value: end, timescale: 1000) }
            return (index, item)
        }
        for (_, item) in items { player.insert(item, after: nil) }
    }

    private var currentTrack: Int? {
        guard let current = player.currentItem else { return nil }
        return items.first { $0.item === current }?.track
    }

    private func tick() {
        update()
        // At most 5 s of the book may be lost in a crash, so faster playback saves more often.
        if isPlaying, Date.now.timeIntervalSince(lastSave) >= 5 / Double(max(rate, 1)) {
            save()
            onChange?(.progress)
        }
    }

    /// Follows the queue: reads the position, stops at an unreadable file or at the end of the book.
    private func update() {
        guard isPlaying, pendingSeeks == 0 else { return }
        fillUnknownDurations()
        let reached = currentTrack ?? files.count
        // The queue silently jumps over files it cannot read.
        if let failed = items.first(where: { $0.track >= position.track && $0.item.status == .failed }),
            failed.track <= reached
        {
            if failed.track != position.track { position = TrackPosition(track: failed.track, offsetMs: 0) }
            let reason = failed.item.error?.localizedDescription ?? "nieznany błąd"
            playbackError = "Nie można odczytać pliku \(files[failed.track].lastPathComponent): \(reason)"
            stop()
        } else if let current = player.currentItem, reached < files.count {
            let seconds = current.currentTime().seconds
            guard seconds.isFinite else { return }
            position = TrackPosition(track: reached, offsetMs: Int64((max(0, seconds) * 1000).rounded()))
            countProgress()
        } else {
            let last = files.count - 1
            position = TrackPosition(track: last, offsetMs: (durationsMs[last] ?? nil) ?? position.offsetMs)
            countProgress()
            stop()
        }
    }

    private func countProgress() {
        furthest = furthestProgress(furthest, anchor: anchor, position: position, durationsMs: durationsMs)
    }

    /// A file that could not be read when the book was opened may be back by now.
    private func fillUnknownDurations() {
        for (track, item) in items where durationsMs[track] == nil && item.status == .readyToPlay {
            durationsMs[track] = Self.mp3DurationMs(files[track]) ?? milliseconds(item.duration)
        }
    }

    private func stop() {
        player.pause()
        isPlaying = false
        pausedAt = .now
        save()
        onChange?(.paused)
    }

    private func milliseconds(_ date: Date) -> Int64 { Int64((date.timeIntervalSince1970 * 1000).rounded()) }

    private func milliseconds(_ time: CMTime) -> Int64? {
        time.isNumeric ? Int64((time.seconds * 1000).rounded()) : nil
    }

    private func asset(_ url: URL) -> AVURLAsset {
        AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    }
}
