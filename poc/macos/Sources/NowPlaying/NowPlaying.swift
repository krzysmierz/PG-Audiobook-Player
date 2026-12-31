import Foundation

/// What the system surfaces show. It changes only when time alone no longer explains the position,
/// so neither the widget nor the mini player needs regular updates.
public struct NowPlaying: Codable, Equatable, Sendable {
    public var title: String
    public var track: Int
    public var trackCount: Int
    public var positionMs: Int64?
    public var durationMs: Int64?
    public var ratePercent: Int
    public var isPlaying: Bool
    public var at: Date

    public init(
        title: String, track: Int, trackCount: Int, positionMs: Int64?, durationMs: Int64?, ratePercent: Int,
        isPlaying: Bool, at: Date
    ) {
        self.title = title
        self.track = track
        self.trackCount = trackCount
        self.positionMs = positionMs
        self.durationMs = durationMs
        self.ratePercent = ratePercent
        self.isPlaying = isPlaying
        self.at = at
    }

    public func positionMs(at date: Date) -> Int64? {
        guard let positionMs else { return nil }
        guard isPlaying else { return positionMs }
        let moved = positionMs + Int64(max(0, date.timeIntervalSince(at)) * 10 * Double(ratePercent))
        return min(moved, max(positionMs, durationMs ?? .max))
    }

    public func progress(at date: Date) -> Double? {
        guard let position = positionMs(at: date), let durationMs, durationMs > 0 else { return nil }
        return min(1, Double(position) / Double(durationMs))
    }

    /// Listening time to the end of the book. A system timer runs only at the pace of the clock, so it cannot show the place.
    public var remaining: Duration? {
        guard let positionMs, let durationMs, ratePercent > 0 else { return nil }
        return .milliseconds(max(0, durationMs - positionMs) * 100 / Int64(ratePercent))
    }

    /// When the book would have started and will end at the current speed. The system draws the progress from it.
    public var span: ClosedRange<Date>? {
        guard isPlaying, ratePercent > 0, let positionMs, let durationMs, positionMs < durationMs else { return nil }
        let perSecond = Double(ratePercent) * 10
        return at.addingTimeInterval(-Double(positionMs) / perSecond)...at.addingTimeInterval(
            Double(durationMs - positionMs) / perSecond)
    }

    /// Whether `earlier` still tells the truth now. Playback drifts from the wall clock while it starts and changes files.
    public func continues(_ earlier: NowPlaying) -> Bool {
        var expected = earlier
        expected.positionMs = positionMs
        expected.at = at
        guard expected == self else { return false }
        guard let positionMs, let predicted = earlier.positionMs(at: at) else { return true }
        return abs(positionMs - predicted) <= 1_000
    }

    /// The app died without a word, so nothing plays any more.
    public func stopped() -> NowPlaying {
        var stopped = self
        stopped.isPlaying = false
        return stopped
    }
}

/// The copy for tests has its own name, so it never touches the data of the user's app.
public enum AppData {
    public static let name = Bundle.main.object(forInfoDictionaryKey: "PocDataFolder") as? String ?? "PG Audiobook PoC"

    /// The widget is sandboxed, so its own Application Support is another folder.
    public static let folder: URL = {
        let home = getpwuid(getuid()).map { String(cString: $0.pointee.pw_dir) } ?? NSHomeDirectory()
        return URL(filePath: home).appending(path: "Library/Application Support/\(name)")
    }()

    public static let nowPlaying = folder.appending(path: "now-playing.json")
    public static let widgetKind = "now-playing"
}
