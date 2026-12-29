package pg.audiobook.poc

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import pg.audiobook.domain.PROTOCOL_VERSION
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.isIpv4Address
import pg.audiobook.domain.parsePairingLink

/** Android asks for this permission since version 17 (API 37). */
fun mayUseLocalNetwork(context: Context) =
    Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(ACCESS_LOCAL_NETWORK) == PERMISSION_GRANTED

@Composable
fun MacSection(model: MacModel) {
    val context = LocalContext.current
    val state by model.state.collectAsState()
    var typing by rememberSaveable { mutableStateOf(false) }
    var scanned by rememberSaveable { mutableStateOf<String?>(null) }
    var asksToUnpair by rememberSaveable { mutableStateOf(false) }
    var afterPermission by remember { mutableStateOf({}) }

    val askPermission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) afterPermission() else model.report(MacProblem.NO_PERMISSION)
    }
    fun withNetwork(action: () -> Unit) {
        if (mayUseLocalNetwork(context)) return action()
        afterPermission = action
        askPermission.launch(ACCESS_LOCAL_NETWORK)
    }

    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        when (val link = result.contents?.let(::parsePairingLink)) {
            is PairingLink.Offer -> scanned = result.contents
            is PairingLink.OtherVersion ->
                model.report(if (link.version > PROTOCOL_VERSION) MacProblem.PHONE_OUTDATED else MacProblem.MAC_OUTDATED)
            null -> if (result.contents != null) model.report(MacProblem.OTHER_CODE)
        }
    }
    val scanPrompt = stringResource(R.string.scan_prompt)

    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.mac), style = MaterialTheme.typography.titleMedium)
        val name = state.mac?.name ?: stringResource(R.string.mac)
        Text(
            when {
                state.busy && state.mac == null -> stringResource(R.string.mac_pairing)
                state.busy -> stringResource(R.string.mac_connecting, name)
                state.connected -> stringResource(R.string.mac_connected, name)
                state.mac != null -> stringResource(R.string.mac_offline, name)
                else -> stringResource(R.string.mac_none)
            },
        )
        state.problem?.let { Text(stringResource(it.text), color = MaterialTheme.colorScheme.error) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.mac == null || state.forgotten) {
                Button(
                    {
                        withNetwork {
                            scan.launch(
                                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(scanPrompt)
                                    .setBeepEnabled(false).setOrientationLocked(false),
                            )
                        }
                    },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.add_mac)) }
                OutlinedButton({ withNetwork { typing = true } }, enabled = !state.busy) { Text(stringResource(R.string.type_code)) }
            } else if (!state.connected) {
                Button({ withNetwork { model.connect() } }, enabled = !state.busy) { Text(stringResource(R.string.reconnect)) }
                OutlinedButton({ withNetwork { typing = true } }, enabled = !state.busy) { Text(stringResource(R.string.type_address)) }
            }
            if (state.mac != null) OutlinedButton({ asksToUnpair = true }) { Text(stringResource(R.string.unpair)) }
        }
    }

    if (typing) {
        if (state.mac == null || state.forgotten) CodeDialog({ typing = false }) { code, address ->
            typing = false
            model.pair(code, address)
        } else AddressDialog({ typing = false }) { address ->
            typing = false
            model.connect(address)
        }
    }
    (scanned?.let(::parsePairingLink) as? PairingLink.Offer)?.let { offer ->
        AlertDialog(
            onDismissRequest = { scanned = null },
            title = { Text(stringResource(R.string.pair_title)) },
            text = { Text(stringResource(R.string.pair_text, offer.addresses.joinToString())) },
            confirmButton = {
                TextButton({
                    scanned = null
                    model.pair(offer)
                }) { Text(stringResource(R.string.pair)) }
            },
            dismissButton = { TextButton({ scanned = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (asksToUnpair) AlertDialog(
        onDismissRequest = { asksToUnpair = false },
        title = { Text(stringResource(R.string.unpair_title)) },
        text = { Text(stringResource(R.string.unpair_text)) },
        confirmButton = {
            TextButton({
                asksToUnpair = false
                model.unpair()
            }) { Text(stringResource(R.string.unpair)) }
        },
        dismissButton = { TextButton({ asksToUnpair = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun CodeDialog(dismiss: () -> Unit, pair: (PairingCode, String?) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    val parsed = PairingCode.parse(code)
    val validAddress = address.isBlank() || isIpv4Address(address.trim())
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.type_code)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    code, { code = it }, label = { Text(stringResource(R.string.code)) }, singleLine = true,
                    placeholder = { Text("XXXX-XXXX-XXXX") },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                    ),
                )
                AddressField(address, { address = it }, R.string.address_optional, R.string.address_empty, !validAddress)
            }
        },
        confirmButton = {
            TextButton(
                { parsed?.let { pair(it, address.trim().ifEmpty { null }) } }, enabled = parsed != null && validAddress,
            ) { Text(stringResource(R.string.pair)) }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AddressDialog(dismiss: () -> Unit, connect: (String) -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    val valid = isIpv4Address(address.trim())
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.type_address)) },
        text = { AddressField(address, { address = it }, R.string.address, R.string.address_where, address.isNotBlank() && !valid) },
        confirmButton = { TextButton({ connect(address.trim()) }, enabled = valid) { Text(stringResource(R.string.reconnect)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AddressField(address: String, change: (String) -> Unit, label: Int, hint: Int, isError: Boolean) = OutlinedTextField(
    address, change, label = { Text(stringResource(label)) }, singleLine = true,
    supportingText = { Text(stringResource(if (isError) R.string.address_invalid else hint)) }, isError = isError,
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
)

private val MacProblem.text
    get() = when (this) {
        MacProblem.WRONG_CODE -> R.string.problem_wrong_code
        MacProblem.OTHER_MAC -> R.string.problem_other_mac
        MacProblem.NOT_FOUND -> R.string.problem_not_found
        MacProblem.FORGOTTEN -> R.string.problem_forgotten
        MacProblem.UNREACHABLE -> R.string.problem_unreachable
        MacProblem.PHONE_OUTDATED -> R.string.problem_phone_outdated
        MacProblem.MAC_OUTDATED -> R.string.problem_mac_outdated
        MacProblem.OTHER_CODE -> R.string.problem_other_code
        MacProblem.STORAGE -> R.string.problem_storage
        MacProblem.KEY -> R.string.problem_key
        MacProblem.UNPAIRED -> R.string.problem_unpaired
        MacProblem.NO_PERMISSION -> R.string.problem_no_permission
        MacProblem.MAC_STORAGE -> R.string.problem_mac_storage
        MacProblem.NOT_WOKEN -> R.string.problem_not_woken
    }
