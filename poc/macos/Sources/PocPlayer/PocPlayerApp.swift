import AppKit
import Domain
import Media
import NowPlaying
import SwiftUI
import UniformTypeIdentifiers

@main
struct PocPlayerApp: App {
    @NSApplicationDelegateAdaptor private var delegate: AppDelegate
    @State private var engine: PlayerEngine
    @State private var phone = PhoneLink()
    @State private var feed: NowPlayingFeed
    @State private var miniPlayer: MiniPlayer
    @Environment(\.openWindow) private var openWindow

    init() {
        let engine = PlayerEngine(stateFile: AppData.folder.appending(path: "state.json"))
        let feed = NowPlayingFeed(engine: engine)
        _engine = State(initialValue: engine)
        _feed = State(initialValue: feed)
        _miniPlayer = State(initialValue: MiniPlayer(engine: engine, feed: feed))
    }

    var body: some Scene {
        Window("PG Audiobook PoC", id: "main") {
            VStack(alignment: .leading, spacing: 0) {
                PlayerView(engine: engine)
                MiniPlayerPicker(miniPlayer: miniPlayer).padding([.horizontal, .bottom], 24)
                if let sync = phone.sync, phone.server?.phone != nil {
                    TransferView(sync: sync, engine: engine).padding([.horizontal, .bottom], 24)
                }
                Divider()
                PhoneView(link: phone).padding(24)
                if let sync = phone.sync { SyncView(sync: sync, engine: engine).padding([.horizontal, .bottom], 24) }
            }
                .fixedSize()
                .onAppear(perform: start)
        }
        .windowResizability(.contentSize)
    }

    /// Once per process. A task of the view would end with the window and run again in the next one.
    private func start() {
        guard delegate.openMainWindow == nil else { return }
        let open = {
            openWindow(id: "main")
            NSApp.activate()
        }
        delegate.openMainWindow = open
        delegate.willTerminate = {
            if engine.isPlaying { engine.pause() } else { engine.save() }
            feed.publish()
        }
        Task {
            // Synchronization must not start with an empty library while the saved one is being read.
            await engine.restore()
            feed.start()
            miniPlayer.start(openMainWindow: open)
            phone.start(player: engine)
        }
    }
}

/// Closing the window leaves the book playing. The Dock icon opens the window again, and Cmd-Q ends the app.
final class AppDelegate: NSObject, NSApplicationDelegate {
    var openMainWindow: (() -> Void)?
    var willTerminate: (() -> Void)?

    // Not a view, because the window can be closed by then.
    func applicationWillTerminate(_ notification: Notification) { willTerminate?() }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    // The mini player counts as a visible window, so the system would not open the main one by itself.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        openMainWindow?()
        return openMainWindow == nil
    }
}

/// The position changes four times a second. SwiftUI lays out even a closed window, which cost most of the CPU time of playback.
private struct PositionView: View {
    let engine: PlayerEngine
    @State private var isVisible = false

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            if isVisible, engine.files.indices.contains(engine.position.track) {
                Text(engine.files[engine.position.track].lastPathComponent).font(.headline)
                Text("Plik \(engine.position.track + 1) z \(engine.files.count)")
                Text(verbatim: "W pliku: \(engine.position.offsetMs) ms")
                Text("Globalnie: \(engine.globalMs.map { "\($0) ms" } ?? "nieznane")")
            } else {
                // Keeps the height, so the window does not jump when it appears.
                Text(verbatim: " ").font(.headline)
                ForEach(0..<3, id: \.self) { _ in Text(verbatim: " ") }
            }
        }
        // A window that opens behind others sends no notification.
        .onAppear(perform: checkVisibility)
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didChangeOcclusionStateNotification)) { _ in
            checkVisibility()
        }
    }

    private func checkVisibility() {
        isVisible = NSApp.windows.contains { $0.identifier?.rawValue == "main" && $0.occlusionState.contains(.visible) }
    }
}

struct PlayerView: View {
    let engine: PlayerEngine
    private let rates: [Float] = [0.5, 1, 1.1, 1.2, 1.25, 1.5, 1.75, 2, 3]

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Button("Wybierz pliki lub folder…", action: choose)
            if engine.isLoading { Text("Wczytywanie…").foregroundStyle(.secondary) }
            if !engine.files.isEmpty {
                PositionView(engine: engine)
                HStack {
                    Button("−15 s") { Task { await engine.skip(byMs: -15_000) } }
                    Button(engine.isPlaying ? "Pauza" : "Odtwarzaj") {
                        if engine.isPlaying { engine.pause() } else { Task { await engine.play() } }
                    }
                    Button("+15 s") { Task { await engine.skip(byMs: 15_000) } }
                    Picker("Prędkość", selection: Binding(get: { engine.rate }, set: engine.setRate)) {
                        ForEach(rates, id: \.self) { Text("\($0.formatted())×").tag($0) }
                    }
                    .frame(width: 160)
                }
            } else {
                Text("Nie wybrano nagrania").foregroundStyle(.secondary)
            }
            if let error = engine.error { Text(error).foregroundStyle(.red) }
        }
        .monospacedDigit()
        .padding(24)
        .frame(minWidth: 460, alignment: .leading)
    }

    private func choose() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        panel.allowedContentTypes = [.audio, .folder]
        guard panel.runModal() == .OK else { return }
        let files = panel.urls.flatMap(audioFiles)
            .sorted { $0.path.localizedStandardCompare($1.path) == .orderedAscending }
        guard !files.isEmpty else { return }
        Task { await engine.open(files) }
    }

    private func audioFiles(in url: URL) -> [URL] {
        guard url.hasDirectoryPath else { return [url] }
        let contents = FileManager.default.enumerator(at: url, includingPropertiesForKeys: nil)
        return (contents?.compactMap { $0 as? URL } ?? [])
            .filter { UTType(filenameExtension: $0.pathExtension)?.conforms(to: .audio) == true }
    }
}
