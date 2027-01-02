import CoreImage.CIFilterBuiltins
import Domain
import Library
import Link
import SwiftUI

extension BookState {
    fileprivate var clockText: String? { globalMs.map(clock) }
}

/// Where the sound is and how the phone is doing, always at the same place under the player.
struct PhoneRow: View {
    let navigation: Navigation

    var body: some View {
        let phone = navigation.model.phone
        let isElsewhere = phone.sync.phone?.playing == true
        Button { navigation.dialog = phone.isPaired ? .devices : .pair } label: {
            HStack(spacing: 8) {
                Image(systemName: isElsewhere ? "iphone" : "laptopcomputer").accessibilityHidden(true)
                Text(tr(isElsewhere ? "plays_on_phone" : "this_mac")).foregroundStyle(Color.ink)
                Image(systemName: "chevron.down").font(.caption).foregroundStyle(Color.sub).accessibilityHidden(true)
                Spacer()
                if phone.isPaired {
                    Text("\(phone.phoneName) · \(phone.status)").foregroundStyle(phone.needsAttention ? Color.warn : .sub).lineLimit(1)
                } else {
                    Text(tr("add_phone")).fontWeight(.medium).foregroundStyle(Color.brand)
                }
            }
            .padding(.vertical, 8).contentShape(.rect)
        }
        .buttonStyle(.plain).help(tr("devices"))
    }
}

struct DevicesView: View {
    let navigation: Navigation
    @State private var showsAddress = false
    @State private var asksToReset = false

    private var model: AppModel { navigation.model }
    private var phone: PhoneLink { model.phone }

    var body: some View {
        FactRow(name: tr("this_mac"), value: tr(model.player.state.isPlaying ? "playing_here" : "paused"))
        FactRow(name: phone.phoneName, value: phone.status)
        if let problem = phone.problem {
            Paragraph(tr(problem == .key ? "link_key_problem" : "link_port_problem"), isWarning: true)
            AnswerButton(name: tr("try_again"), action: phone.restart)
            if problem == .key { AnswerButton(name: tr("link_reset"), kind: .danger) { asksToReset = true } }
        } else if let server = phone.server {
            if server.listenError != nil {
                Paragraph(tr("link_port_problem"), isWarning: true)
                AnswerButton(name: tr("try_again"), action: phone.restart)
            }
            if let device = server.needsUpdate { Paragraph(tr(device == .mac ? "update_mac" : "update_phone"), isWarning: true) }
            if server.phone != nil { paired } else {
                Paragraph(tr("unpaired_text"))
                AnswerButton(name: tr("add_phone")) { navigation.dialog = .pair }
            }
            if showsAddress {
                Text(server.addresses.isEmpty ? tr("no_address") : server.addresses.joined(separator: "\n")).font(.title3.monospaced())
                    .textSelection(.enabled)
            } else {
                LinkButton(name: tr("show_address")) { showsAddress = true }
            }
        }
        EmptyView().confirmationDialog(tr("link_reset_title"), isPresented: $asksToReset) {
            Button(tr("link_reset"), role: .destructive, action: phone.reset)
            Button(tr("cancel"), role: .cancel) {}
        } message: {
            Text(tr("link_reset_text"))
        }
    }

    @ViewBuilder private var paired: some View {
        let sync = phone.sync
        if sync.isConnected {
            if let state = sync.phone, state.uid != nil || state.playing {
                let title = model.shelf.books.first { $0.uid == state.uid && state.uid != nil }?.title ?? tr("unknown_book")
                Paragraph(tr("on_phone_now", [title, state.clockText, rate(state.ratePercent)].compactMap { $0 }.joined(separator: " · "))).font(.callout)
            }
            if let id = model.player.state.book?.id, let book = model.shelf.books.first(where: { $0.id == id }) { SyncPart(navigation: navigation, book: book) }
        } else if phone.server?.needsUpdate == nil {
            Paragraph(tr("phone_away"))
        }
        AnswerButton(name: tr("unpair"), kind: .danger) { navigation.dialog = .unpair }
    }
}

/// What can be done with the open book: **Synchronizuj**, or a link to the other recording on the phone.
private struct SyncPart: View {
    let navigation: Navigation
    let book: LibraryBook

    var body: some View {
        let model = navigation.model
        let sync = model.phone.sync
        let linked = model.shelf.books.first { $0.id != book.id && $0.uid != nil && ($0.uid == book.linked || $0.linked == book.uid) }
        let similar = model.shelf.books.first { $0.isOnlyOnPhone && $0.uid != nil && fold($0.title) == fold(book.title) }
        if let notice = sync.notice { Paragraph(notice.text, isWarning: notice.isWarning) }
        if book.uid == nil {
            Paragraph(tr("refused_checking"))
        } else if let linked, !book.isOnPartner {
            if let place = linked.uid.flatMap({ sync.states[$0]?.clockText }) { FactRow(name: tr("place_on_phone"), value: place) }
            Paragraph(tr("files_differ"))
            AnswerButton(name: tr("unlink_editions"), kind: .secondary) {
                navigation.writing {
                    model.setLinked(book.id, nil)
                    model.setLinked(linked.id, nil)
                }
            }
        } else if let similar, !book.isOnPartner {
            Paragraph(tr("link_offer", book.title))
            AnswerButton(name: tr("link_editions")) { navigation.writing { model.setLinked(book.id, similar.uid) } }
        } else if !book.isOnPartner {
            Paragraph(tr("refused_no_copy"))
        } else if sync.notice == .refused(.copyDiffers) {
            if let place = book.uid.flatMap({ sync.states[$0]?.clockText }) { FactRow(name: tr("place_on_phone"), value: place) }
        } else {
            AnswerButton(name: tr(sync.isSyncing ? "synchronizing" : "synchronize")) { navigation.writing(sync.sync) }.disabled(sync.isSyncing)
            Paragraph(tr("synchronize_note")).font(.callout)
        }
    }
}

struct PairView: View {
    let navigation: Navigation

    var body: some View {
        let server = navigation.model.phone.server
        VStack(spacing: 12) {
            if let offer = server?.offer {
                Paragraph(tr("pair_text")).multilineTextAlignment(.center)
                if let image = qrCode(offer.link) {
                    Image(decorative: image, scale: 1).interpolation(.none).resizable().frame(width: 220, height: 220).padding(12)
                        .background(.white, in: .rect(cornerRadius: 8))
                }
                Text(offer.code.grouped).font(.system(size: 22, weight: .semibold, design: .monospaced)).foregroundStyle(Color.ink).textSelection(.enabled)
                Text("\(tr("one_time_code")) \(Text(timerInterval: .now...max(offer.expires, .now), countsDown: true))").monospacedDigit()
                    .foregroundStyle(Color.sub)
                Paragraph(tr("pair_address", server?.addresses.joined(separator: ", ") ?? "")).font(.callout).multilineTextAlignment(.center)
            } else {
                Paragraph(tr(server?.problem == .noAddress ? "no_address" : server?.problem == .storage ? "pair_storage" : "code_expired"), isWarning: true)
                AnswerButton(name: tr("new_code")) { server?.addPhone() }
            }
        }
        .frame(maxWidth: .infinity)
        .onAppear { if server?.offer == nil { server?.addPhone() } }
        .onDisappear { server?.cancelOffer() }
        .onChange(of: server?.phone != nil) { _, isPaired in if isPaired { navigation.dialog = .devices } }
    }

    private func qrCode(_ text: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        return filter.outputImage.flatMap { CIContext().createCGImage($0, from: $0.extent) }
    }
}

/// The same progress with two places, or two cycles. Nothing changes until the user answers (D-08).
struct ConflictView: View {
    let navigation: Navigation
    let question: MacSync.Question

    var body: some View {
        let phone = navigation.model.phone
        let title = navigation.model.shelf.books.first { $0.uid == question.uid }?.title ?? ""
        Paragraph(tr(question.hasTwoCycles ? "conflict_cycles_text" : "conflict_text", title))
        if question.isAnswered {
            Paragraph(tr("choice_waits")).font(.callout)
        } else {
            answer(tr("this_mac"), question.mac, .mac, .primary)
            answer(phone.phoneName, question.phone, .phone, .secondary)
            AnswerButton(name: tr("decide_later"), kind: .secondary) { navigation.dialog = nil }
        }
    }

    private func answer(_ name: String, _ state: BookState, _ side: Side, _ kind: AnswerButton.Kind) -> some View {
        AnswerButton(name: [name, state.clockText].compactMap { $0 }.joined(separator: " · "), kind: kind) {
            navigation.model.phone.sync.answer(question.id, with: side)
        }
    }
}

extension MacSync.Question {
    var hasTwoCycles: Bool { mac.cycle != phone.cycle }
}

struct HistoryView: View {
    let navigation: Navigation
    let row: LibraryBook
    @State private var book: Book?
    @State private var history: [PastPlace]?

    var body: some View {
        Group {
            if let book, let history {
                ForEach(history) { past in
                    let place = placeText(book, book.durationsMs, past.entry.place)
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(place).fontWeight(.medium).foregroundStyle(Color.ink).monospacedDigit()
                            Text(date(past.entry.atMs)).font(.callout).foregroundStyle(Color.sub)
                        }
                        Spacer()
                        if past.isUndone {
                            Text(tr("undone")).foregroundStyle(Color.sub)
                        } else if row.hasCopy {
                            LinkButton(name: tr("undo")) { navigation.undo(row.id, past) }.accessibilityLabel(tr("undo_to", place))
                        }
                    }
                    Divider()
                }
                if history.isEmpty { Paragraph(tr("history_empty")) }
            }
            Paragraph(tr("history_note")).font(.callout)
        }
        .task(id: row) {
            book = try? await navigation.model.describe(row.id)
            history = await navigation.model.history(row.id)
        }
    }
}

extension MacSync.Notice {
    fileprivate var isWarning: Bool {
        switch self {
        case .setOnPhone, .setByPhone, .pausedForPhone: false
        default: true
        }
    }

    fileprivate var text: String {
        switch self {
        case .setOnPhone: tr("sync_set_on_phone")
        case .setByPhone: tr("sync_set_by_phone")
        case .pausedForPhone: tr("sync_paused")
        case .noAnswer: tr("sync_no_answer")
        case .busy: tr("refused_changed")
        case .storage: tr("sync_storage")
        case .refused(let reason):
            switch reason {
            case .noCopy: tr("refused_no_copy")
            case .copyDiffers: tr("files_differ")
            case .storage: tr("refused_storage")
            case .conflict: tr("refused_conflict")
            case .grantExpired, .grantVoid: tr("refused_grant")
            case .checking: tr("refused_checking")
            case .active, .stale, .busy, nil: tr("refused_changed")
            }
        }
    }
}
