import AppKit
import NowPlaying
import SwiftUI
import WidgetKit

@main struct PocWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: AppData.widgetKind, provider: Provider()) { entry in
            BookView(now: entry.now).containerBackground(.background, for: .widget)
        }
        .configurationDisplayName("Teraz słuchane")
        .description("Książka otwarta na tym Macu i postęp słuchania.")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

private struct Entry: TimelineEntry {
    let date: Date
    let now: NowPlaying?
}

private struct Provider: TimelineProvider {
    func placeholder(in context: Context) -> Entry { Entry(date: .now, now: nil) }

    func getSnapshot(in context: Context, completion: @escaping (Entry) -> Void) { completion(entry()) }

    func getTimeline(in context: Context, completion: @escaping (Timeline<Entry>) -> Void) {
        let entry = entry()
        guard let now = entry.now, now.isPlaying else { return completion(Timeline(entries: [entry], policy: .never)) }
        // The app reports every change itself. This only catches an app that died while playing.
        completion(Timeline(entries: [entry], policy: .after(.now.addingTimeInterval(15 * 60))))
    }

    private func entry() -> Entry {
        let now = (try? Data(contentsOf: AppData.nowPlaying)).flatMap { try? JSONDecoder().decode(NowPlaying.self, from: $0) }
        let app = Bundle.main.bundleIdentifier.map { $0.replacing(/\.widget$/, with: "") } ?? ""
        let isRunning = !NSRunningApplication.runningApplications(withBundleIdentifier: app).isEmpty
        return Entry(date: .now, now: isRunning ? now : now?.stopped())
    }
}

private struct BookView: View {
    let now: NowPlaying?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let now {
                Label(now.isPlaying ? "Gra na tym Macu" : "Zatrzymane", systemImage: now.isPlaying ? "play.fill" : "pause.fill")
                    .font(.caption).foregroundStyle(.secondary)
                Text(now.title).font(.headline).lineLimit(2)
                Spacer(minLength: 0)
                Text("Plik \(now.track + 1) z \(now.trackCount)").font(.caption).foregroundStyle(.secondary)
                if let span = now.span {
                    ProgressView(timerInterval: span, countsDown: false, label: EmptyView.init) {
                        Text("Zostało \(Text(timerInterval: span, countsDown: true))")
                    }
                } else if let progress = now.progress(at: now.at), let left = now.remaining {
                    ProgressView(value: progress, label: EmptyView.init) {
                        Text("Zostało \(Text(left, format: .time(pattern: left < .seconds(3600) ? .minuteSecond : .hourMinuteSecond)))")
                    }
                }
            } else {
                Text("Nie wybrano nagrania").foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }
}
