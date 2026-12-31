import AppKit
import Media
import NowPlaying
import SwiftUI

/// Owns the panel beside the notch or the ordinary floating one.
@MainActor @Observable final class MiniPlayer {
    enum Place: String { case off, notch, floating }

    private(set) var place: Place
    private(set) var isPinned: Bool
    /// Checked at the start. Until then the window must not claim that there is none.
    private(set) var hasNotch = true
    @ObservationIgnored private let engine: PlayerEngine
    @ObservationIgnored private let feed: NowPlayingFeed
    @ObservationIgnored private var panel: NSPanel?
    @ObservationIgnored private var openMainWindow: (() -> Void)?

    init(engine: PlayerEngine, feed: NowPlayingFeed) {
        self.engine = engine
        self.feed = feed
        place = UserDefaults.standard.string(forKey: "miniPlayer").flatMap(Place.init) ?? .off
        isPinned = UserDefaults.standard.object(forKey: "miniPlayerPinned") as? Bool ?? true
    }

    func start(openMainWindow: @escaping () -> Void) {
        guard self.openMainWindow == nil else { return }
        self.openMainWindow = openMainWindow
        // Closing the lid or unplugging a display can take the notch away. The system moves a floating panel by itself.
        NotificationCenter.default.addObserver(
            forName: NSApplication.didChangeScreenParametersNotification, object: nil, queue: .main
        ) { [weak self] _ in MainActor.assumeIsolated { if self?.place == .notch { self?.show() } } }
        show()
    }

    func use(_ place: Place) {
        self.place = place
        UserDefaults.standard.set(place.rawValue, forKey: "miniPlayer")
        show()
    }

    func pin(_ isPinned: Bool) {
        self.isPinned = isPinned
        UserDefaults.standard.set(isPinned, forKey: "miniPlayerPinned")
        show()
    }

    private func show() {
        let notch = NSScreen.screens.lazy.compactMap(Notch.init).first
        hasNotch = notch != nil
        panel?.delegate = nil
        panel?.close()
        let controls = Controls(engine: engine, feed: feed) { [weak self] in self?.openMainWindow?() }
        panel = switch place {
        case .off: nil
        case .notch: notch.map { NotchPanel($0, controls: controls, feed: feed) } ?? floating(controls)
        case .floating: floating(controls)
        }
        panel?.orderFrontRegardless()
    }

    private func floating(_ controls: Controls) -> NSPanel {
        FloatingPanel(isPinned: isPinned, controls: controls) { [weak self] in self?.use(.off) }
    }
}

struct Notch {
    let frame: NSRect

    init?(_ screen: NSScreen) {
        guard let left = screen.auxiliaryTopLeftArea, let right = screen.auxiliaryTopRightArea, left.maxX < right.minX
        else { return nil }
        frame = NSRect(x: left.maxX, y: left.minY, width: right.minX - left.maxX, height: left.height)
    }
}

/// As wide as the notch with a thin progress line below it. Grows only under the pointer, so it covers no menus.
private final class NotchPanel: NSPanel {
    private static let line: CGFloat = 4
    private static let expandedSize = NSSize(width: 360, height: 104)
    private let notch: Notch
    private let controls: Controls
    private let feed: NowPlayingFeed
    private var isExpanded: Bool?

    init(_ notch: Notch, controls: Controls, feed: NowPlayingFeed) {
        self.notch = notch
        self.controls = controls
        self.feed = feed
        super.init(contentRect: .zero, styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
        isReleasedWhenClosed = false
        isOpaque = false
        backgroundColor = .clear
        hasShadow = false
        hidesOnDeactivate = false
        level = .statusBar
        collectionBehavior = [.canJoinAllSpaces, .stationary, .fullScreenAuxiliary, .ignoresCycle]
        let content = HoverView()
        content.hovers = { [weak self] in self?.expand($0) }
        contentView = content
        expand(false)
    }

    // Otherwise AppKit pushes the panel below the menu bar.
    override func constrainFrameRect(_ frameRect: NSRect, to screen: NSScreen?) -> NSRect { frameRect }

    private func expand(_ isExpanded: Bool) {
        // Growing under the pointer can report entering again, and a rebuilt view would drop a click in progress.
        guard isExpanded != self.isExpanded else { return }
        self.isExpanded = isExpanded
        let size = isExpanded
            ? NSSize(width: Self.expandedSize.width, height: notch.frame.height + Self.expandedSize.height)
            : NSSize(width: notch.frame.width, height: notch.frame.height + Self.line)
        setFrame(
            NSRect(x: notch.frame.midX - size.width / 2, y: notch.frame.maxY - size.height, width: size.width, height: size.height),
            display: false)
        let view = NSHostingView(rootView: NotchView(controls: controls, feed: feed, isExpanded: isExpanded, notchHeight: notch.frame.height))
        view.sizingOptions = []
        view.frame = NSRect(origin: .zero, size: size)
        view.autoresizingMask = [.width, .height]
        contentView?.subviews = [view]
        hasShadow = isExpanded
    }
}

/// SwiftUI reports hovering only in the active app.
private final class HoverView: NSView {
    var hovers: ((Bool) -> Void)?

    override func updateTrackingAreas() {
        trackingAreas.forEach(removeTrackingArea)
        addTrackingArea(NSTrackingArea(rect: .zero, options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect], owner: self))
        super.updateTrackingAreas()
    }

    override func mouseEntered(with event: NSEvent) { hovers?(true) }
    override func mouseExited(with event: NSEvent) { hovers?(false) }
}

private final class FloatingPanel: NSPanel, NSWindowDelegate {
    private let closed: () -> Void

    init(isPinned: Bool, controls: Controls, closed: @escaping () -> Void) {
        self.closed = closed
        super.init(
            contentRect: .zero, styleMask: [.titled, .closable, .utilityWindow, .nonactivatingPanel], backing: .buffered,
            defer: false)
        title = "Miniodtwarzacz"
        isReleasedWhenClosed = false
        hidesOnDeactivate = false
        isFloatingPanel = isPinned
        level = isPinned ? .floating : .normal
        collectionBehavior = isPinned ? [.canJoinAllSpaces, .fullScreenAuxiliary] : []
        contentView = NSHostingView(rootView: controls.padding(16).frame(width: 320))
        setContentSize(contentView!.fittingSize)
        center()
        setFrameAutosaveName("miniPlayer")
        delegate = self
    }

    // Only the close button asks. `windowWillClose` also comes when the app quits.
    func windowShouldClose(_ sender: NSWindow) -> Bool {
        closed()
        return false
    }
}

private struct NotchView: View {
    let controls: Controls
    let feed: NowPlayingFeed
    let isExpanded: Bool
    let notchHeight: CGFloat

    var body: some View {
        VStack(spacing: 0) {
            Color.black.frame(height: notchHeight)
            if isExpanded {
                controls.padding(.horizontal, 20).padding(.vertical, 12)
                Spacer(minLength: 0)
            } else {
                BookProgress(now: feed.now) { progress in
                    GeometryReader { area in Color.accentColor.frame(width: area.size.width * progress) }
                }
            }
        }
        .background(.black)
        .clipShape(UnevenRoundedRectangle(bottomLeadingRadius: isExpanded ? 18 : 0, bottomTrailingRadius: isExpanded ? 18 : 0))
        .environment(\.colorScheme, .dark)
    }
}

/// A pixel of a ten-hour book takes over a minute. `ProgressView(timerInterval:)` would redraw at the display's refresh rate.
private struct BookProgress<Bar: View>: View {
    let now: NowPlaying?
    @ViewBuilder let bar: (Double) -> Bar

    var body: some View {
        if let now, now.isPlaying {
            TimelineView(.periodic(from: .now, by: 30)) { context in bar(now.progress(at: context.date) ?? 0) }
        } else {
            bar(now?.progress(at: .now) ?? 0)
        }
    }
}

private struct Controls: View {
    let engine: PlayerEngine
    let feed: NowPlayingFeed
    let openMainWindow: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(feed.now?.title ?? "Nie wybrano nagrania").font(.headline).lineLimit(1)
                Spacer()
                Button(action: openMainWindow) {
                    Label("Otwórz okno", systemImage: "macwindow").labelStyle(.iconOnly).frame(width: 32, height: 24)
                        .contentShape(.rect)
                }
                .buttonStyle(.plain)
            }
            if let now = feed.now {
                BookProgress(now: now) { ProgressView(value: $0) }
                HStack(spacing: 8) {
                    control("Cofnij o 15 s", "gobackward.15") { Task { await engine.skip(byMs: -15_000) } }
                    control(engine.isPlaying ? "Pauza" : "Odtwarzaj", engine.isPlaying ? "pause.fill" : "play.fill") {
                        if engine.isPlaying { engine.pause() } else { Task { await engine.play() } }
                    }
                    control("Przewiń o 15 s", "goforward.15") { Task { await engine.skip(byMs: 15_000) } }
                }
                .buttonStyle(.plain).font(.title2)
                .frame(maxWidth: .infinity)
            }
        }
    }

    private func control(_ name: LocalizedStringKey, _ image: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            // The glyph alone is too small to hit.
            Label(name, systemImage: image).labelStyle(.iconOnly).frame(width: 52, height: 32).contentShape(.rect)
        }
    }
}

struct MiniPlayerPicker: View {
    let miniPlayer: MiniPlayer

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Picker("Miniodtwarzacz", selection: Binding(get: { miniPlayer.place }, set: miniPlayer.use)) {
                Text("Wyłączony").tag(MiniPlayer.Place.off)
                Text("Przy notchu").tag(MiniPlayer.Place.notch)
                Text("Pływający").tag(MiniPlayer.Place.floating)
            }
            .frame(width: 280)
            if miniPlayer.place == .notch, !miniPlayer.hasNotch {
                Text("Żaden ekran nie ma teraz notcha, więc miniodtwarzacz jest pływający.").font(.callout).foregroundStyle(.secondary)
            }
            if miniPlayer.place == .floating || miniPlayer.place == .notch && !miniPlayer.hasNotch {
                Toggle("Zawsze na wierzchu", isOn: Binding(get: { miniPlayer.isPinned }, set: miniPlayer.pin))
            }
        }
    }
}
