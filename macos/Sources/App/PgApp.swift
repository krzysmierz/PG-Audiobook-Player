import AppKit
import Library
import Media
import SwiftUI

let mainWindow = "main"

@main struct PgApp: App {
    @NSApplicationDelegateAdaptor private var delegate: AppDelegate
    @Environment(\.openWindow) private var openWindow

    var body: some Scene {
        // Not from a view, because the window can be closed from the start.
        let _ = delegate.openMainWindow = { openWindow(id: mainWindow) }
        Window(Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "", id: mainWindow) {
            MainView(model: delegate.model, navigation: delegate.navigation)
        }
        .defaultSize(width: 1120, height: 760)
        .commands {
            CommandGroup(replacing: .appSettings) {
                Button(tr("settings_menu")) { delegate.navigation.page = .settings }.keyboardShortcut(",")
            }
        }
    }
}

/// Closing the window leaves the book playing. The Dock icon opens the window again, and Cmd-Q ends the app.
@MainActor final class AppDelegate: NSObject, NSApplicationDelegate {
    let model: AppModel
    var openMainWindow: (() -> Void)?
    private(set) lazy var navigation = Navigation(model)
    private var controls: SystemControls?
    private var devices: DeviceWatch?

    override init() {
        // The packaging script puts both there. Without them the app is not whole.
        let info = Bundle.main.object(forInfoDictionaryKey: "PgDataFolder") as! String
        let migrations = try! Migrations(folder: Bundle.main.resourceURL!.appending(path: "migracje"))
        let port = Bundle.main.object(forInfoDictionaryKey: "PgLinkPort") as! Int
        model = AppModel(folder: .applicationSupportDirectory.appending(path: info), port: UInt16(port), migrations: migrations)
        super.init()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        model.start()
        controls = SystemControls(model)
        devices = DeviceWatch(model.player) { [model] in model.refresh(volume: $0) }
    }

    func applicationDidBecomeActive(_ notification: Notification) { model.startImport() }
    func applicationWillTerminate(_ notification: Notification) { model.end() }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        if !hasVisibleWindows { openMainWindow?() }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
}
