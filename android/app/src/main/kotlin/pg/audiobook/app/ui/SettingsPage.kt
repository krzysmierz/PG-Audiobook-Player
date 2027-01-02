package pg.audiobook.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pg.audiobook.app.R
import pg.audiobook.app.Shelf
import pg.audiobook.app.Theme
import pg.audiobook.domain.RewindRule
import pg.audiobook.media.PlayerState

private val skips = listOf(5, 10, 15, 30, 60, 120, 180)

@Composable
fun SettingsPage(navigation: Navigation, state: PlayerState, shelf: Shelf) {
    val model = navigation.model
    val settings by model.settings.collectAsStateWithLifecycle()
    val theme by model.local.theme.collectAsStateWithLifecycle()
    val showsCovers by model.local.showsCovers.collectAsStateWithLifecycle()
    val steps = skips.map { it * 1000L to stringResource(R.string.seconds, it) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
        Heading(stringResource(R.string.section_playback))
        ChoiceRow(stringResource(R.string.setting_back), steps, settings.skipBackMs) { model.save(settings.copy(skipBackMs = it)) }
        ChoiceRow(stringResource(R.string.setting_forward), steps, settings.skipForwardMs) { model.save(settings.copy(skipForwardMs = it)) }
        state.listening?.let { SettingRow(stringResource(R.string.setting_speed), rate(it.ratePercent)) { navigation.dialog = Dialog.Speed } }
        SettingRow(stringResource(R.string.default_speed), rate(settings.defaultRatePercent)) { navigation.dialog = Dialog.DefaultSpeed }
        SettingRow(stringResource(R.string.rewind), stringResource(if (settings.rewind.on) R.string.on else R.string.off)) { navigation.dialog = Dialog.Rewind }

        Heading(stringResource(R.string.library))
        SettingRow(stringResource(R.string.sources), "${shelf.sources.size}") { navigation.dialog = Dialog.Sources }
        SettingRow(stringResource(R.string.add_books)) { navigation.dialog = Dialog.Add }

        Heading(stringResource(R.string.devices))
        SettingRow(macName(navigation), macStatus(navigation)) { navigation.dialog = Dialog.Devices }

        Heading(stringResource(R.string.section_device))
        val themes = listOf(
            Theme.SYSTEM to stringResource(R.string.theme_system), Theme.LIGHT to stringResource(R.string.theme_light),
            Theme.DARK to stringResource(R.string.theme_dark),
        )
        ChoiceRow(stringResource(R.string.theme), themes, theme, model.local::setTheme)
        SwitchRow(stringResource(R.string.show_covers), showsCovers, model.local::setShowsCovers)

        Heading(stringResource(R.string.section_data))
        SettingRow(stringResource(R.string.backups)) { navigation.dialog = Dialog.Backups }
    }
}

@Composable
fun RewindSheet(navigation: Navigation) {
    val model = navigation.model
    val settings by model.settings.collectAsStateWithLifecycle()
    val rule = settings.rewind
    fun change(next: RewindRule) = model.save(settings.copy(rewind = next))
    Sheet(stringResource(R.string.rewind), { navigation.dialog = null }) {
        SwitchRow(stringResource(R.string.rewind_on), rule.on) { change(rule.copy(on = it)) }
        if (rule.on) {
            Note(stringResource(R.string.rewind_none))
            RewindStep(R.string.rewind_short, R.string.over, listOf(10, 30, 60), rule.short) { change(rule.copy(short = it)) }
            RewindStep(R.string.rewind_medium, R.string.from, listOf(120, 300, 900), rule.medium) { change(rule.copy(medium = it)) }
            RewindStep(R.string.rewind_long, R.string.over, listOf(1_800, 3_600, 28_800), rule.long) { change(rule.copy(long = it)) }
        }
        Note(stringResource(R.string.rewind_note))
        PrimaryButton(stringResource(R.string.done)) { navigation.dialog = null }
        SecondaryButton(stringResource(R.string.defaults)) { change(RewindRule()) }
    }
}

@Composable
private fun RewindStep(name: Int, limit: Int, pauses: List<Int>, step: RewindRule.Step, onChange: (RewindRule.Step) -> Unit) {
    Heading(stringResource(name))
    ChoiceRow(
        stringResource(R.string.rewind_pause), pauses.map { it * 1000L to stringResource(limit, secondsText(it)) }, step.afterMs,
    ) { onChange(step.copy(afterMs = it)) }
    ChoiceRow(
        stringResource(R.string.rewind_back), listOf(0, 3, 5, 10, 15, 30, 60, 180, 300).map { it * 1000L to secondsText(it) }, step.backMs,
    ) { onChange(step.copy(backMs = it)) }
}

@Composable
private fun secondsText(seconds: Int) = when {
    seconds < 60 -> stringResource(R.string.seconds, seconds)
    seconds < 3600 -> stringResource(R.string.minutes, seconds / 60)
    else -> stringResource(R.string.hours, seconds / 3600)
}
