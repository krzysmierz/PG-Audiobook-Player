// POC-06 measurement tool. Plain text without authentication, so it must never carry user data (D-05).
//
//   LanProbe 1:PING 4:PLAY 57:NOTIFY   sends each command to every connected phone app at the given minute
//                                      and exits a minute after the last one
//   LanProbe                           only listens, for wake attempts started on the phone
import AVFoundation
import Foundation
import IOKit.pwr_mgt
import Network

let port: UInt16 = 47810
let clock = ContinuousClock()

func log(_ message: String) {
    let time = Date.now.formatted(.verbatim(
        "\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits):\(second: .twoDigits).\(secondFraction: .fractional(3))",
        locale: Locale(identifier: "pl_PL"), timeZone: .current, calendar: .current))
    FileHandle.standardOutput.write(Data("\(time) \(message)\n".utf8))
}

func errorText() -> String { String(cString: strerror(errno)) }

func listen(on port: UInt16) throws -> Int32 {
    let descriptor = socket(AF_INET, SOCK_STREAM, 0)
    var reuse: Int32 = 1
    setsockopt(descriptor, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
    var address = sockaddr_in()
    address.sin_family = sa_family_t(AF_INET)
    address.sin_port = port.bigEndian
    let bound = withUnsafePointer(to: &address) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(descriptor, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
    }
    guard bound == 0, Darwin.listen(descriptor, 16) == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
    return descriptor
}

func requestFullWake() {
    var assertion = IOPMAssertionID(0)
    let declared = IOPMAssertionDeclareUserActivity("LanProbe" as CFString, kIOPMUserActiveLocal, &assertion)
    log("Prośba o pełne wybudzenie: \(declared == kIOReturnSuccess ? "przyjęta" : "błąd \(declared)")")
}

@MainActor final class Phone {
    var name = "?"
    private let socket: Int32
    private let reader: DispatchSourceRead
    private let onClose: (Phone) -> Void
    private var buffer = Data()
    private var sent: [String: ContinuousClock.Instant] = [:]

    init(_ socket: Int32, onClose: @escaping (Phone) -> Void) {
        self.socket = socket
        self.onClose = onClose
        reader = DispatchSource.makeReadSource(fileDescriptor: socket, queue: .main)
        reader.setEventHandler { MainActor.assumeIsolated { self.receive() } }
        reader.setCancelHandler { Darwin.close(socket) }
        reader.resume()
    }

    func send(_ command: String, id: String) {
        sent[id] = clock.now
        write("\(command) \(id)")
        log("→ \(name) \(command) id=\(id)")
        Task {
            try? await Task.sleep(for: .seconds(30))
            if sent[id] != nil { log("✗ \(name) id=\(id): brak odpowiedzi przez 30 s") }
        }
    }

    private func write(_ line: String) {
        let data = Array("\(line)\n".utf8)
        if Darwin.send(socket, data, data.count, 0) != data.count { log("✗ \(name) wysyłanie: \(errorText())") }
    }

    private func receive() {
        var chunk = [UInt8](repeating: 0, count: 4096)
        let count = recv(socket, &chunk, chunk.count, 0)
        guard count > 0 else {
            log("✗ \(name) rozłączono\(count < 0 ? ": \(errorText())" : "")")
            reader.cancel()
            return onClose(self)
        }
        buffer.append(contentsOf: chunk[..<count])
        while let end = buffer.firstIndex(of: 10) {
            handle(String(decoding: buffer[..<end], as: UTF8.self))
            buffer = Data(buffer[(end + 1)...])
        }
    }

    private func handle(_ line: String) {
        let id = line.split(separator: " ").first { $0.hasPrefix("id=") }.map { String($0.dropFirst(3)) }
        let delay = id.flatMap { sent.removeValue(forKey: $0) }.map { " [\(($0.duration(to: clock.now)) / .milliseconds(1)) ms]" }
        if line.hasPrefix("HELLO ") { name = String(line.dropFirst(6)) }
        log("← \(name) \(line)\(delay ?? "")")
        if line.hasPrefix("WAKE ") {
            name = "wybudzanie"
            playSilence { self.write($0) }
        }
    }
}

/// Checks whether audio really advances right after a wake. A magic packet causes only a dark wake, in which
/// starting audio blocked until the user touched the Mac, so `requestFullWake` must come first.
@MainActor func playSilence(report: @escaping (String) -> Void) {
    let format = AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 1)!
    let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 44100 * 3)!
    buffer.frameLength = buffer.frameCapacity
    let engine = AVAudioEngine()
    let node = AVAudioPlayerNode()
    engine.attach(node)
    engine.connect(node, to: engine.mainMixerNode, format: format)
    let began = clock.now
    do {
        try engine.start()
        log("Silnik audio gotowy po \(began.duration(to: clock.now) / .milliseconds(1)) ms")
    } catch {
        log("Dźwięk po wybudzeniu: \(error)")
        return report("AUDIO błąd")
    }
    node.scheduleBuffer(buffer, at: nil, options: .loops, completionHandler: nil)
    node.play()
    let played = { (node.lastRenderTime.flatMap { node.playerTime(forNodeTime: $0) }?.sampleTime ?? 0) * 1000 / 44100 }
    DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
        log("Dźwięk po wybudzeniu: \(played()) ms w 2 s")
        report("AUDIO \(played()) ms w 2 s")
    }
    // With the lid closed the Mac fell asleep again 10 s after waking, so check longer playback too.
    var awake = IOPMAssertionID(0)
    let prevented = IOPMAssertionCreateWithName(
        kIOPMAssertionTypePreventSystemSleep as CFString, IOPMAssertionLevel(kIOPMAssertionLevelOn), "LanProbe" as CFString, &awake)
    log("Blokada usypiania: \(prevented == kIOReturnSuccess ? "przyjęta" : "błąd \(prevented)")")
    for second in stride(from: 5, through: 40, by: 5) {
        DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(second)) {
            log("Dźwięk po \(second) s: \(played()) ms, silnik \(engine.isRunning ? "działa" : "zatrzymany")")
            guard second == 40 else { return }
            engine.stop()
            IOPMAssertionRelease(awake)
        }
    }
}

let plan = CommandLine.arguments.dropFirst().map { argument -> (Double, String) in
    let parts = argument.split(separator: ":", maxSplits: 1)
    guard parts.count == 2, let minute = Double(parts[0]) else {
        fatalError("Oczekiwano minuta:POLECENIE, podano \(argument)")
    }
    return (minute, String(parts[1]))
}

signal(SIGPIPE, SIG_IGN)
var phones: [Phone] = []
let listening = try listen(on: port)
// A network filter such as Little Snitch can hold an accepted connection until the user answers its prompt.
// It asks again after every rebuild, so connect once from the phone before measuring.
let acceptor = Thread {
    while true {
        let accepted = accept(listening, nil, nil)
        guard accepted >= 0 else {
            log("✗ accept: \(errorText())")
            Thread.sleep(forTimeInterval: 1)
            continue
        }
        log("Przyjęto połączenie")
        requestFullWake()
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                phones.append(Phone(accepted) { closed in phones.removeAll { $0 === closed } })
            }
        }
    }
}
acceptor.qualityOfService = .userInteractive
acceptor.start()

// Reports when the main queue runs again after a sleep or any other stall.
var lastBeat = clock.now
let heartbeat = DispatchSource.makeTimerSource(queue: .main)
heartbeat.schedule(deadline: .now() + 1, repeating: 1)
heartbeat.setEventHandler {
    MainActor.assumeIsolated {
        let pause = lastBeat.duration(to: clock.now) / .seconds(1)
        if pause > 3 { log("Główny wątek wznowiony po \(Int(pause)) s") }
        lastBeat = clock.now
    }
}
heartbeat.resume()
log("Nasłuch: gniazdo \(port)")

// Lets the phone check Network.framework next to the plain socket.
var compared: [NWConnection] = []
let comparison = try NWListener(using: .tcp, on: NWEndpoint.Port(rawValue: port + 1)!)
comparison.stateUpdateHandler = { state in MainActor.assumeIsolated { log("NWListener \(port + 1): \(state)") } }
comparison.newConnectionHandler = { connection in
    MainActor.assumeIsolated {
        compared.append(connection)
        connection.stateUpdateHandler = { state in MainActor.assumeIsolated { log("NWListener połączenie: \(state)") } }
        connection.start(queue: .main)
    }
}
comparison.start(queue: .main)

let start = clock.now
for (index, (minute, command)) in plan.enumerated() {
    Task { @MainActor in
        try? await clock.sleep(until: start + .seconds(minute * 60))
        log("Minuta \(minute): \(command), połączone: \(phones.map(\.name))")
        for phone in phones { phone.send(command, id: String(index + 1)) }
    }
}
if let last = plan.map(\.0).max() {
    Task { @MainActor in
        try? await clock.sleep(until: start + .seconds(last * 60 + 60))
        log("Koniec planu")
        exit(0)
    }
}
RunLoop.main.run()
