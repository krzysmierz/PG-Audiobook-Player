import AppKit
import Domain
import SwiftUI

/// The colors of the accepted mockup.
extension Color {
    static let ink = dynamic(0x17202E, 0xF2F3F5)
    static let sub = dynamic(0x5E6876, 0xB1BAC8)
    static let line = dynamic(0xDDE1E6, 0x363B44)
    static let page = dynamic(0xFCFCFC, 0x16191D)
    static let panel = dynamic(0xF3F4F6, 0x1F2329)
    static let brand = dynamic(0x2456B8, 0xA6C5FF)
    static let tint = dynamic(0xE6EEFE, 0x213659)
    static let onBrand = dynamic(0xFFFFFF, 0x102447)
    static let rail = dynamic(0xD4D9E1, 0x454D58)
    static let warn = dynamic(0xA34015, 0xFFBA8D)

    private static func dynamic(_ light: Int, _ dark: Int) -> Color {
        func color(_ hex: Int) -> NSColor {
            NSColor(
                srgbRed: CGFloat(hex >> 16 & 255) / 255, green: CGFloat(hex >> 8 & 255) / 255, blue: CGFloat(hex & 255) / 255, alpha: 1)
        }
        return Color(nsColor: NSColor(name: nil) { color($0.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light) })
    }
}

struct CoverView: View {
    let model: AppModel
    let hash: String?
    let size: CGFloat
    @Environment(\.displayScale) private var scale
    @State private var shown: (hash: String, image: NSImage)?

    var body: some View {
        ZStack {
            if let shown, shown.hash == hash {
                Image(nsImage: shown.image).resizable().aspectRatio(contentMode: .fill)
            } else {
                Color.panel
                Image(systemName: "book.closed").font(.system(size: size * 0.3)).foregroundStyle(Color.sub)
            }
        }
        .frame(width: size, height: size)
        .clipShape(.rect(cornerRadius: 8))
        .accessibilityHidden(true)
        .task(id: hash) {
            guard let hash, let image = await model.cover(hash, side: Int(size * scale)) else { return }
            shown = (hash, image)
        }
    }
}

/// Redraws its content twice a second, only while the book plays in a visible window.
struct LivePlace<Content: View>: View {
    private struct Key: Equatable {
        let book: Int64?
        let isLive: Bool
    }

    let model: AppModel
    @ViewBuilder let content: (TrackPosition) -> Content
    @State private var tick = 0

    var body: some View {
        let state = model.player.state
        // `place` is not observed. The saved listening changes with every jump and pause.
        _ = (tick, state.listening)
        return content(model.player.place).task(id: Key(book: state.book?.id, isLive: state.isPlaying && model.isVisible)) {
            while !Task.isCancelled, model.player.state.isPlaying, model.isVisible {
                tick += 1
                try? await Task.sleep(for: .milliseconds(500))
            }
        }
    }
}

struct ProgressLine: View {
    let share: Double

    var body: some View {
        GeometryReader { area in
            Capsule().fill(Color.rail)
            Capsule().fill(Color.brand).frame(width: area.size.width * min(1, max(0, share)))
        }
        .frame(height: 4)
        .accessibilityHidden(true)
    }
}

struct IconButton: View {
    let name: String
    let image: String
    var size: CGFloat = 16
    var area: CGFloat = 36
    var color = Color.ink
    var background = Color.clear
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: image).font(.system(size: size)).foregroundStyle(color).frame(width: area, height: area).background(background, in: .circle)
                .contentShape(.circle)
        }
        .buttonStyle(.plain)
        .help(name)
        .accessibilityLabel(name)
    }
}

struct LinkButton: View {
    let name: String
    let action: () -> Void

    var body: some View {
        Button(name, action: action).buttonStyle(.plain).fontWeight(.medium).foregroundStyle(Color.brand)
    }
}

/// A full-width answer in a dialog.
struct AnswerButton: View {
    enum Kind { case primary, secondary, danger }

    let name: String
    var kind = Kind.primary
    let action: () -> Void

    var body: some View {
        let label = Text(name).frame(maxWidth: .infinity)
        if kind == .primary {
            Button(action: action) { label }.buttonStyle(FilledStyle()).keyboardShortcut(.defaultAction)
        } else {
            Button(action: action) { label.foregroundStyle(kind == .danger ? Color.warn : .ink) }
        }
    }
}

/// Keeps its colors in a window in the background, where the system style turns white.
private struct FilledStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.fontWeight(.medium).foregroundStyle(Color.onBrand).padding(.vertical, 6)
            .background(Color.brand.opacity(configuration.isPressed ? 0.8 : 1), in: .rect(cornerRadius: 7)).contentShape(.rect)
    }
}

/// An answer that needs an explanation.
struct Choice: View {
    let title: String
    let text: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).fontWeight(.medium).foregroundStyle(Color.ink)
                    Text(text).font(.callout).foregroundStyle(Color.sub)
                }
                Spacer()
                Image(systemName: "chevron.right").foregroundStyle(Color.sub)
            }
            .padding(12).background(Color.panel, in: .rect(cornerRadius: 8)).contentShape(.rect)
        }
        .buttonStyle(.plain)
    }
}

/// Opens something more and shows its current value.
struct ValueRow: View {
    let name: String
    var value = ""
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                Text(name).foregroundStyle(Color.ink)
                Spacer()
                Text(value).foregroundStyle(Color.sub)
                Image(systemName: "chevron.right").foregroundStyle(Color.sub)
            }
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
    }
}

/// A name with its value.
struct FactRow: View {
    let name, value: String

    var body: some View {
        HStack {
            Text(name).foregroundStyle(Color.sub)
            Spacer()
            Text(value).foregroundStyle(Color.ink).monospacedDigit().multilineTextAlignment(.trailing)
        }
        .accessibilityElement(children: .combine)
    }
}

struct Paragraph: View {
    let text: String
    var isWarning = false

    init(_ text: String, isWarning: Bool = false) {
        self.text = text
        self.isWarning = isWarning
    }

    var body: some View { Text(text).foregroundStyle(isWarning ? Color.warn : Color.sub).fixedSize(horizontal: false, vertical: true) }
}

/// A dialog must not stop the app from quitting, or the Mac from shutting down.
struct QuittableSheet: NSViewRepresentable {
    private final class Probe: NSView {
        override func viewDidMoveToWindow() { window?.preventsApplicationTerminationWhenModal = false }
    }

    func makeNSView(context: Context) -> NSView { Probe() }
    func updateNSView(_ view: NSView, context: Context) {}
}
