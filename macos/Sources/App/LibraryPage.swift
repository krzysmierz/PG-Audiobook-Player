import Domain
import Library
import SwiftUI

extension LibraryView {
    var name: String {
        switch self {
        case .inProgress: tr("view_continue")
        case .all: tr("view_all")
        case .recent: tr("view_recent")
        case .finished: tr("view_finished")
        case .onPhone: tr("view_on_phone")
        case .attention: tr("view_attention")
        }
    }

    var image: String {
        switch self {
        case .inProgress: "book"
        case .all: "books.vertical"
        case .recent: "clock"
        case .finished: "checkmark"
        case .onPhone: "iphone"
        case .attention: "exclamationmark.circle"
        }
    }

    /// Books known only from the phone have a view of their own. The others show what can be played here.
    func books(_ books: [LibraryBook]) -> [LibraryBook] {
        let books = books.filter { $0.isOnlyOnPhone == (self == .onPhone) }
        return switch self {
        case .inProgress:
            books.filter { $0.isStarted && !$0.isFinished && !$0.isShelved }.sorted { ($0.listenedAtMs ?? 0, $0.id) > ($1.listenedAtMs ?? 0, $1.id) }
        case .all, .onPhone: books.sortedNaturally(by: \.title)
        case .recent: books.sorted { ($0.addedAtMs, $0.id) > ($1.addedAtMs, $1.id) }
        case .finished: books.filter(\.isFinished).sortedNaturally(by: \.title)
        case .attention: books.filter { $0.problem != nil }.sortedNaturally(by: \.title)
        }
    }
}

extension BookProblem {
    var name: String {
        switch self {
        case .gone: tr("problem_gone")
        case .changed: tr("problem_changed")
        case .damaged: tr("problem_damaged")
        case .incomplete: tr("problem_incomplete")
        }
    }

    var text: String {
        switch self {
        case .gone: tr("gone_text")
        case .changed: tr("changed_text")
        case .damaged: tr("damaged_text")
        case .incomplete: tr("incomplete_text")
        }
    }
}

extension Undecided {
    var name: String { path.isEmpty ? sourceName : fileName(path) }
    var countText: String { folders < 2 ? filesText(files) : tr("files_in_folders", filesText(files), foldersText(folders)) }
}

extension LibraryBook {
    var isOnlyOnPhone: Bool { !hasCopy && isOnPartner }

    /// Nil while the length of the book is unknown.
    var percent: Int? {
        if isFinished { return 100 }
        guard let lengthMs, lengthMs > 0, let furthestMs else { return nil }
        return min(100, max(0, Int(100 * furthestMs / lengthMs)))
    }

    fileprivate var info: String {
        if let problem { return problem.name }
        if isOnlyOnPhone { return tr("view_on_phone") }
        if isFinished { return tr("finished") }
        if isShelved { return tr("shelved") }
        guard let lengthMs else { return tr("length_unknown") }
        let left = duration(max(0, lengthMs - (placeMs ?? 0)) * 100 / Int64(ratePercent))
        return isStarted ? tr("to_the_end", left) : left
    }
}

struct LibraryPage: View {
    let navigation: Navigation
    let view: LibraryView
    private var model: AppModel { navigation.model }

    var body: some View {
        let books = view.books(model.shelf.books)
        let undecided = view == .attention ? model.shelf.undecided : []
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 0) {
                if let importing = model.importing { ImportBar(navigation: navigation, progress: importing).padding(.bottom, 12) }
                ForEach(undecided, id: \.self) { files in
                    FixRow(title: files.name, text: tr("split_attention", files.countText), action: tr("split_decide")) { navigation.dialog = .split(files) }
                }
                ForEach(books) { book in
                    if view == .attention { problemRow(book) } else { BookRow(navigation: navigation, book: book) }
                }
                if books.isEmpty, undecided.isEmpty {
                    Paragraph(tr(view == .attention ? "nothing_wrong" : "empty_view")).frame(maxWidth: .infinity).padding(.top, 48)
                }
            }
            .frame(maxWidth: 840).padding(.horizontal, 24).padding(.vertical, 12).frame(maxWidth: .infinity)
        }
        .id(view)
    }

    @ViewBuilder private func problemRow(_ book: LibraryBook) -> some View {
        switch book.problem {
        case nil: EmptyView()
        case .gone: FixRow(title: book.title, text: BookProblem.gone.text, action: tr("restore_access")) { navigation.restoreAccess(book.id) }
        case .changed: FixRow(title: book.title, text: BookProblem.changed.text, action: tr("check_change")) { navigation.dialog = .changed(book) }
        case .damaged: FixRow(title: book.title, text: BookProblem.damaged.text, action: tr("show_files")) { navigation.dialog = .files(book.id) }
        case .incomplete: FixRow(title: book.title, text: BookProblem.incomplete.text, action: tr("show_files")) { navigation.dialog = .files(book.id) }
        }
    }
}

private struct ImportBar: View {
    let navigation: Navigation
    let progress: ImportProgress

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(tr(progress.isRunning ? "importing" : "import_stopped", progress.done, progress.total)).monospacedDigit().foregroundStyle(Color.sub)
                Spacer()
                if progress.isRunning {
                    LinkButton(name: tr("stop")) { Task { await navigation.model.cancelImport() } }
                } else {
                    LinkButton(name: tr("go_on")) { navigation.writing { navigation.model.startImport(isManual: true) } }
                    IconButton(name: tr("dismiss_import"), image: "xmark", size: 12, area: 24, color: .sub, action: navigation.model.dismissImport)
                }
            }
            ProgressLine(share: Double(progress.done) / Double(max(1, progress.total)))
        }
    }
}

private struct BookRow: View {
    let navigation: Navigation
    let book: LibraryBook

    var body: some View {
        let isGone = book.problem == .gone || book.isOnlyOnPhone
        let state = navigation.player.state
        let isPlaying = state.isPlaying && state.book?.id == book.id
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Button { if isGone { navigation.dialog = .details(book.id) } else { navigation.openBook(book.id) } } label: {
                    HStack(spacing: 12) {
                        if navigation.model.local.showsCovers { CoverView(model: navigation.model, hash: book.coverHash, size: 76) }
                        VStack(alignment: .leading, spacing: 4) {
                            Text(book.title).font(.system(size: 15, weight: .semibold)).foregroundStyle(Color.ink).lineLimit(1)
                            if let author = book.author { Text(author).foregroundStyle(Color.sub).lineLimit(1) }
                            if let percent = book.percent { ProgressLine(share: Double(percent) / 100) }
                            Text(book.percent.map { tr("progress_and", "\($0)%", book.info) } ?? book.info).font(.callout).monospacedDigit()
                                .foregroundStyle(book.problem == nil ? Color.sub : .warn).lineLimit(1)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .contentShape(.rect)
                }
                .buttonStyle(.plain)
                if !isGone {
                    IconButton(name: tr(isPlaying ? "pause" : "play"), image: isPlaying ? "pause.fill" : "play.fill") { navigation.listen(book) }
                }
                IconButton(name: tr("book_details"), image: "info.circle", color: .sub) { navigation.dialog = .details(book.id) }
            }
            .padding(.vertical, 14)
            Color.line.frame(height: 1)
        }
    }
}

private struct FixRow: View {
    let title, text, action: String
    let onClick: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.system(size: 15, weight: .semibold)).foregroundStyle(Color.ink)
            Paragraph(text)
            LinkButton(name: action, action: onClick).padding(.vertical, 4)
            Color.line.frame(height: 1)
        }
        .padding(.top, 12)
    }
}
