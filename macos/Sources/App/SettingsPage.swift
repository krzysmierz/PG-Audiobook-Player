import Domain
import SwiftUI

private let skips: [Int64] = [5, 10, 15, 30, 60, 120, 180]

struct SettingsPage: View {
    let navigation: Navigation

    var body: some View {
        let model = navigation.model
        @Bindable var local = model.local
        Form {
            Section(tr("section_playback")) {
                Picker(tr("setting_back"), selection: bind(\.skipBackMs)) { steps }
                Picker(tr("setting_forward"), selection: bind(\.skipForwardMs)) { steps }
                if let listening = navigation.player.state.listening {
                    ValueRow(name: tr("setting_speed"), value: rate(listening.ratePercent)) { navigation.dialog = .speed }
                }
                ValueRow(name: tr("default_speed"), value: rate(model.settings.defaultRatePercent)) { navigation.dialog = .defaultSpeed }
                ValueRow(name: tr("rewind"), value: tr(model.settings.rewind.on ? "on" : "off")) { navigation.dialog = .rewind }
            }
            Section(tr("library")) {
                ValueRow(name: tr("sources"), value: "\(model.shelf.sources.count)") { navigation.dialog = .sources }
                ValueRow(name: tr("add_books")) { navigation.dialog = .add }
            }
            Section(tr("devices")) {
                ValueRow(name: model.phone.phoneName, value: model.phone.status) { navigation.dialog = model.phone.isPaired ? .devices : .pair }
            }
            Section(tr("section_device")) {
                Picker(tr("theme"), selection: $local.theme) {
                    Text(tr("theme_system")).tag(LocalSettings.Theme.system)
                    Text(tr("theme_light")).tag(LocalSettings.Theme.light)
                    Text(tr("theme_dark")).tag(LocalSettings.Theme.dark)
                }
                Toggle(tr("show_covers"), isOn: $local.showsCovers)
            }
            Section(tr("section_data")) { ValueRow(name: tr("backups")) { navigation.dialog = .backups } }
        }
        .formStyle(.grouped)
        .frame(maxWidth: 720).frame(maxWidth: .infinity)
    }

    private var steps: some View { ForEach(skips, id: \.self) { Text(tr("seconds", $0)).tag($0 * 1000) } }

    private func bind<T>(_ value: WritableKeyPath<PlaybackSettings, T>) -> Binding<T> {
        let model = navigation.model
        return Binding {
            model.settings[keyPath: value]
        } set: {
            var settings = model.settings
            settings[keyPath: value] = $0
            model.save(settings)
        }
    }
}

struct RewindEditor: View {
    let model: AppModel

    var body: some View {
        Toggle(tr("rewind_on"), isOn: bind(\.on))
        if model.settings.rewind.on {
            Paragraph(tr("rewind_none")).font(.callout)
            step(tr("rewind_short"), "over", [10, 30, 60], \.short)
            step(tr("rewind_medium"), "from", [120, 300, 900], \.medium)
            step(tr("rewind_long"), "over", [1_800, 3_600, 28_800], \.long)
        }
        Paragraph(tr("rewind_note")).font(.callout)
    }

    private func step(_ name: String, _ limit: String, _ pauses: [Int64], _ step: WritableKeyPath<RewindRule, RewindRule.Step>) -> some View {
        GroupBox(name) {
            Picker(tr("rewind_pause"), selection: bind(step.appending(path: \.afterMs))) {
                ForEach(pauses, id: \.self) { Text(tr(limit, secondsText($0))).tag($0 * 1000) }
            }
            Picker(tr("rewind_back"), selection: bind(step.appending(path: \.backMs))) {
                ForEach([0, 3, 5, 10, 15, 30, 60, 180, 300] as [Int64], id: \.self) { Text(secondsText($0)).tag($0 * 1000) }
            }
        }
    }

    private func bind<T>(_ value: WritableKeyPath<RewindRule, T>) -> Binding<T> {
        Binding {
            model.settings.rewind[keyPath: value]
        } set: {
            var settings = model.settings
            settings.rewind[keyPath: value] = $0
            model.save(settings)
        }
    }

    private func secondsText(_ seconds: Int64) -> String {
        if seconds < 60 { return tr("seconds", seconds) }
        return seconds < 3600 ? tr("minutes", seconds / 60) : tr("hours", seconds / 3600)
    }
}
