// Test tool for stage 6. Runs the Mac side of pairing and synchronization with a temporary key, a database of its own and a
// simulated player, for the Kotlin tests. Commands come one per line:
//
//   SyncProbe <port> <folder> <migrations> [lan]   "lan" refuses this Mac's loopback, as the app does.
//     offer, advance <s>, unpair, restart, state
//     import <folder>, forget              adds a source and reads all of them again, or removes them
//     open <title>, close, seek <track> <ms>, listen <ms>, play, pause, rate <percent>, cycle, finish, undo
//     shelve <title>, remove <title>, skip <ms>      the last one sets the length of a skip forward
//     disk <ok|full>
//     sync, confirm, cancel, answer <mac|phone>
//     show                                 prints everything that the tests look at as JSON
import CoreGraphics
import Domain
import Foundation
import ImageIO
import Library
import Link

setvbuf(stdout, nil, _IOLBF, 0)
let arguments = CommandLine.arguments
let port = UInt16(arguments[1])!
let folder = URL(filePath: arguments[2])
try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)

private struct ProbeTags: TagReader {
    func read(_ url: URL) async -> FileInfo? { FileInfo() }
    func durationMs(_ url: URL) async -> Int64? { nil }

    /// A different picture for every folder whose name says so.
    func cover(_ url: URL) async -> Data? {
        let name = url.deletingLastPathComponent().lastPathComponent
        guard name.contains("okładka") else { return nil }
        let context = CGContext(
            data: nil, width: 300, height: 300, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(CGColor(red: CGFloat(name.utf8.count % 7) / 7, green: 0.5, blue: 0.5, alpha: 1))
        context.fill(CGRect(x: 0, y: 0, width: 300, height: 300))
        let data = NSMutableData()
        let target = CGImageDestinationCreateWithData(data, "public.png" as CFString, 1, nil)!
        CGImageDestinationAddImage(target, context.makeImage()!, nil)
        return CGImageDestinationFinalize(target) ? data as Data : nil
    }
}

let library = Library(Database(folder: folder, migrations: try Migrations(folder: URL(filePath: arguments[3]))))
try await library.open()
let shared = SharedLibrary(library)
let importer = Importer(library, tags: ProbeTags(), unnamedChapter: { "Rozdział \($0)" })
let player = ProbePlayer(library)
var isDiskFull = false
let books = BookSync(library: library, shared: shared, player: player, isNotSaved: { isDiskFull })
var shift = Duration.zero
let sync = MacSync(books: books) { .now + shift }
player.onChange = { sync.playerChanged($0) }
Task { for await _ in library.sharedChanges { sync.libraryChanged() } }

let identity = try MacIdentity.temporary()

@MainActor func makeServer() async throws -> LinkServer {
    let server = try LinkServer(
        identity: identity, file: folder.appending(path: "para.json"), name: "SyncProbe", allowsLoopback: !arguments.contains("lan"),
        now: { .now + shift }, wall: { .now + Double(shift.components.seconds) })
    server.sync = sync
    try server.start(port: port)
    while !server.isListening, server.listenError == nil { try await Task.sleep(for: .milliseconds(10)) }
    if let error = server.listenError { print("ERROR \(error)") }
    return server
}

var server = try await makeServer()

@MainActor func id(_ title: some StringProtocol) async throws -> Int64? { try await library.books().first { $0.title == title }?.id }

@MainActor func run(_ line: String) async throws {
    let words = line.split(separator: " ", maxSplits: 1)
    let rest = words.count > 1 ? String(words[1]) : ""
    switch words.first {
    case "offer":
        server.addPhone()
        print(server.offer.map { "CODE \($0.code.grouped) LINK \($0.link)" } ?? "REFUSED")
        return
    case "state":
        print("STATE \(server.phone.map { "paired \($0.name ?? "-")" } ?? "none") \(server.isConnected ? "connected" : "offline")")
        return
    case "show":
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        print(String(decoding: try encoder.encode(try await Shown()), as: UTF8.self))
        return
    case "advance": shift += .milliseconds(Int(Double(rest)! * 1000))
    case "unpair": server.unpair()
    case "restart":
        server.stop()
        try await Task.sleep(for: .milliseconds(200)) // The old listener releases the port a moment later.
        server = try await makeServer()
    case "import":
        try await importer.addSource(.library, URL(filePath: rest))
        for source in try await importer.sources() { try await importer.refresh(source.id) }
    case "forget": for source in try await importer.sources() { try await importer.removeSource(source.id) }
    case "open":
        guard let id = try await id(rest) else { return print("UNKNOWN \(rest)") }
        player.open(try await library.book(id))
    case "close": player.open(nil)
    case "seek":
        let numbers = rest.split(separator: " ")
        player.seek(to: TrackPosition(track: Int(numbers[0])!, offsetMs: Int64(numbers[1])!))
    case "listen": player.listen(Int64(rest)!)
    case "play": player.play()
    case "pause": player.pause()
    case "rate":
        player.edit { $0.setRate(Int(rest)!, by: $1) }
        player.onChange(.rate)
    case "cycle":
        player.edit(remembers: true) { $0.startCycle(UUID().uuidString, by: $1, nowMs: Date.now.ms) }
        player.onChange(.moved)
    case "finish":
        player.edit { $0.finish(by: $1, nowMs: Date.now.ms) }
        player.onChange(.moved)
    case "undo":
        guard let id = player.openBook?.id, let last = try await library.history(id).first(where: { !$0.isUndone }) else { return print("NOTHING") }
        player.edit(remembers: true) { $0.undo(last.entry, finishedAtMs: last.finishedAtMs, cycleFurthest: last.cycleFurthest, by: $1, nowMs: Date.now.ms) }
        await player.saved()
        try await library.markUndone(last.id)
        player.onChange(.moved)
    case "shelve": try await library.setShelved(try await id(rest)!, true)
    case "remove": print(try await shared.remove(try await id(rest)!, isPaired: true) ? "OK" : "REFUSED"); return
    case "skip":
        var settings = try await library.settings()
        settings.skipForwardMs = Int64(rest)!
        try await library.save(settings)
    case "disk": isDiskFull = rest == "full"
    case "sync": sync.sync()
    case "confirm": sync.confirm()
    case "cancel": sync.cancel()
    case "answer": if let question = sync.questions.first { sync.answer(question.id, with: Side(rawValue: rest)!) }
    default: return print("UNKNOWN \(line)")
    }
    await player.saved()
    print("OK")
}

@MainActor struct Shown: @MainActor Encodable {
    struct Past: Encodable {
        let cycle: String
        let place: TrackPosition
        let isUndone: Bool
    }
    struct Book: Encodable {
        let title, cycle: String
        let uid, copy, cover: String?
        let place, furthest: TrackPosition
        let revision: Revision
        let isFinished, isShelved, hasCopy: Bool
        let ratePercent, files: Int
        let history: [Past]
        let question: String?
    }
    let installation: String
    var books: [Book] = []
    let skipForwardMs: Int64
    let isReady, isPlaying, isSyncing, needsConfirmation: Bool
    let questions: Int
    let notice: String?
    let phonePlace: TrackPosition?

    init() async throws {
        await player.saved()
        for row in try await library.books() {
            guard let book = try await library.book(row.id) else { continue }
            let uid = try await shared.uid(of: row.id)
            let synced = if let uid { try await shared.find(uid) } else { SyncedBook?.none }
            let listening = player.openBook?.id == row.id ? player.openListening! : book.listening
            books.append(Book(
                title: row.title, cycle: listening.cycle, uid: uid, copy: synced?.copy, cover: row.coverHash, place: listening.place,
                furthest: listening.furthest, revision: listening.revision, isFinished: listening.finishedAtMs != nil, isShelved: row.isShelved,
                hasCopy: synced?.hasCopy ?? true, ratePercent: listening.ratePercent, files: row.files,
                history: try await library.history(row.id).map { Past(cycle: $0.entry.cycle, place: $0.entry.place, isUndone: $0.isUndone) },
                question: synced?.conflict.question))
        }
        installation = library.installation
        skipForwardMs = try await library.settings().skipForwardMs
        (isReady, isPlaying, isSyncing, needsConfirmation) = (sync.isReady, player.isPlaying, sync.isSyncing, sync.needsConfirmation)
        questions = sync.questions.count
        notice = sync.notice.map { "\($0)" }
        phonePlace = sync.phone?.place
    }
}

Thread.detachNewThread {
    let done = DispatchSemaphore(value: 0)
    while let line = readLine() {
        Task { @MainActor in
            do { try await run(line) } catch { print("ERROR \(error)") }
            done.signal()
        }
        done.wait()
    }
    exit(0)
}
print("READY \(port)")
try await Task.sleep(for: .seconds(Int32.max))
