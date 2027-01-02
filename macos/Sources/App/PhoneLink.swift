import Domain
import Foundation
import Library
import Link
import Observation
import os

/// Keeps the door open for the phone beside playback, which works the same when this fails.
@MainActor @Observable final class PhoneLink {
    enum Problem { case key, port }

    private(set) var server: LinkServer?
    private(set) var problem: Problem?
    let sync: MacSync

    @ObservationIgnored private let folder: URL
    @ObservationIgnored private let port: UInt16

    init(folder: URL, port: UInt16, books: BookSync) {
        self.folder = folder
        self.port = port
        sync = MacSync(books: books)
    }

    private var keyFile: URL { folder.appending(path: "link-key.json") }
    private var phoneFile: URL { folder.appending(path: "phone.json") }

    var phoneName: String { server?.phone?.name ?? tr("phone") }
    var isPaired: Bool { server?.phone != nil }

    func start() {
        guard server == nil else { return }
        problem = nil
        var step = Problem.key
        do {
            let server = try LinkServer(identity: .stored(in: keyFile), file: phoneFile, name: Host.current().localizedName ?? "Mac")
            server.sync = sync
            step = .port
            try server.start(port: port)
            self.server = server
        } catch {
            Logger.app.error("The phone cannot connect: \(error)")
            problem = step
        }
    }

    func stop() {
        server?.stop()
        server = nil
    }

    func restart() {
        stop()
        start()
    }

    /// The way out when the key cannot be read, for example after the folder was copied from another Mac.
    func reset() {
        stop()
        for file in [keyFile, phoneFile] { try? FileManager.default.removeItem(at: file) }
        start()
    }

    /// Something that only the user can decide, or that keeps the phone away.
    var needsAttention: Bool { !sync.questions.isEmpty || server?.needsUpdate != nil || problem != nil || server?.listenError != nil }

    var status: String {
        if !isPaired { return tr("not_paired") }
        if !sync.questions.isEmpty { return tr("device_asks") }
        if sync.isReady { return tr(sync.phone?.playing == true ? "plays" : "connected") }
        return tr(sync.isConnected ? "exchanging" : "offline")
    }
}
