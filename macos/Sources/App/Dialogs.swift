import Domain
import Library
import Media
import SwiftUI

private let bigJumpMs: Int64 = 5 * 60_000

struct DialogView: View {
    let navigation: Navigation
    let dialog: Navigation.Dialog

    private var model: AppModel { navigation.model }
    private var player: BookPlayer { navigation.player }
    private func close() { navigation.dialog = nil }
    private func row(_ id: Int64) -> LibraryBook? { model.shelf.books.first { $0.id == id } }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text(title).font(.system(size: 17, weight: .semibold)).foregroundStyle(Color.ink).accessibilityAddTraits(.isHeader)
                Spacer()
                IconButton(name: tr("close"), image: "xmark", size: 13, area: 28, color: .sub, action: close).keyboardShortcut(.cancelAction)
            }
            .padding(.init(top: 16, leading: 20, bottom: 8, trailing: 14))
            ScrollView { VStack(alignment: .leading, spacing: 12) { content }.padding(.init(top: 4, leading: 20, bottom: 20, trailing: 20)) }
                .scrollBounceBehavior(.basedOnSize).frame(maxHeight: 560).fixedSize(horizontal: false, vertical: true)
        }
        .controlSize(.large)
        .tint(Color.brand)
        .frame(width: 440)
        .background(QuittableSheet())
    }

    private var title: String {
        switch dialog {
        case .details: tr("book_details")
        case .files: tr("files")
        case .startOver: tr("start_over_title")
        case .changed: tr("changed_title")
        case .jump(let place): tr("jump_title", text(place))
        case .accept: tr("accept_title", text(player.place))
        case .speed: tr("speed")
        case .defaultSpeed: tr("default_speed")
        case .rewind: tr("rewind")
        case .add: tr("add_books")
        case .sources: tr("sources")
        case .source(let id): model.shelf.sources.first { $0.id == id }?.name ?? tr("sources")
        case .removeSource: tr("source_remove_title")
        case .split: tr("split_title")
        case .backups: tr("backups")
        case .restore: tr("restore_title")
        case .storage: tr("storage_title")
        case .lostBook: tr("problem_gone")
        case .changedBook: tr("problem_changed")
        case .brokenFile: tr("broken_title")
        case .finished: tr("finish_title")
        case .history: tr("history")
        case .removeBook: tr("remove_title")
        case .devices: tr("devices")
        case .pair: tr("add_phone")
        case .unpair: tr("unpair_title")
        case .conflict(let question): tr(question.hasTwoCycles ? "conflict_cycles_title" : "conflict_title")
        case .syncActive: tr("sync_active_title")
        }
    }

    private func text(_ place: TrackPosition) -> String { player.state.book.map { placeText($0, player.durationsMs, place) } ?? "" }

    @ViewBuilder private var content: some View {
        switch dialog {
        case .details(let id): if let row = row(id) { DetailsView(navigation: navigation, row: row) }
        case .files(let id): if let row = row(id) { FilesView(navigation: navigation, row: row) }
        case .startOver(let book):
            Paragraph(tr("start_over_text", book.title))
            AnswerButton(name: tr("start_over")) { navigation.startOver(book.id) }
            AnswerButton(name: tr("cancel"), kind: .secondary, action: close)
        case .changed(let book):
            Paragraph(tr("changed_question", book.title))
            Choice(title: tr("changed_yes"), text: tr("changed_yes_text")) { act { model.acceptChanged(book.id) } }
            Choice(title: tr("changed_no"), text: tr("changed_no_text")) { act { model.separateChanged(book.id) } }
            AnswerButton(name: tr("decide_later"), kind: .secondary, action: close)
        case .jump(let place): jump(to: place)
        case .accept: accept
        case .speed: speed
        case .defaultSpeed:
            RateEditor(percent: model.settings.defaultRatePercent) { percent in
                var settings = model.settings
                settings.defaultRatePercent = percent
                model.save(settings)
            }
            Paragraph(tr("default_speed_note"))
            AnswerButton(name: tr("done"), action: close)
        case .rewind:
            RewindEditor(model: model)
            AnswerButton(name: tr("done"), action: close)
            AnswerButton(name: tr("defaults"), kind: .secondary) {
                var settings = model.settings
                settings.rewind = RewindRule()
                model.save(settings)
            }
        case .add:
            AddChoices(navigation: navigation)
            ValueRow(name: tr("sources"), value: "\(model.shelf.sources.count)") { navigation.dialog = .sources }
            Paragraph(tr("add_note")).font(.callout)
        case .sources: sources
        case .source(let id): if let source = model.shelf.sources.first(where: { $0.id == id }) { self.source(source) }
        case .removeSource(let source):
            Paragraph(tr("source_remove_text", source.name))
            AnswerButton(name: tr("source_remove"), kind: .danger) { act(then: .sources) { model.remove(source) } }
            AnswerButton(name: tr("cancel"), kind: .secondary) { navigation.dialog = .source(source.id) }
        case .split(let files): split(files)
        case .backups: BackupsView(navigation: navigation)
        case .restore(let backup):
            Paragraph(tr("restore_text", date(backup.atMs)))
            AnswerButton(name: tr("restore_ok")) { act { model.restore(backup) } }
            AnswerButton(name: tr("cancel"), kind: .secondary) { navigation.dialog = .backups }
        case .storage:
            Paragraph(tr("storage_text"))
            AnswerButton(name: tr("storage_retry")) {
                close()
                model.store.retryNow()
            }
            AnswerButton(name: tr("keep_listening"), kind: .secondary, action: close)
        case .lostBook(let id):
            Paragraph(tr("gone_text"))
            AnswerButton(name: tr("restore_access")) { navigation.restoreAccess(id) }
            AnswerButton(name: tr("not_now"), kind: .secondary, action: close)
        case .changedBook(let book):
            Paragraph(tr("changed_text"))
            AnswerButton(name: tr("check_change")) { navigation.answer(with: .changed(book)) }
            AnswerButton(name: tr("not_now"), kind: .secondary, action: close)
        case .brokenFile(let id, let track): broken(id, track)
        case .finished: finished
        case .history(let id): if let row = row(id) { HistoryView(navigation: navigation, row: row) }
        case .removeBook(let book):
            Paragraph(tr("remove_text", book.title))
            AnswerButton(name: tr("remove_book"), kind: .danger) { act { model.removeBook(book.id) } }
            AnswerButton(name: tr("keep"), kind: .secondary) { navigation.dialog = .details(book.id) }
        case .devices: DevicesView(navigation: navigation)
        case .pair: PairView(navigation: navigation)
        case .unpair:
            Paragraph(tr("unpair_text", model.phone.phoneName))
            AnswerButton(name: tr("unpair"), kind: .danger) {
                model.phone.server?.unpair()
                navigation.dialog = .devices
            }
            AnswerButton(name: tr("cancel"), kind: .secondary) { navigation.dialog = .devices }
        case .conflict(let question):
            // The states move on while both devices play.
            let newest = model.phone.sync.questions.first { $0.id == question.id } ?? question
            ConflictView(navigation: navigation, question: newest)
        case .syncActive:
            Paragraph(tr("sync_active_text"))
            AnswerButton(name: tr("leave_as_is"), action: model.phone.sync.cancel)
            AnswerButton(name: tr("pause_and_sync"), kind: .secondary, action: model.phone.sync.confirm)
        }
    }

    /// Closes the dialog and does something that needs the disk.
    private func act(then next: Navigation.Dialog? = nil, _ action: () -> Void) {
        navigation.dialog = next
        navigation.writing(action)
    }

    // MARK: Player

    private var furthest: TrackPosition { player.state.listening?.furthest ?? .start }

    @ViewBuilder private func jump(to place: TrackPosition) -> some View {
        if let book = player.state.book {
            Paragraph(tr("jump_from", book.chapterIndex(at: place).map { book.chapters[$0].title } ?? book.title, text(player.place)))
            if place > furthest, distanceMs(furthest, place, player.durationsMs) ?? .max > bigJumpMs { Paragraph(tr("jump_big")).font(.callout) }
            AnswerButton(name: tr("jump_ok")) { navigation.jumpNow(to: place) }
            AnswerButton(name: tr("jump_stay"), kind: .secondary, action: close)
        }
    }

    @ViewBuilder private var accept: some View {
        Paragraph(tr("accept_text", text(furthest)))
        AnswerButton(name: tr("accept_progress")) { act { player.acceptProgress() } }
        AnswerButton(name: tr("back_to", text(furthest)), kind: .secondary) { navigation.jumpNow(to: furthest) }
        AnswerButton(name: tr("not_now"), kind: .secondary, action: close)
    }

    @ViewBuilder private var speed: some View {
        let percent = player.state.listening?.ratePercent ?? 100
        RateEditor(percent: percent, onChange: player.setRate)
        LivePlace(model: model) { place in
            let durations = player.durationsMs
            if let length = bookEnd(durations), let global = globalPosition(durations, place) {
                Paragraph(tr("left", duration(max(0, length - global) * 100 / Int64(percent))))
            } else {
                Paragraph(tr("left_unknown"))
            }
        }
        AnswerButton(name: tr("done"), action: close)
    }

    @ViewBuilder private func broken(_ id: Int64, _ track: Int) -> some View {
        if let book = player.state.book, book.tracks.indices.contains(track) {
            Paragraph(tr("broken_text", fileName(book.tracks[track].path), text(player.place)))
            AnswerButton(name: tr("try_again"), action: navigation.togglePlay)
            if track + 1 < book.tracks.count { AnswerButton(name: tr("skip_file"), kind: .secondary, action: player.skipBrokenTrack) }
            AnswerButton(name: tr("show_details"), kind: .secondary) { navigation.answer(with: .files(id)) }
        }
    }

    @ViewBuilder private var finished: some View {
        let durations = player.durationsMs
        let percent = bookEnd(durations).flatMap { length in globalPosition(durations, furthest).map { 100 * $0 / max(1, length) } }
        Paragraph(tr("finish_text", percent.map { "\($0)%" } ?? text(furthest)))
        AnswerButton(name: tr("mark_finished")) { navigation.writing(player.finish) }
        AnswerButton(name: tr("back_to", text(furthest)), kind: .secondary) { player.jump(to: furthest) }
    }

    // MARK: Folders

    @ViewBuilder private var sources: some View {
        if model.shelf.sources.isEmpty { Paragraph(tr("no_sources")) }
        ForEach(model.shelf.sources) { source in
            ValueRow(name: source.name, value: source.state.isLost ? tr("no_access") : booksText(source.books)) { navigation.dialog = .source(source.id) }
            Divider()
        }
        AnswerButton(name: tr("add_books")) { navigation.dialog = .add }
        if !model.shelf.sources.isEmpty { AnswerButton(name: tr("check_now"), kind: .secondary, action: checkNow) }
        Paragraph(tr("sources_note")).font(.callout)
    }

    private func checkNow() { act { model.startImport(isManual: true) } }

    @ViewBuilder private func source(_ source: Source) -> some View {
        if source.state.isLost {
            Paragraph(tr("source_lost"), isWarning: true)
            AnswerButton(name: tr("restore_access")) { navigation.move(source) }
        } else {
            Paragraph(tr("source_holds", booksText(source.books)))
        }
        Text(source.location).font(.callout).foregroundStyle(Color.sub).textSelection(.enabled)
        AnswerButton(name: tr("check_now"), kind: .secondary, action: checkNow)
        if !source.state.isLost { AnswerButton(name: tr("source_move"), kind: .secondary) { navigation.move(source) } }
        AnswerButton(name: tr("source_remove"), kind: .danger) { navigation.dialog = .removeSource(source) }
    }

    @ViewBuilder private func split(_ files: Undecided) -> some View {
        Paragraph(tr("split_text", files.name, files.countText))
        Choice(title: tr("split_one"), text: tr("split_one_text")) { act { model.decide(files, .oneBook) } }
        if files.folders > 1 { Choice(title: tr("split_folder"), text: booksText(files.folders)) { act { model.decide(files, .bookPerFolder) } } }
        Choice(title: tr("split_file"), text: booksText(files.files)) { act { model.decide(files, .bookPerFile) } }
        Choice(title: tr("split_skip"), text: tr("split_skip_text")) { act { model.decide(files, .skip) } }
    }
}

extension Source.State {
    fileprivate var isLost: Bool { self == .unavailable || self == .noPermission }
}

struct AddChoices: View {
    let navigation: Navigation

    var body: some View {
        Choice(title: tr("add_library"), text: tr("add_library_text")) { navigation.add(.library) }
        Choice(title: tr("add_book"), text: tr("add_book_text")) { navigation.add(.book) }
    }
}

private struct RateEditor: View {
    let percent: Int
    let onChange: (Int) -> Void

    var body: some View {
        HStack {
            IconButton(name: tr("slower"), image: "minus") { change(percent - 5) }
            Spacer()
            Text(rate(percent)).font(.system(size: 24, weight: .semibold)).monospacedDigit().foregroundStyle(Color.ink)
            Spacer()
            IconButton(name: tr("faster"), image: "plus") { change(percent + 5) }
        }
        Slider(value: Binding(get: { Double(percent) }, set: { change(Int(($0 / 5).rounded()) * 5) }), in: 50...300)
            .accessibilityLabel(tr("speed")).accessibilityValue(rate(percent))
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
            ForEach([100, 110, 120, 125, 150, 175, 200], id: \.self) { preset in
                Button { change(preset) } label: {
                    Text(rate(preset)).foregroundStyle(preset == percent ? Color.brand : .ink).frame(maxWidth: .infinity, minHeight: 32)
                        .background(preset == percent ? Color.tint : .panel, in: .rect(cornerRadius: 8)).contentShape(.rect)
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(preset == percent ? .isSelected : [])
            }
        }
    }

    private func change(_ next: Int) {
        let next = min(300, max(50, next))
        if next != percent { onChange(next) }
    }
}

private struct DetailsView: View {
    let navigation: Navigation
    let row: LibraryBook
    @State private var loaded: Book?
    @State private var places = 0

    var body: some View {
        let state = navigation.player.state
        let isOpen = state.book?.id == row.id
        HStack(spacing: 16) {
            CoverView(model: navigation.model, hash: row.coverHash, size: 84)
            VStack(alignment: .leading, spacing: 2) {
                Text(row.title).font(.system(size: 17, weight: .semibold)).foregroundStyle(Color.ink)
                if let author = row.author { Text(author).foregroundStyle(Color.sub) }
            }
        }
        .task(id: row) {
            loaded = (try? await navigation.model.describe(row.id)) ?? loaded
            places = await navigation.model.history(row.id).count
        }
        if let book = loaded ?? (isOpen ? state.book : nil) {
            let listening = (isOpen ? state.listening : nil) ?? book.listening
            FactRow(name: tr("narrator"), value: book.narrator ?? tr("no_data"))
            FactRow(name: tr("length"), value: row.lengthMs.map(clock) ?? tr("unknown"))
            FactRow(name: tr("chapters"), value: "\(book.chapters.count)")
            FactRow(name: tr("format"), value: formats(book))
            FactRow(name: tr("progress"), value: progress(book, listening))
            LivePlace(model: navigation.model) { place in
                FactRow(name: tr("position"), value: placeText(book, book.durationsMs, isOpen && book.tracks.indices.contains(place.track) ? place : listening.place))
            }
            if let problem = row.problem { Paragraph(problem.text, isWarning: true) }
            if row.isOnlyOnPhone { Paragraph(tr("on_phone_only_text")) }
            switch row.problem {
            case .gone: AnswerButton(name: tr("restore_access")) { navigation.restoreAccess(row.id) }
            case .changed: AnswerButton(name: tr("check_change")) { navigation.dialog = .changed(row) }
            default: if !row.isOnlyOnPhone { AnswerButton(name: tr("open_player")) { navigation.openBook(row.id) } }
            }
            if row.hasCopy { ValueRow(name: tr("files"), value: filesText(row.files)) { navigation.dialog = .files(row.id) }.padding(.vertical, 4) }
            if places > 0 { ValueRow(name: tr("history"), value: "\(places)") { navigation.dialog = .history(row.id) }.padding(.vertical, 4) }
            let isFinished = listening.finishedAtMs != nil
            let isStarted = row.isStarted || isFinished
            AnswerButton(name: tr(isFinished ? "unmark_finished" : "mark_finished"), kind: .secondary) { navigation.setFinished(row.id, !isFinished) }
            if isStarted, row.hasCopy, row.problem != .gone { AnswerButton(name: tr("start_over"), kind: .secondary) { navigation.dialog = .startOver(row) } }
            if isStarted, !isFinished {
                AnswerButton(name: tr(row.isShelved ? "unshelve" : "shelve"), kind: .secondary) { navigation.setShelved(row.id, !row.isShelved) }
            }
            if !row.hasCopy, !row.isOnPartner || !navigation.model.phone.isPaired { AnswerButton(name: tr("remove_book"), kind: .danger) { navigation.dialog = .removeBook(row) } }
        }
    }

    private func formats(_ book: Book) -> String {
        let types = Set(book.tracks.map { extensionOf($0.path).uppercased() }).subtracting([""]).sorted().joined(separator: ", ")
        return [types, filesText(row.files)].filter { !$0.isEmpty }.joined(separator: " · ")
    }

    private func progress(_ book: Book, _ listening: Listening) -> String {
        if listening.finishedAtMs != nil { return "100%" }
        guard let furthest = globalPosition(book.durationsMs, listening.furthest), let length = book.lengthMs, length > 0 else {
            return tr("progress_unknown")
        }
        return "\(100 * furthest / length)%"
    }
}

private struct FilesView: View {
    let navigation: Navigation
    let row: LibraryBook
    @State private var files: [TrackFile] = []

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(Array(files.enumerated()), id: \.offset) { _, file in
                Text(file.name.isEmpty ? tr("file_missing") : file.name).foregroundStyle(Color.ink)
                Text(problem(file) ?? file.durationMs.map(clock) ?? tr("file_unknown_length")).font(.callout).monospacedDigit()
                    .foregroundStyle(problem(file) == nil ? Color.sub : .warn)
                Divider()
            }
        }
        .task(id: row) { files = await navigation.model.files(row.id) }
        if row.problem == .damaged {
            AnswerButton(name: tr("try_again")) { navigation.writing { navigation.model.retryDamaged(row.id) } }
        } else if row.problem == .incomplete {
            AnswerButton(name: tr("check_again")) { navigation.writing { navigation.model.startImport(isManual: true) } }
        }
        AnswerButton(name: tr("book_details"), kind: .secondary) { navigation.dialog = .details(row.id) }
        Paragraph(tr("files_note")).font(.callout)
    }

    private func problem(_ file: TrackFile) -> String? {
        switch file.state {
        case .changed: tr("file_changed")
        case .damaged: tr("file_unreadable")
        case .missing: tr("file_missing")
        case .ready, .new: nil
        }
    }
}

private struct BackupsView: View {
    let navigation: Navigation
    @State private var backups: [Backup] = []
    @State private var hasFailed = false

    var body: some View {
        Paragraph(tr("backups_text"))
            .task { backups = await navigation.model.backups() }
        ForEach(backups, id: \.self) { backup in
            ValueRow(name: date(backup.atMs), value: tr("restore")) { navigation.dialog = .restore(backup) }
            Divider()
        }
        if hasFailed { Paragraph(tr("backup_failed"), isWarning: true) }
        AnswerButton(name: tr("backup_now")) {
            navigation.writing {
                Task {
                    hasFailed = !(await navigation.model.backUp())
                    backups = await navigation.model.backups()
                }
            }
        }
    }
}
