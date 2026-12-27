// POC-03 test tool. Runs the Mac side of pairing with a temporary key, for the Kotlin tests and for a phone.
//
//   PairProbe <port> <file> [lan]   "lan" refuses this Mac's loopback, as the app does. Commands, one per line:
//     offer          new code, prints CODE and LINK
//     advance <s>    moves the pairing clock forward
//     unpair         the same as "Odłącz urządzenie"
//     restart        new server with the same key and saved phone
//     state          prints STATE <paired|none> <connected|offline>
import Domain
import Foundation
import Link

setvbuf(stdout, nil, _IOLBF, 0)
let port: UInt16 = CommandLine.arguments.dropFirst().first.flatMap { UInt16($0) } ?? 47820
let file = CommandLine.arguments.dropFirst(2).first.map { URL(filePath: $0) }
    ?? URL.temporaryDirectory.appending(path: "PairProbe-\(UUID().uuidString).json")
let identity = try MacIdentity.temporary()
var shift = Duration.zero

@MainActor func makeServer() async throws -> LinkServer {
    let server = try LinkServer(identity: identity, file: file, name: "PairProbe", allowsLoopback: !CommandLine.arguments.contains("lan")) { .now + shift }
    try server.start(port: port)
    while !server.isListening, server.listenError == nil { try await Task.sleep(for: .milliseconds(10)) }
    if let error = server.listenError { print("ERROR \(error)") }
    return server
}

var server = try await makeServer()

@MainActor func run(_ line: String) async throws {
    let words = line.split(separator: " ")
    switch words.first {
    case "offer":
        server.addPhone()
        print(server.offer.map { "CODE \($0.code.grouped) LINK \($0.link)" } ?? "REFUSED")
    case "advance":
        shift += .seconds(Int(words[1])!)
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
