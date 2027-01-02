package pg.audiobook.app.ui

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import pg.audiobook.app.MacModel
import pg.audiobook.app.MacProblem
import pg.audiobook.app.R
import pg.audiobook.app.Shelf
import pg.audiobook.app.mayUseLocalNetwork
import pg.audiobook.domain.BookState
import pg.audiobook.domain.PROTOCOL_VERSION
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.fold
import pg.audiobook.domain.isIpv4Address
import pg.audiobook.domain.parsePairingLink
import pg.audiobook.library.LibraryBook
import pg.audiobook.link.PhoneSync
import pg.audiobook.media.PlayerState

@Composable
fun macName(navigation: Navigation): String {
    val state by navigation.model.mac.state.collectAsStateWithLifecycle()
    return state.mac?.name ?: stringResource(R.string.mac)
}

@Composable
fun macStatus(navigation: Navigation): String {
    val state by navigation.model.mac.state.collectAsStateWithLifecycle()
    val view by navigation.model.mac.sync.view.collectAsStateWithLifecycle()
    return stringResource(
        when {
            state.mac == null -> if (state.isBusy) R.string.mac_connecting else R.string.mac_not_paired
            view.questions.isNotEmpty() -> R.string.mac_asks
            view.isReady -> if (view.mac?.playing == true) R.string.plays else R.string.mac_connected
            view.isConnected -> R.string.mac_exchanging
            state.isBusy -> R.string.mac_connecting
            else -> R.string.mac_offline
        },
    )
}

/** Where the sound is and how the Mac is doing, always at the same place under the player. */
@Composable
fun MacRow(navigation: Navigation) {
    val state by navigation.model.mac.state.collectAsStateWithLifecycle()
    val view by navigation.model.mac.sync.view.collectAsStateWithLifecycle()
    val isElsewhere = view.mac?.playing == true
    val needsAttention = view.questions.isNotEmpty()
    Row(
        Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.devices)) {
                navigation.dialog = if (state.mac == null) Dialog.Pair else Dialog.Devices
            },
        Arrangement.SpaceBetween, Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PgIcon(if (isElsewhere) R.drawable.ic_laptop else R.drawable.ic_smartphone, 18.dp)
            Text(stringResource(if (isElsewhere) R.string.plays_on_mac else R.string.this_phone), color = palette.ink, fontSize = 14.sp)
            PgIcon(R.drawable.ic_chevron_down, 16.dp, palette.sub)
        }
        Text(
            if (state.mac == null) stringResource(R.string.pair_with_mac) else "${macName(navigation)} · ${macStatus(navigation)}",
            color = if (needsAttention) palette.warn else if (state.mac == null) palette.accent else palette.sub, fontSize = 14.sp,
            fontWeight = if (state.mac == null) FontWeight.Medium else FontWeight.Normal, maxLines = 1,
        )
    }
}

@Composable
fun DevicesSheet(navigation: Navigation, player: PlayerState, shelf: Shelf) {
    val mac = navigation.model.mac
    val state by mac.state.collectAsStateWithLifecycle()
    val view by mac.sync.view.collectAsStateWithLifecycle()
    val withNetwork = rememberNetwork(navigation)
    Sheet(stringResource(R.string.devices), { navigation.dialog = null }) {
        Fact(stringResource(R.string.this_phone), stringResource(if (player.isPlaying) R.string.playing_here else R.string.paused))
        Fact(macName(navigation), macStatus(navigation))
        if (state.mac == null || state.isForgotten) {
            Paragraph(stringResource(state.problem?.text ?: R.string.unpaired_text), isWarning = state.problem != null)
            PrimaryButton(stringResource(R.string.pair_with_mac)) { navigation.dialog = Dialog.Pair }
            if (state.mac != null) SecondaryButton(stringResource(R.string.unpair), isDanger = true) { navigation.dialog = Dialog.Unpair }
            return@Sheet
        }
        if (view.isConnected) {
            view.mac?.takeIf { it.uid != null || it.playing }?.let { onMac ->
                val title = shelf.books.firstOrNull { it.uid == onMac.uid }?.title ?: stringResource(R.string.unknown_book)
                Note(stringResource(R.string.on_mac_now, listOfNotNull(title, onMac.clock, rate(onMac.ratePercent)).joinToString(" · ")))
            }
            player.book?.let { book -> shelf.books.firstOrNull { it.id == book.id } }?.let { SyncPart(navigation, it, view, shelf) }
        } else {
            val problem = state.problem?.takeIf { it != MacProblem.UNREACHABLE }
            Paragraph(stringResource(problem?.text ?: R.string.offline_text), isWarning = problem != null)
            PrimaryButton(stringResource(if (state.isBusy) R.string.mac_connecting else R.string.check_again)) { withNetwork { mac.connect() } }
            SecondaryButton(stringResource(R.string.type_address)) { withNetwork { navigation.dialog = Dialog.Address(null) } }
        }
        SecondaryButton(stringResource(R.string.unpair), isDanger = true) { navigation.dialog = Dialog.Unpair }
    }
}

/** What can be done with the open [book]: **Synchronizuj**, or a link to the other recording on the Mac. */
@Composable
private fun SyncPart(navigation: Navigation, book: LibraryBook, view: PhoneSync.View, shelf: Shelf) {
    val mac = navigation.model.mac
    val linked = shelf.books.firstOrNull { it.id != book.id && it.uid != null && (it.uid == book.linked || it.linked == book.uid) }
    val similar = shelf.books.firstOrNull { it.isOnlyOnMac && it.uid != null && fold(it.title) == fold(book.title) }
    val theirs = view.states[book.uid]
    view.notice?.let { Note(stringResource(it.text), isWarning = it !is PhoneSync.Notice.SetOnMac && it !is PhoneSync.Notice.SetByMac) }
    when {
        book.uid == null -> Paragraph(stringResource(R.string.refused_checking))
        linked != null && !book.isOnPartner -> {
            view.states[linked.uid]?.clock?.let { Fact(stringResource(R.string.place_on_mac), it) }
            Paragraph(stringResource(R.string.files_differ))
            SecondaryButton(stringResource(R.string.unlink_editions)) {
                navigation.writing {
                    navigation.model.setLinked(book.id, null)
                    navigation.model.setLinked(linked.id, null)
                }
            }
        }
        similar != null && !book.isOnPartner -> {
            Paragraph(stringResource(R.string.link_offer, book.title))
            PrimaryButton(stringResource(R.string.link_editions)) { navigation.writing { navigation.model.setLinked(book.id, similar.uid) } }
        }
        !book.isOnPartner -> Paragraph(stringResource(R.string.refused_no_copy))
        view.notice == PhoneSync.Notice.Refused(SyncRefusal.COPY_DIFFERS) -> theirs?.clock?.let { Fact(stringResource(R.string.place_on_mac), it) }
        else -> {
            PrimaryButton(stringResource(if (view.isSyncing) R.string.synchronizing else R.string.synchronize)) {
                if (!view.isSyncing) navigation.writing { mac.sync.sync() }
            }
            Note(stringResource(R.string.synchronize_note))
        }
    }
}

private val BookState.clock get() = globalMs?.let(::clock)

/** Opens the camera and shows what follows from the code. */
@Composable
fun rememberCodeScanner(mac: MacModel, show: (Dialog) -> Unit): () -> Unit {
    val prompt = stringResource(R.string.scan_prompt)
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val link = result.contents?.let(::parsePairingLink)
        when {
            link is PairingLink.OtherVersion -> mac.report(if (link.version > PROTOCOL_VERSION) MacProblem.PHONE_OUTDATED else MacProblem.MAC_OUTDATED)
            link == null && result.contents != null -> mac.report(MacProblem.OTHER_CODE)
        }
        show(if (link is PairingLink.Offer) Dialog.ConfirmPair(result.contents) else Dialog.Pair)
    }
    return {
        scan.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(prompt).setBeepEnabled(false).setOrientationLocked(false),
        )
    }
}

@Composable
fun PairSheet(navigation: Navigation) {
    val mac = navigation.model.mac
    val state by mac.state.collectAsStateWithLifecycle()
    val withNetwork = rememberNetwork(navigation)
    var code by rememberSaveable { mutableStateOf("") }
    var isWrong by rememberSaveable { mutableStateOf(false) }
    fun check() {
        val parsed = PairingCode.parse(code)
        isWrong = parsed == null
        if (parsed != null) withNetwork {
            mac.pair(parsed, address = null)
            navigation.dialog = Dialog.Devices
        }
    }
    Sheet(stringResource(R.string.pair_with_mac), { navigation.dialog = null }) {
        Paragraph(stringResource(R.string.pair_text))
        state.problem?.takeIf { it != MacProblem.UNREACHABLE }?.let { Note(stringResource(it.text), isWarning = true) }
        PrimaryButton(stringResource(R.string.scan_qr)) { withNetwork(navigation.scanCode) }
        OutlinedTextField(
            code, {
                code = it
                isWrong = false
            },
            Modifier.padding(top = 16.dp).fillMaxWidth(), label = { Text(stringResource(R.string.mac_code)) }, singleLine = true, isError = isWrong,
            supportingText = if (isWrong) ({ Text(stringResource(R.string.code_wrong)) }) else null,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, KeyboardType.Ascii, ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { check() }),
        )
        SecondaryButton(stringResource(R.string.check_code)) { check() }
        LinkButton(stringResource(R.string.type_address), Modifier.padding(top = 8.dp)) {
            val parsed = PairingCode.parse(code)
            isWrong = parsed == null
            if (parsed != null) withNetwork { navigation.dialog = Dialog.Address(parsed) }
        }
    }
}

@Composable
fun ConfirmPairSheet(navigation: Navigation, scanned: String) {
    val offer = parsePairingLink(scanned) as? PairingLink.Offer ?: return
    Sheet(stringResource(R.string.pair_confirm_title), { navigation.dialog = null }) {
        Paragraph(stringResource(R.string.pair_confirm_text, offer.addresses.joinToString()))
        PrimaryButton(stringResource(R.string.connect)) {
            navigation.model.mac.pair(offer)
            navigation.dialog = Dialog.Devices
        }
        SecondaryButton(stringResource(R.string.cancel)) { navigation.dialog = null }
    }
}

@Composable
fun AddressSheet(navigation: Navigation, code: PairingCode?) {
    var address by rememberSaveable { mutableStateOf("") }
    var isWrong by rememberSaveable { mutableStateOf(false) }
    val back = { navigation.dialog = if (code == null) Dialog.Devices else Dialog.Pair }
    fun connect() {
        val typed = address.trim()
        isWrong = !isIpv4Address(typed)
        if (isWrong) return
        if (code == null) navigation.model.mac.connect(typed) else navigation.model.mac.pair(code, typed)
        navigation.dialog = Dialog.Devices
    }
    Sheet(stringResource(R.string.mac_address), { navigation.dialog = null }, back) {
        Paragraph(stringResource(R.string.address_text))
        OutlinedTextField(
            address, {
                address = it
                isWrong = false
            },
            Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.mac_address)) }, singleLine = true, isError = isWrong,
            supportingText = if (isWrong) ({ Text(stringResource(R.string.address_wrong)) }) else null,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { connect() }),
        )
        PrimaryButton(stringResource(R.string.connect)) { connect() }
    }
}

@Composable
fun UnpairSheet(navigation: Navigation) = Sheet(stringResource(R.string.unpair_title), { navigation.dialog = null }, { navigation.dialog = Dialog.Devices }) {
    Paragraph(stringResource(R.string.unpair_text, macName(navigation)))
    SecondaryButton(stringResource(R.string.unpair), isDanger = true) {
        navigation.model.mac.unpair()
        navigation.dialog = Dialog.Devices
    }
    SecondaryButton(stringResource(R.string.cancel)) { navigation.dialog = Dialog.Devices }
}

/** What only the user can decide. It comes up by itself, over whatever page is open. */
@Composable
fun MacQuestions(navigation: Navigation, shelf: Shelf) {
    val sync = navigation.model.mac.sync
    val view by sync.view.collectAsStateWithLifecycle()
    var later by rememberSaveable { mutableStateOf(setOf<String>()) }
    if (view.needsConfirmation) {
        Sheet(stringResource(R.string.sync_active_title), sync::cancel) {
            Paragraph(stringResource(R.string.sync_active_text))
            PrimaryButton(stringResource(R.string.leave_as_is), sync::cancel)
            SecondaryButton(stringResource(R.string.pause_and_sync), onClick = sync::confirm)
        }
        return
    }
    // In the sheet of devices the same question is never put off.
    val question = view.questions.firstOrNull { it.id !in later || navigation.dialog == Dialog.Devices } ?: return
    if (navigation.dialog != null && navigation.dialog != Dialog.Devices) return
    val close = {
        later = later + question.id
        if (navigation.dialog == Dialog.Devices) navigation.dialog = null
    }
    val title = shelf.books.firstOrNull { it.uid == question.uid }?.title.orEmpty()
    val areCyclesDifferent = question.phone.cycle != question.mac.cycle
    Sheet(stringResource(if (areCyclesDifferent) R.string.conflict_cycles_title else R.string.conflict_title), close) {
        Paragraph(stringResource(if (areCyclesDifferent) R.string.conflict_cycles_text else R.string.conflict_text, title))
        if (question.isAnswered) {
            Note(stringResource(R.string.choice_waits))
            return@Sheet
        }
        val phone = stringResource(R.string.this_phone)
        val mac = macName(navigation)
        PrimaryButton(listOfNotNull(phone, question.phone.clock).joinToString(" · ")) { sync.answer(question.id, Side.PHONE) }
        SecondaryButton(listOfNotNull(mac, question.mac.clock).joinToString(" · ")) { sync.answer(question.id, Side.MAC) }
        SecondaryButton(stringResource(R.string.decide_later), onClick = close)
    }
}

/** Asks for the local network, which Android 17 keeps from an app until the user agrees. */
@Composable
private fun rememberNetwork(navigation: Navigation): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var afterPermission by remember { mutableStateOf({}) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { isGranted ->
        if (isGranted) afterPermission() else navigation.model.mac.report(MacProblem.NO_PERMISSION)
    }
    return { action ->
        if (mayUseLocalNetwork(context)) action() else {
            afterPermission = action
            ask.launch(ACCESS_LOCAL_NETWORK)
        }
    }
}

private val MacProblem.text
    get() = when (this) {
        MacProblem.WRONG_CODE -> R.string.problem_wrong_code
        MacProblem.OTHER_MAC -> R.string.problem_other_mac
        MacProblem.NOT_FOUND -> R.string.problem_not_found
        MacProblem.FORGOTTEN -> R.string.problem_forgotten
        MacProblem.UNREACHABLE -> R.string.offline_text
        MacProblem.PHONE_OUTDATED -> R.string.problem_phone_outdated
        MacProblem.MAC_OUTDATED -> R.string.problem_mac_outdated
        MacProblem.OTHER_CODE -> R.string.problem_other_code
        MacProblem.STORAGE -> R.string.problem_storage
        MacProblem.KEY -> R.string.problem_key
        MacProblem.UNPAIRED -> R.string.problem_unpaired
        MacProblem.NO_PERMISSION -> R.string.problem_no_permission
        MacProblem.MAC_STORAGE -> R.string.problem_mac_storage
    }

private val PhoneSync.Notice.text
    get() = when (this) {
        PhoneSync.Notice.SetOnMac -> R.string.sync_set_on_mac
        PhoneSync.Notice.SetByMac -> R.string.sync_set_by_mac
        PhoneSync.Notice.NoAnswer -> R.string.sync_no_answer
        PhoneSync.Notice.Storage -> R.string.sync_storage
        is PhoneSync.Notice.Refused -> when (reason) {
            SyncRefusal.NO_COPY -> R.string.refused_no_copy
            SyncRefusal.COPY_DIFFERS -> R.string.files_differ
            SyncRefusal.STORAGE -> R.string.refused_storage
            SyncRefusal.CONFLICT -> R.string.refused_conflict
            SyncRefusal.GRANT_EXPIRED, SyncRefusal.GRANT_VOID -> R.string.refused_grant
            SyncRefusal.CHECKING -> R.string.refused_checking
            SyncRefusal.ACTIVE, SyncRefusal.STALE, SyncRefusal.BUSY, null -> R.string.refused_changed
        }
    }
