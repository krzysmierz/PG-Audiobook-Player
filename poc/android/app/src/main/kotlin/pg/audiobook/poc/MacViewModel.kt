package pg.audiobook.poc

import android.app.Application
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.link.LinkConnection
import pg.audiobook.link.LinkException
import pg.audiobook.link.LinkFailure
import pg.audiobook.link.MacAddress
import pg.audiobook.link.MacLink
import pg.audiobook.link.PairedMac
import pg.audiobook.link.PhoneIdentity
import pg.audiobook.link.findMacs
import java.io.IOException
import java.security.GeneralSecurityException

const val LINK_PORT = 47820

enum class MacProblem {
    WRONG_CODE, OTHER_MAC, NOT_FOUND, FORGOTTEN, UNREACHABLE, PHONE_OUTDATED, MAC_OUTDATED, OTHER_CODE, STORAGE, KEY, UNPAIRED,
    NO_PERMISSION, MAC_STORAGE,
}

data class MacState(
    val mac: PairedMac? = null, val busy: Boolean = false, val connected: Boolean = false, val problem: MacProblem? = null,
)

/** Keeps the link only while the app is open. Playback does not depend on it. */
class MacViewModel(application: Application) : AndroidViewModel(application) {
    private val file = AtomicFile(application.filesDir.resolve("mac.json"))
    private val current = MutableStateFlow(MacState())
    val state: StateFlow<MacState> = current

    private var link: MacLink? = null
    private var connection: LinkConnection? = null
    private var job: Job? = null

    init {
        current.value = try {
            MacState(mac = if (file.baseFile.exists()) Json.decodeFromString<PairedMac>(file.readFully().decodeToString()) else null)
        } catch (_: IOException) {
            MacState(problem = MacProblem.STORAGE)
        } catch (_: SerializationException) {
            MacState(problem = MacProblem.STORAGE)
        }
    }

    fun report(problem: MacProblem) {
        current.value = current.value.copy(problem = problem)
    }

    fun pair(offer: PairingLink.Offer) = pair(offer.code, offer.macKeyHash) { offer.addresses.map { MacAddress(it, offer.port) } }

    /** Without an address the phone asks every Mac on the network. Only the one showing this code can answer. */
    fun pair(code: PairingCode, address: String?) = pair(code, null) {
        address?.let { listOf(MacAddress(it, LINK_PORT)) } ?: findMacs(getApplication())
    }

    private fun pair(code: PairingCode, macKeyHash: ByteArray?, addresses: () -> List<MacAddress>) = run(pairing = true) {
        it.pair(addresses(), code, macKeyHash, ::save)
    }

    /** A typed [address] is the last resort when the Mac's address changed and the network blocks discovery. */
    fun connect(address: String? = null) {
        val mac = current.value.mac ?: return
        if (job?.isActive == true) return
        run(pairing = false) {
            if (address != null) return@run it.connect(mac, listOf(MacAddress(address, LINK_PORT)))
            try {
                it.connect(mac, listOf(mac.address))
            } catch (error: LinkException) {
                // The address may belong to another device now, so look for the paired Mac before giving up.
                if (error.failure != LinkFailure.UNREACHABLE && error.failure != LinkFailure.WRONG_MAC) throw error
                it.connect(mac, findMacs(getApplication()))
            }
        }
    }

    fun disconnect() {
        job?.cancel()
    }

    fun unpair() {
        val previous = job
        job = viewModelScope.launch {
            // Leaving the app must not stop this halfway.
            withContext(NonCancellable) {
                connection?.let { open -> runInterruptible(Dispatchers.IO) { link?.unpair(open) } }
                // A connection attempt that is just ending could otherwise save the pair again.
                previous?.cancelAndJoin()
                file.delete()
                current.value = MacState()
            }
        }
    }

    override fun onCleared() {
        connection?.close()
    }

    private fun run(pairing: Boolean, open: (MacLink) -> Pair<LinkConnection, PairedMac>) {
        val previous = job
        previous?.cancel()
        job = viewModelScope.launch {
            previous?.join()
            current.value = current.value.copy(busy = true, connected = false, problem = null)
            var problem: MacProblem? = null
            try {
                runInterruptible(Dispatchers.IO) {
                    val link = link ?: MacLink(
                        PhoneIdentity.stored("link"), Build.MODEL, SystemClock::elapsedRealtime,
                    ).also { link = it }
                    val (opened, mac) = open(link)
                    connection = opened
                    save(mac)
                }
                current.value = current.value.copy(busy = false, connected = true)
                val unpaired = runInterruptible(Dispatchers.IO) { link!!.awaitUnpair(connection!!) }
                if (unpaired) {
                    file.delete()
                    current.value = MacState()
                }
                problem = if (unpaired) MacProblem.UNPAIRED else MacProblem.UNREACHABLE
            } catch (error: LinkException) {
                problem = problem(error.failure, pairing)
            } catch (_: IOException) {
                problem = MacProblem.STORAGE
            } catch (_: GeneralSecurityException) {
                problem = MacProblem.KEY
            } finally {
                connection?.close()
                connection = null
                current.value = current.value.copy(busy = false, connected = false, problem = problem)
            }
        }
    }

    private fun problem(failure: LinkFailure, pairing: Boolean) = when (failure) {
        LinkFailure.REFUSED -> if (pairing) MacProblem.WRONG_CODE else MacProblem.FORGOTTEN
        LinkFailure.WRONG_MAC -> if (pairing) MacProblem.OTHER_MAC else MacProblem.UNREACHABLE
        LinkFailure.UNREACHABLE -> if (pairing) MacProblem.NOT_FOUND else MacProblem.UNREACHABLE
        LinkFailure.PHONE_OUTDATED -> MacProblem.PHONE_OUTDATED
        LinkFailure.MAC_OUTDATED -> MacProblem.MAC_OUTDATED
        LinkFailure.MAC_STORAGE -> MacProblem.MAC_STORAGE
    }

    private fun save(mac: PairedMac) {
        val stream = file.startWrite()
        try {
            stream.write(Json.encodeToString(mac).encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
        current.value = current.value.copy(mac = mac)
    }
}
