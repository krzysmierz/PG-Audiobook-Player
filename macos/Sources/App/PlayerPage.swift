import Domain
import Media
import SwiftUI

private let worthReturningMs: Int64 = 60_000

struct PlayerPage: View {
    let navigation: Navigation
    @State private var preview: TrackPosition?

    private var model: AppModel { navigation.model }
    private var player: BookPlayer { navigation.player }

    var body: some View {
        if let book = player.state.book {
            ScrollView {
                VStack(spacing: 0) {
                    if model.local.showsCovers { CoverView(model: model, hash: book.coverHash, size: 232) }
                    Button { navigation.dialog = .details(book.id) } label: {
                        VStack(spacing: 2) {
                            Text(book.title).font(.system(size: 26, weight: .semibold)).foregroundStyle(Color.ink).lineLimit(3)
                            if let author = book.author { Text(author).font(.system(size: 16)).foregroundStyle(Color.sub) }
                        }
                        .multilineTextAlignment(.center).contentShape(.rect)
                    }
                    .buttonStyle(.plain).help(tr("book_details")).padding(.top, 12).padding(.bottom, 8)
                    LivePlace(model: model) { controls(book, preview ?? $0) }
                    PhoneRow(navigation: navigation).padding(.top, 16)
                }
                .frame(maxWidth: 432).padding(24).frame(maxWidth: .infinity)
            }
            .onChange(of: book.id) { preview = nil }
        } else {
            VStack(spacing: 16) {
                Image(systemName: "headphones").font(.system(size: 40)).foregroundStyle(Color.sub)
                Paragraph(tr("no_book"))
                AnswerButton(name: tr("open_library")) { navigation.page = .library(.all) }.frame(width: 240)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    @ViewBuilder private func controls(_ book: Book, _ place: TrackPosition) -> some View {
        let durations = player.durationsMs
        let part = BookPart(book, durations, place)
        let percent = player.state.listening?.ratePercent ?? 100
        HStack {
            Image(systemName: "list.bullet").foregroundStyle(Color.ink).accessibilityHidden(true)
            Text(part.name).fontWeight(.medium).foregroundStyle(Color.ink).lineLimit(1)
            Spacer()
            Button(rate(percent)) { navigation.dialog = .speed }.controlSize(.large).help(tr("speed"))
        }
        Timeline(
            name: tr("chapter"), valueMs: distanceMs(part.from, place, durations) ?? 0, lengthMs: part.lengthMs, isPreview: preview != nil
        ) { ms in navigation.jump(to: ms == 0 ? part.from : skipTarget(durations, from: part.from, byMs: ms) ?? part.from) }
        transport(durations)
        wholeBook(book, durations, place, percent)
    }

    private func transport(_ durations: [Int64?]) -> some View {
        HStack {
            IconButton(name: tr("previous_chapter"), image: "backward.end.fill", size: 20, area: 48, action: player.previousChapter)
            Spacer()
            SkipButton(player: player, direction: -1, stepMs: model.settings.skipBackMs, preview: $preview)
            Spacer()
            IconButton(
                name: tr(player.state.isPlaying ? "pause" : "play"), image: player.state.isPlaying ? "pause.fill" : "play.fill", size: 26, area: 64,
                color: .onBrand, background: .brand, action: navigation.togglePlay)
            Spacer()
            SkipButton(player: player, direction: 1, stepMs: model.settings.skipForwardMs, preview: $preview)
            Spacer()
            IconButton(name: tr("next_chapter"), image: "forward.end.fill", size: 20, area: 48, action: player.nextChapter)
                .disabled(player.nextChapterStart == nil).opacity(player.nextChapterStart == nil ? 0.4 : 1)
        }
        .padding(.horizontal, 28).padding(.vertical, 12)
    }

    @ViewBuilder private func wholeBook(_ book: Book, _ durations: [Int64?], _ place: TrackPosition, _ percent: Int) -> some View {
        let length = bookEnd(durations)
        let global = globalPosition(durations, place)
        HStack {
            Text(tr("whole_book")).fontWeight(.medium).foregroundStyle(Color.ink)
            Spacer()
            if let length, let global {
                Text(tr("left", duration(max(0, length - global) * 100 / Int64(percent)))).foregroundStyle(Color.sub)
            } else {
                Text(tr("length_unknown")).foregroundStyle(Color.sub)
            }
        }
        if let length, let global {
            let furthest = player.state.listening.flatMap { globalPosition(durations, $0.furthest) } ?? 0
            let needsConfirmation = player.state.needsConfirmation
            Timeline(
                name: tr("whole_book"), valueMs: global, lengthMs: length,
                marks: book.chapterStarts.dropFirst().compactMap { globalPosition(durations, $0) }.map { Double($0) / Double(max(1, length)) },
                furthest: furthest > global || needsConfirmation ? Double(furthest) / Double(max(1, length)) : nil, isPreview: preview != nil
            ) {
                if needsConfirmation {
                    LinkButton(name: tr("accept_progress")) { navigation.dialog = .accept }
                } else if furthest - global > worthReturningMs {
                    LinkButton(name: tr("back_to", clock(furthest))) {
                        if let place = player.state.listening?.furthest { navigation.jumpNow(to: place) }
                    }
                }
            } onChange: { ms in
                if let place = trackPosition(durations, ms) { navigation.jump(to: place) }
            }
        } else {
            Paragraph(tr(model.importing?.isRunning == true ? "length_pending" : "length_missing")).font(.callout)
                .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 4)
        }
    }
}

/// Changes the place only when released, so a wrong move can still be corrected.
struct Timeline<Middle: View>: View {
    let name: String
    let valueMs: Int64
    let lengthMs: Int64?
    var marks: [Double] = []
    var furthest: Double?
    var isPreview = false
    @ViewBuilder var middle: Middle
    let onChange: (Int64) -> Void
    @State private var dragged: Double?

    private static var thumb: CGFloat { 14 }

    var body: some View {
        let length = lengthMs ?? 0
        let share = dragged ?? (length > 0 ? min(1, max(0, Double(valueMs) / Double(length))) : 0)
        let shownMs = dragged.map { Int64($0 * Double(length)) } ?? (lengthMs.map { min($0, valueMs) } ?? valueMs)
        let isMoving = dragged != nil || isPreview
        VStack(spacing: 4) {
            GeometryReader { area in
                let width = area.size.width
                ZStack(alignment: .leading) {
                    Canvas { canvas, size in
                        let rail = CGRect(x: 0, y: size.height / 2 - 3, width: size.width, height: 6)
                        canvas.fill(Path(roundedRect: rail, cornerRadius: 3), with: .color(.rail))
                        let done = CGRect(x: 0, y: rail.minY, width: size.width * share, height: 6)
                        canvas.fill(Path(roundedRect: done, cornerRadius: 3), with: .color(.brand))
                        for mark in marks { canvas.fill(Path(CGRect(x: size.width * mark, y: rail.minY, width: 2, height: 6)), with: .color(.page)) }
                        if let furthest {
                            let mark = CGRect(x: min(size.width - 2, size.width * furthest), y: rail.minY - 3, width: 2, height: 12)
                            canvas.fill(Path(mark), with: .color(.brand))
                        }
                    }
                    Circle().fill(Color.brand).frame(width: Self.thumb, height: Self.thumb).offset(x: width * share - Self.thumb / 2)
                }
                .contentShape(.rect)
                .gesture(
                    DragGesture(minimumDistance: 0).onChanged { dragged = min(1, max(0, $0.location.x / max(1, width))) }
                        .onEnded { _ in
                            if let dragged { onChange(Int64(dragged * Double(length))) }
                            dragged = nil
                        }, including: length > 0 ? .all : .none)
            }
            .frame(height: 24)
            .accessibilityRepresentation {
                let end = Double(max(1, length))
                // A step longer than the whole range ends the app.
                Slider(value: Binding(get: { min(end, Double(valueMs)) }, set: { onChange(Int64($0)) }), in: 0...end, step: min(15_000, end)) {
                    Text(name)
                }
                .accessibilityValue(clock(shownMs)).disabled(length == 0)
            }
            HStack {
                Text(clock(shownMs)).foregroundStyle(isMoving ? Color.brand : Color.sub).fontWeight(isMoving ? .semibold : .regular)
                Spacer()
                middle
                Spacer()
                Text(lengthMs.map(clock) ?? "–").foregroundStyle(Color.sub)
            }
            .font(.callout).monospacedDigit()
        }
    }
}

extension Timeline where Middle == EmptyView {
    init(name: String, valueMs: Int64, lengthMs: Int64?, isPreview: Bool, onChange: @escaping (Int64) -> Void) {
        self.init(name: name, valueMs: valueMs, lengthMs: lengthMs, isPreview: isPreview, middle: { EmptyView() }, onChange: onChange)
    }
}

/// A click skips once. Holding runs through the book faster and faster and shows the place, and releasing goes there.
private struct SkipButton: View {
    let player: BookPlayer
    let direction: Int64
    let stepMs: Int64
    @Binding var preview: TrackPosition?
    @State private var holding: Task<Void, Never>?
    private static var side: CGFloat { 48 }

    var body: some View {
        let name = tr(direction < 0 ? "skip_back" : "skip_forward", stepMs / 1000)
        ZStack {
            Image(systemName: direction < 0 ? "gobackward" : "goforward").font(.system(size: 27))
            Text(verbatim: "\(stepMs / 1000)").font(.system(size: stepMs >= 100_000 ? 8 : 10, weight: .semibold)).offset(y: 1)
        }
        .foregroundStyle(Color.ink)
        .frame(width: Self.side, height: Self.side)
        .background(holding != nil && preview != nil ? Color.tint : .clear, in: .circle)
        .contentShape(.circle)
        .gesture(
            DragGesture(minimumDistance: 0).onChanged { _ in if holding == nil { holding = Task { await hold() } } }
                .onEnded { end in
                    holding?.cancel()
                    holding = nil
                    let target = preview
                    preview = nil
                    guard CGRect(x: 0, y: 0, width: Self.side, height: Self.side).contains(end.location) else { return }
                    if let target { player.jump(to: target) } else { skip() }
                }
        )
        .help("\(name). \(tr("hold_to_seek"))")
        .accessibilityElement()
        .accessibilityLabel(name)
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { skip() }
    }

    private func skip() { player.skip(byMs: direction * stepMs) }

    private func hold() async {
        try? await Task.sleep(for: .milliseconds(400))
        var steps: Int64 = 0
        while !Task.isCancelled {
            let from = preview ?? player.place
            preview = skipTarget(player.durationsMs, from: from, byMs: direction * stepMs * (1 + steps / 8)) ?? from
            steps += 1
            try? await Task.sleep(for: .milliseconds(200))
        }
    }
}

struct ChapterList: View {
    let navigation: Navigation

    var body: some View {
        let state = navigation.player.state
        if let book = state.book {
            let durations = navigation.player.durationsMs
            ScrollViewReader { list in
                List {
                    Section(tr("chapters")) {
                        ForEach(Array(book.chapters.enumerated()), id: \.offset) { index, chapter in
                            let isCurrent = index == state.chapter
                            Button { navigation.jump(to: chapter.place) } label: {
                                HStack(spacing: 8) {
                                    Group {
                                        if isCurrent { Image(systemName: "waveform") } else { Text(verbatim: "\(index + 1)").foregroundStyle(Color.sub) }
                                    }
                                    .frame(minWidth: 24)
                                    Text(chapter.title).fontWeight(.medium).lineLimit(1)
                                    Spacer()
                                    Text(chapterLength(book, durations, index).map(clock) ?? "–").foregroundStyle(isCurrent ? Color.brand : .sub)
                                }
                                .font(.callout).monospacedDigit().padding(.vertical, 6).contentShape(.rect)
                            }
                            .buttonStyle(.plain)
                            .foregroundStyle(isCurrent ? Color.brand : .ink)
                            .listRowBackground(isCurrent ? RoundedRectangle(cornerRadius: 8).fill(Color.tint) : nil)
                            .accessibilityAddTraits(isCurrent ? .isSelected : [])
                            .help(chapter.title)
                        }
                    }
                }
                .onChange(of: book.id, initial: true) { list.scrollTo(state.chapter ?? 0, anchor: .center) }
            }
        } else {
            Paragraph(tr("no_book")).frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}
