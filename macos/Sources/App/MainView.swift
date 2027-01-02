import AppKit
import Domain
import Library
import SwiftUI

struct MainView: View {
    let model: AppModel
    let navigation: Navigation

    var body: some View {
        @Bindable var model = model
        Group {
            switch model.startup {
            case .opening: Color.clear
            case .blocked(let problem, let backups): BlockedPage(model: model, problem: problem, backups: backups)
            case .ready:
                if model.shelf.sources.isEmpty, model.shelf.books.isEmpty { FirstPage(navigation: navigation) } else { Columns(navigation: navigation) }
            }
        }
        .frame(minWidth: 640, maxWidth: .infinity, minHeight: 480, maxHeight: .infinity)
        .background(Color.page)
        .tint(Color.brand)
        .sheet(isPresented: Binding(get: { navigation.dialog != nil }, set: { if !$0 { navigation.dialog = nil } })) {
            if let dialog = navigation.dialog { DialogView(navigation: navigation, dialog: dialog) }
        }
        .alert(model.message ?? "", isPresented: Binding(get: { model.message != nil }, set: { if !$0 { model.message = nil } })) {
            Button(tr("ok")) {}
        }
        .onChange(of: model.local.theme, initial: true) { NSApp.appearance = model.local.appearance }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didChangeOcclusionStateNotification)) { _ in checkVisibility() }
        // A window that opens behind others sends no notification.
        .onAppear(perform: checkVisibility)
        .onDisappear { model.isVisible = false }
    }

    private func checkVisibility() {
        model.isVisible = NSApp.windows.contains { $0.identifier?.rawValue == mainWindow && $0.occlusionState.contains(.visible) }
    }
}

private struct Columns: View {
    let navigation: Navigation

    var body: some View {
        let model = navigation.model
        @Bindable var local = model.local
        NavigationSplitView {
            Sidebar(navigation: navigation).navigationSplitViewColumnWidth(min: 190, ideal: 220, max: 300)
        } detail: {
            VStack(spacing: 0) {
                if model.store.isNotSaved { StorageBanner { navigation.dialog = .storage } }
                switch navigation.page {
                case .player: PlayerPage(navigation: navigation)
                case .library(let view): LibraryPage(navigation: navigation, view: view)
                case .settings: SettingsPage(navigation: navigation)
                }
                if navigation.page != .player { SmallPlayer(navigation: navigation) }
            }
            .background(Color.page)
            .navigationTitle(title)
            .navigationSubtitle(navigation.page == .player ? "" : model.player.state.book?.title ?? "")
            .inspector(isPresented: $local.showsChapters) {
                ChapterList(navigation: navigation).inspectorColumnWidth(min: 200, ideal: 276, max: 420)
            }
            .toolbar {
                if case .library = navigation.page {
                    ToolbarItem { Button(tr("add_books"), systemImage: "plus") { navigation.dialog = .add }.help(tr("add_books")) }
                }
                ToolbarItem {
                    let needsAttention = model.phone.needsAttention
                    Button(tr("devices"), systemImage: needsAttention ? "iphone.badge.exclamationmark" : "iphone") {
                        navigation.dialog = model.phone.isPaired || needsAttention ? .devices : .pair
                    }
                    .help(needsAttention ? model.phone.status : tr("devices"))
                }
                ToolbarItem {
                    let name = tr(local.showsChapters ? "hide_chapters" : "show_chapters")
                    Button(name, systemImage: "sidebar.trailing") { local.showsChapters.toggle() }.help(name)
                }
            }
        }
    }

    private var title: String {
        switch navigation.page {
        case .player: tr("player")
        case .library(let view): view.name
        case .settings: tr("settings")
        }
    }
}

private struct Sidebar: View {
    let navigation: Navigation

    var body: some View {
        List(selection: Binding(get: { navigation.page }, set: { if let page = $0 { navigation.page = page } })) {
            Section(tr("section_listening")) {
                Label(tr("player"), systemImage: "headphones").tag(Navigation.Page.player)
                if let book = navigation.player.state.book {
                    Button { navigation.dialog = .details(book.id) } label: {
                        Label(tr("book_details"), systemImage: "info.circle").frame(maxWidth: .infinity, alignment: .leading).contentShape(.rect)
                    }
                    .buttonStyle(.plain)
                }
            }
            Section(tr("library")) {
                let hasPhoneBooks = navigation.model.shelf.books.contains(where: \.isOnlyOnPhone) || navigation.page == .library(.onPhone)
                ForEach(LibraryView.allCases.filter { $0 != .onPhone || hasPhoneBooks }, id: \.self) { view in
                    Label(view.name, systemImage: view.image).badge(view == .attention ? navigation.model.shelf.problems : 0)
                        .tag(Navigation.Page.library(view))
                }
            }
            Section { Label(tr("settings"), systemImage: "gearshape").tag(Navigation.Page.settings) }
        }
    }
}

private struct StorageBanner: View {
    let action: () -> Void

    var body: some View {
        HStack {
            Image(systemName: "exclamationmark.circle").accessibilityHidden(true)
            Text(tr("storage_banner"))
            Spacer()
            LinkButton(name: tr("details"), action: action)
        }
        .foregroundStyle(Color.warn).padding(.horizontal, 20).padding(.vertical, 10).background(Color.panel)
    }
}

private struct SmallPlayer: View {
    let navigation: Navigation

    var body: some View {
        let state = navigation.player.state
        if let book = state.book {
            VStack(spacing: 0) {
                Color.line.frame(height: 1)
                HStack(spacing: 12) {
                    Button { navigation.page = .player } label: {
                        HStack(spacing: 12) {
                            if navigation.model.local.showsCovers { CoverView(model: navigation.model, hash: book.coverHash, size: 44) }
                            VStack(alignment: .leading, spacing: 2) {
                                Text(book.title).fontWeight(.semibold).foregroundStyle(Color.ink)
                                Text(state.chapter.map { book.chapters[$0].title } ?? book.author ?? "").font(.callout).foregroundStyle(Color.sub)
                            }
                            .lineLimit(1)
                            Spacer(minLength: 0)
                        }
                        .contentShape(.rect)
                    }
                    .buttonStyle(.plain)
                    .help(tr("open_player"))
                    IconButton(
                        name: tr(state.isPlaying ? "pause" : "play"), image: state.isPlaying ? "pause.fill" : "play.fill", area: 40, color: .brand,
                        background: .tint, action: navigation.togglePlay)
                }
                .frame(maxWidth: 840).padding(.horizontal, 20).padding(.vertical, 10)
            }
            .background(Color.panel)
        }
    }
}

private struct FirstPage: View {
    let navigation: Navigation

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "headphones").font(.system(size: 40)).foregroundStyle(Color.brand)
            Text(tr("first_title")).font(.system(size: 22, weight: .semibold)).foregroundStyle(Color.ink)
            Paragraph(tr("first_text")).multilineTextAlignment(.center).padding(.bottom, 8)
            AddChoices(navigation: navigation)
        }
        .frame(maxWidth: 420).padding(24)
    }
}

/// The library cannot be opened. Nothing is chosen for the user, because every way out can lose something.
private struct BlockedPage: View {
    let model: AppModel
    let problem: DatabaseProblem
    let backups: [Backup]
    @State private var asksForEmpty = false

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "exclamationmark.circle").font(.system(size: 40)).foregroundStyle(Color.warn)
            Text(tr("blocked_title")).font(.system(size: 22, weight: .semibold)).foregroundStyle(Color.ink)
            switch problem {
            case .damaged:
                Paragraph(tr("blocked_damaged"))
                if let backup = backups.first {
                    Choice(title: tr("blocked_copy"), text: tr("blocked_copy_text", date(backup.atMs))) { model.restore(backup) }
                }
                Choice(title: tr("blocked_empty"), text: tr("blocked_empty_text")) { asksForEmpty = true }
            case .newer: Paragraph(tr("blocked_newer"))
            case .notMigrated: Paragraph(tr("blocked_migration"))
            case .unavailable:
                Paragraph(tr("blocked_unavailable"))
                AnswerButton(name: tr("try_again"), action: model.retryOpening)
            }
        }
        .multilineTextAlignment(.center).frame(maxWidth: 420).padding(24)
        .confirmationDialog(tr("empty_title"), isPresented: $asksForEmpty) {
            Button(tr("empty_ok"), role: .destructive, action: model.startEmpty)
            Button(tr("cancel"), role: .cancel) {}
        } message: {
            Text(tr("empty_text"))
        }
    }
}
