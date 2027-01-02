import AppKit
import Observation

enum LibraryView: String, CaseIterable { case inProgress, all, recent, finished, onPhone, attention }

/// Only for this Mac, never shared.
@MainActor @Observable final class LocalSettings {
    enum Theme: String, CaseIterable { case system, light, dark }

    @ObservationIgnored private let defaults = UserDefaults.standard

    var theme: Theme { didSet { defaults.set(theme.rawValue, forKey: "theme") } }
    var showsCovers: Bool { didSet { defaults.set(showsCovers, forKey: "covers") } }
    var showsChapters: Bool { didSet { defaults.set(showsChapters, forKey: "chapters") } }

    init() {
        defaults.register(defaults: ["covers": true, "chapters": true])
        theme = defaults.string(forKey: "theme").flatMap(Theme.init) ?? .system
        showsCovers = defaults.bool(forKey: "covers")
        showsChapters = defaults.bool(forKey: "chapters")
    }

    var appearance: NSAppearance? {
        switch theme {
        case .system: nil
        case .light: NSAppearance(named: .aqua)
        case .dark: NSAppearance(named: .darkAqua)
        }
    }

    var lastBook: Int64? {
        get { defaults.object(forKey: "lastBook") as? Int64 }
        set { defaults.set(newValue, forKey: "lastBook") }
    }

    var view: LibraryView? {
        get { defaults.string(forKey: "view").flatMap(LibraryView.init) }
        set { defaults.set(newValue?.rawValue, forKey: "view") }
    }
}
