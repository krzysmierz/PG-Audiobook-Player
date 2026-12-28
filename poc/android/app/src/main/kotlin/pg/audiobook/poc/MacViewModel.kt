package pg.audiobook.poc

import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.Side
import pg.audiobook.link.LinkConnection
import pg.audiobook.link.LinkException
import pg.audiobook.link.LinkFailure
import pg.audiobook.link.MacAddress
import pg.audiobook.link.MacLink
import pg.audiobook.link.PairedMac
import pg.audiobook.link.PhoneIdentity
import pg.audiobook.link.PhoneSync
import pg.audiobook.link.findMacs
import java.io.IOException
import java.security.GeneralSecurityException

const val LINK_PORT = 47820

enum class MacProblem {
    WRONG_CODE, OTHER_MAC, NOT_FOUND, FORGOTTEN, UNREACHABLE, PHONE_OUTDATED, MAC_OUTDATED, OTHER_CODE, STORAGE, KEY, UNPAIRED,
    NO_PERMISSION, MAC_STORAGE,
}

/** [forgotten] means that the Mac refused this phone's key, so only pairing again helps. */
data class MacState(
    val mac: PairedMac? = null, val busy: Boolean = false, val connected: Boolean = false, val problem: MacProblem? = null,
    val forgotten: Boolean = false, val sync: PhoneSync.View = PhoneSync.View(),
)

/** Keeps the link only while the app is open. Playback does not depend on it. */
class MacViewModel(application: Application) : AndroidViewModel(application) {
    private val file = AtomicFile(application.filesDir.resolve("mac.json"))
    private val current = MutableStateFlow(MacState())
    val state: StateFlow<MacState> = current

    private var link: MacLink? = null
    @Volatile private var connection: LinkConnection? = null
    private var job: Job? = null

    /** A cancelled connection may still save the pair while it ends, so everything that changes the pair waits for it. */
    private val turn = Mutex()
    private val main = Handler(Looper.getMainLooper())
    private var sync: PhoneSync? = null

    init {
        viewModelScope.launch {
            PlaybackService.player.collect { player ->
                sync?.disconnected()
                sync = player?.let(::syncFor)
                // The Mac sends its states and questions once per connection.
                if (player != null && current.value.connected) {
                    disconnect()
                    connect()
                }
            }
        }
        current.value = try {
            MacState(mac = if (file.baseFile.exists()) Json.decodeFromString<PairedMac>(file.readFully().decodeToString()) else null)
        } catch (_: IOException) {
            MacState(problem = MacProblem.STORAGE)
        } catch (_: SerializationException) {
            MacState(problem = MacProblem.STORAGE)
        }
    }

    private fun syncFor(player: BookPlayer) = PhoneSync(
        player, SystemClock::elapsedRealtime, System::currentTimeMillis,
        after = { delayMs, action -> main.postDelayed(action, delayMs) },
        log = { Log.i("PhoneSync", it) },
    ) { view -> current.update { it.copy(sync = view) } }

    fun synchronize() = sync?.sync()

    fun confirmSync() = sync?.confirm()

    fun cancelSync() = sync?.cancel()

    fun answer(question: PhoneSync.Question, choice: Side) = sync?.answer(question, choice)

    fun report(problem: MacProblem) {
        current.update { it.copy(problem = problem) }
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
        if (current.value.mac == null || job?.isActive == true) return
        run(pairing = false) {
            val mac = current.value.mac!!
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
                previous?.cancel()
                turn.withLock {
                    try {
                        forget()
                        current.value = MacState()
                    } catch (_: IOException) {
                        report(MacProblem.STORAGE)
                    }
                }
            }
        }
    }

    override fun onCleared() {
        connection?.close()
    }

    private fun run(pairing: Boolean, open: (MacLink) -> Pair<LinkConnection, PairedMac>) {
        job?.cancel()
        job = viewModelScope.launch { turn.withLock { hold(pairing, open) } }
    }

    /** Connects and stays until the connection ends. */
    private suspend fun hold(pairing: Boolean, open: (MacLink) -> Pair<LinkConnection, PairedMac>) {
        // An unpairing may have just ended. Connecting now would bring the removed Mac back.
        if (!pairing && current.value.mac == null) return
        current.update { it.copy(busy = true, connected = false, problem = null) }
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
            current.update { it.copy(busy = false, connected = true) }
            sync?.connected(connection!!)
            val unpaired = runInterruptible(Dispatchers.IO) { link!!.serve(connection!!, { main.post(it) }) { sync } }
            if (unpaired) {
                forget()
                current.value = MacState()
            }
            problem = if (unpaired) MacProblem.UNPAIRED else MacProblem.UNREACHABLE
        } catch (error: LinkException) {
            problem = problem(error.failure, pairing)
            if (problem == MacProblem.FORGOTTEN) current.update { it.copy(forgotten = true) }
        } catch (_: IOException) {
            problem = MacProblem.STORAGE
        } catch (_: GeneralSecurityException) {
            problem = MacProblem.KEY
        } finally {
            connection?.close()
            connection = null
            sync?.disconnected()
            current.update { it.copy(busy = false, connected = false, problem = problem) }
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
        val content = Json.encodeToString(mac).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(content)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
        // AtomicFile only logs a failed rename or removal.
        if (!file.readFully().contentEquals(content)) throw IOException("mac.json not saved")
        current.update { it.copy(mac = mac, forgotten = false) }
    }

    private fun forget() {
        file.delete()
        if (file.baseFile.exists()) throw IOException("mac.json not removed")
    }
}
