import AppKit
import Domain
import Media
import SwiftUI
import UniformTypeIdentifiers

@main
struct PocPlayerApp: App {
    @State private var engine = PlayerEngine(
        stateFile: URL.applicationSupportDirectory.appending(path: "PG Audiobook PoC/state.json"))
    @State private var phone = PhoneLink()

    var body: some Scene {
        Window("PG Audiobook PoC", id: "main") {
            VStack(alignment: .leading, spacing: 0) {
                PlayerView(engine: engine)
                if let sync = phone.sync, phone.server?.phone != nil {
                    TransferView(sync: sync, engine: engine).padding([.horizontal, .bottom], 24)
                }
                Divider()
                PhoneView(link: phone).padding(24)
                if let sync = phone.sync { SyncView(sync: sync, engine: engine).padding([.horizontal, .bottom], 24) }
            }
                .fixedSize()
                .task {
                    // Synchronization must not start with an empty library while the saved one is being read.
                    await engine.restore()
                    phone.start(player: engine)
                }
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in
                    if engine.isPlaying { engine.pause() } else { engine.save() }
                }
        }
        .windowResizability(.contentSize)
    }
}

struct PlayerView: View {
    let engine: PlayerEngine
    private let rates: [Float] = [0.5, 1, 1.1, 1.2, 1.25, 1.5, 1.75, 2, 3]

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Button("Wybierz pliki lub folder…", action: choose)
            if engine.isLoading { Text("Wczytywanie…").foregroundStyle(.secondary) }
            if engine.files.indices.contains(engine.position.track) {
                Text(engine.files[engine.position.track].lastPathComponent).font(.headline)
                Text("Plik \(engine.position.track + 1) z \(engine.files.count)")
                Text(verbatim: "W pliku: \(engine.position.offsetMs) ms")
                Text("Globalnie: \(engine.globalMs.map { "\($0) ms" } ?? "nieznane")")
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
