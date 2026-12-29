// Test tool for POC-03 to POC-05. Runs the Mac side of the link with a temporary key and a simulated player, for the
// Kotlin tests and for a phone.
//
//   PairProbe <port> <file> [lan]   "lan" refuses this Mac's loopback, as the app does. Commands, one per line:
//     offer          new code, prints CODE and LINK
//     advance <s>    moves the pairing clock forward
//     unpair         the same as "Odłącz urządzenie"
//     restart        new server with the same key and saved phone
//     state          prints STATE <paired|none> <connected|offline>
//   Synchronization, where a file hash is any text:
//     open <h1,h2>   opens a book with these files, 1 h each
//     seek <track> <ms>, listen <ms>, play, pause, rate <percent>, cycle, undo
//     files <unknown|known>   as after a restart, while the files are checked again
//     disk <ok|full>
//     sync, confirm, cancel, answer <mac|phone>
//   Transfer, where "play" above starts at once and "press" is the play button:
//     press, transfer, stop-transfer, disturb
//     refuse <reason|none>         what this Mac answers to PREPARE and START
//     sound <ok|none|hold>, grow   whether the position advances after START
//     checks <hold|skip|answer>    before PREPARE and START: new ones wait, new ones finish at once again, the waiting ones finish
//     crash                        the app is killed and opened again
//     new            a new installation with the same data, as after restoring a copy
//     show           prints the record and the visible state as JSON
import Domain
import Foundation
import Link

setvbuf(stdout, nil, _IOLBF, 0)
let port: UInt16 = CommandLine.arguments.dropFirst().first.flatMap { UInt16($0) } ?? 47820
let file = CommandLine.arguments.dropFirst(2).first.map { URL(filePath: $0) }
    ?? URL.temporaryDirectory.appending(path: "PairProbe-\(UUID().uuidString).json")
let identity = try MacIdentity.temporary()
var shift = Duration.zero
let player = SimulatedPlayer()
var sync = MacSync(player: player) { .now + shift }

@MainActor func makeServer() async throws -> LinkServer {
    let server = try LinkServer(identity: identity, file: file, name: "PairProbe", allowsLoopback: !CommandLine.arguments.contains("lan")) { .now + shift }
    server.sync = sync
    try server.start(port: port)
    while !server.isListening, server.listenError == nil { try await Task.sleep(for: .milliseconds(10)) }
    if let error = server.listenError { print("ERROR \(error)") }
    return server
}

var server = try await makeServer()
var lateChecks: [@MainActor () -> Void] = []

@MainActor func run(_ line: String) async throws {
    let words = line.split(separator: " ")
    switch words.first {
    case "offer":
        server.addPhone()
        print(server.offer.map { "CODE \($0.code.grouped) LINK \($0.link)" } ?? "REFUSED")
    case "advance":
        shift += .milliseconds(Int(Double(words[1])! * 1000))
        sync.transfer.tick()
        print("OK")
    case "unpair":
        server.unpair()
        print("OK")
    case "restart":
        server.stop()
        try await Task.sleep(for: .milliseconds(200)) // The old listener releases the port a moment later.
        server = try await makeServer()
        print("OK")
    case "state":
        print("STATE \(server.phone.map { "paired \($0.name ?? "-")" } ?? "none") \(server.isConnected ? "connected" : "offline")")
    case "open":
        player.open(words[1].split(separator: ",").map { simulatedHash(String($0)) })
        print("OK")
    case "press": player.press(); print("OK")
    case "transfer": sync.transfer.handOver(); print("OK")
    case "stop-transfer": sync.transfer.cancel(); print("OK")
    case "disturb": player.onChange?(.disturbed); print("OK")
    case "refuse": player.refusal = SyncRefusal(rawValue: String(words[1])); print("OK")
    case "sound": player.hasSound = ["ok": true, "none": false][words[1]]; print("OK")
    case "grow": player.grow(); print("OK")
    case "checks":
        if words[1] == "hold" { player.holdChecks() }
        if words[1] == "skip" { lateChecks = player.answerChecks() }
        if words[1] == "answer" { for check in lateChecks { check() } }
        print("OK")
    case "crash":
        server.stop()
        player.crash()
        sync = MacSync(player: player) { .now + shift }
        try await Task.sleep(for: .milliseconds(200))
        server = try await makeServer()
        print("OK")
    case "seek":
        player.seek(to: TrackPosition(track: Int(words[1])!, offsetMs: Int64(words[2])!))
        print("OK")
    case "listen":
        player.listen(Int64(words[1])!)
        print("OK")
    case "play": player.play(); print("OK")
    case "pause": player.pause(); print("OK")
    case "rate": player.setRate(Int(words[1])!); print("OK")
    case "cycle": player.edit { $0.startCycle(UUID().uuidString, by: $1, nowMs: 0) }; print("OK")
    case "undo": player.edit { $0.undo(by: $1, nowMs: 0) }; print("OK")
    case "files":
        if words[1] == "unknown" { player.startRecognizing() } else { player.recognize() }
        print("OK")
    case "disk": player.isDiskFull = words[1] == "full"; print("OK")
    case "sync": sync.sync(); print("OK")
    case "confirm": sync.confirm(); print("OK")
    case "cancel": sync.cancel(); print("OK")
    case "answer":
        if let question = sync.questions.first { sync.answer(question.id, with: Side(rawValue: String(words[1]))!) }
        print("OK")
    case "new": player.becomeNewInstallation(); print("OK")
    case "show":
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        print(String(decoding: try encoder.encode(Shown(player, sync)), as: UTF8.self))
    default: print("UNKNOWN \(line)")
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
