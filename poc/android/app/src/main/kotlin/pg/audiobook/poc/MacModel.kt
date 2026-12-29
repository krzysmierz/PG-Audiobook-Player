package pg.audiobook.poc

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import pg.audiobook.link.PhoneTransfer
import pg.audiobook.link.findMacs
import pg.audiobook.link.sendMagicPacket
import java.io.IOException
import java.security.GeneralSecurityException

const val LINK_PORT = 47820

enum class MacProblem {
    WRONG_CODE, OTHER_MAC, NOT_FOUND, FORGOTTEN, UNREACHABLE, PHONE_OUTDATED, MAC_OUTDATED, OTHER_CODE, STORAGE, KEY, UNPAIRED,
    NO_PERMISSION, MAC_STORAGE, NOT_WOKEN,
}

/** [forgotten] means that the Mac refused this phone's key, so only pairing again helps. */
data class MacState(
    val mac: PairedMac? = null, val busy: Boolean = false, val connected: Boolean = false, val problem: MacProblem? = null,
    val forgotten: Boolean = false, val sync: PhoneSync.View = PhoneSync.View(),
    /** **Wybudź i przenieś** is trying to reach the Mac. */
    val waking: Boolean = false,
    /** The sound went to the Mac and nobody has listened here since (D-11). */
    val isMacSession: Boolean = false,
)

/**
 * Keeps the link while the app is open, and without it as long as somebody listens: here, or on the Mac after a transfer.
 * Playback does not depend on it. Lives as long as the process, because [PlaybackService] needs it too. Main thread only.
 */
class MacModel private constructor(private val context: Context) {
    private val scope = MainScope()
    private val file = AtomicFile(context.filesDir.resolve("mac.json"))
    private val current = MutableStateFlow(MacState())
    val state: StateFlow<MacState> = current

    private var isVisible = false

    /** When the listening stopped. Null while it goes on or before the first one. */
    private var quietSinceMs: Long? = null
    private var isListening = false

    private data class Listening(val book: String?, val cycle: String?)

    /** What the user asked to move once the Mac wakes. Only this listening may move. */
    private var toHandOver: Listening? = null
    private val handOverAfterWaking = Runnable {
        val asked = toHandOver ?: return@Runnable
        stopWaking()
        if (asked == listening()) sync?.transfer?.handOver()
    }

    private var link: MacLink? = null
    @Volatile private var connection: LinkConnection? = null
    private var job: Job? = null

    /** A cancelled connection may still save the pair while it ends, so everything that changes the pair waits for it. */
    private val turn = Mutex()
    private val main = Handler(Looper.getMainLooper())
    private var sync: PhoneSync? = null

    init {
        scope.launch {
            PlaybackService.player.collect { player ->
                sync?.disconnected()
                sync = player?.let(::syncFor)
                listeningChanged()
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
    ) { view ->
        val started = view.transfer.notice == PhoneTransfer.Notice.StartedThere && current.value.sync.transfer.notice != view.transfer.notice
        val asks = view.transfer.progress == PhoneTransfer.Progress.ASKING
        val asked = current.value.sync.transfer.progress == PhoneTransfer.Progress.ASKING
        current.update { it.copy(sync = view, isMacSession = it.isMacSession || started) }
        // The result can come long after the pause, from a Mac that has stopped since. The session must still end.
        if (started && !isListening) startHold()
        if (asks && !asked) TakeoverNotification.show(context, sync?.transfer?.askingId.orEmpty())
        if (asked && !asks) TakeoverNotification.hide(context)
        listeningChanged()
    }

    // Lifetime of the link

    fun appShown() {
        isVisible = true
        connect()
    }

    fun appHidden() {
        isVisible = false
        if (!isWanted) disconnect()
    }

    private val isWanted get() = isVisible || isHeld

    /** Media3 keeps its service in the foreground for the same 10 min after a pause, and without it the network is cut off. */
    private val isHeld: Boolean
        get() = isListening || quietSinceMs?.let { SystemClock.elapsedRealtime() - it < HOLD_MS } == true

    /** Somebody has started or stopped listening on either device. */
    fun listeningChanged() {
        val here = PlaybackService.player.value?.isActive == true
        if (here) current.update { it.copy(isMacSession = false) }
        if (toHandOver != null && toHandOver != listening()) cancelTransfer()
        val listens = here || (current.value.isMacSession && current.value.sync.mac?.playing == true)
        if (listens == isListening) return
        isListening = listens
        if (listens) {
            quietSinceMs = null
            if (here && !current.value.connected) connect()
            return
        }
        startHold()
    }

    private fun listening() = PlaybackService.player.value?.takeIf { it.isActive }?.let { Listening(it.openBook, it.openRecord?.cycle) }

    private fun startHold() {
        quietSinceMs = SystemClock.elapsedRealtime()
        main.postDelayed(::endHold, HOLD_MS)
    }

    private fun endHold() {
        if (isHeld) return
        current.update { it.copy(isMacSession = false) }
        if (!isVisible) disconnect()
    }

    // Transfer

    fun handOver() {
        if (current.value.waking) return
        if (current.value.connected) sync?.transfer?.handOver() else wakeAndHandOver()
    }

    fun takeOver() = sync?.transfer?.takeOver()

    fun tapped(id: String? = null) = sync?.transfer?.let { if (id == null) it.tapped() else it.tapped(id) }

    fun cancelTransfer() {
        if (!current.value.waking) return sync?.transfer?.cancel() ?: Unit
        stopWaking()
        if (!current.value.connected) disconnect()
    }

    private fun stopWaking() {
        toHandOver = null
        current.update { it.copy(waking = false) }
    }

    /** The phone plays on until the Mac answers `PREPARE`. */
    private fun wakeAndHandOver() {
        if (current.value.mac == null || !mayUseLocalNetwork(context)) return
        run(waking = listening() ?: return) { link ->
            var opened: Pair<LinkConnection, PairedMac>? = null
            // The time limit interrupts it.
            while (opened == null) {
                val mac = current.value.mac!!
                // Packets can get lost.
                mac.hardwareAddress?.let { address -> repeat(3) { sendMagicPacket(mac.address.host, address) } }
                opened = try {
                    openPaired(link)
                } catch (error: LinkException) {
                    if (error.failure == LinkFailure.UNREACHABLE) null else throw error
                }
            }
            opened
        }
    }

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
        address?.let { listOf(MacAddress(it, LINK_PORT)) } ?: findMacs(context)
    }

    private fun pair(code: PairingCode, macKeyHash: ByteArray?, addresses: () -> List<MacAddress>) = run(pairing = true) {
        it.pair(addresses(), code, macKeyHash, ::save)
    }

    /** A typed [address] is the last resort when the Mac's address changed and the network blocks discovery. */
    fun connect(address: String? = null) {
        if (current.value.mac == null || !mayUseLocalNetwork(context)) return
        if (current.value.busy || current.value.connected) return
        run { link ->
            if (address == null) openPaired(link)
            else link.connect(current.value.mac!!, listOf(MacAddress(address, LINK_PORT)))
        }
    }

    private fun openPaired(link: MacLink): Pair<LinkConnection, PairedMac> {
        val mac = current.value.mac!!
        return try {
            link.connect(mac, listOf(mac.address))
        } catch (error: LinkException) {
            // The address may belong to another device now, so look for the paired Mac before giving up.
            if (error.failure != LinkFailure.UNREACHABLE && error.failure != LinkFailure.WRONG_MAC) throw error
            link.connect(mac, findMacs(context))
        }
    }

    fun disconnect() {
        job?.cancel()
        // The cancelled job ends later, and until then connect() would take the old connection for a working one.
        current.update { it.copy(busy = false, waking = false, connected = false) }
    }

    fun unpair() {
        val previous = job
        job = scope.launch {
            // Leaving the app must not stop this halfway.
            withContext(NonCancellable) {
                connection?.let { open -> runInterruptible(Dispatchers.IO) { link?.unpair(open) } }
                previous?.cancel()
                turn.withLock {
                    try {
                        forget()
                        sync?.unpaired()
                        current.value = MacState()
                    } catch (_: IOException) {
                        report(MacProblem.STORAGE)
                    }
                }
            }
        }
    }

    private fun run(pairing: Boolean = false, waking: Listening? = null, open: (MacLink) -> Pair<LinkConnection, PairedMac>) {
        job?.cancel()
        job = scope.launch {
            val wasConnected = turn.withLock { hold(pairing, waking, open) }
            if (canRetry && (wasConnected || isHeld)) reconnect()
        }
    }

    /** A lost connection comes back by itself. A transfer without a result needs it most. */
    private suspend fun reconnect() {
        var delays = RETRIES_S.iterator()
        while (delays.hasNext()) {
            delay(delays.next() * 1_000L)
            if (!isWanted || current.value.mac == null || current.value.forgotten) return
            val wasConnected = turn.withLock { hold(pairing = false, waking = null, ::openPaired) }
            if (!canRetry) return
            if (wasConnected) delays = RETRIES_S.iterator()
        }
    }

    /** Trying again would not help with other problems, and it would hide the message about them. */
    private val canRetry get() = current.value.problem == MacProblem.UNREACHABLE

    /** Connects and stays until the connection ends. `false` when there was none. */
    private suspend fun hold(pairing: Boolean, waking: Listening?, open: (MacLink) -> Pair<LinkConnection, PairedMac>): Boolean {
        // An unpairing may have just ended. Connecting now would bring the removed Mac back.
        if (!pairing && current.value.mac == null) return false
        if (waking != null && waking != listening()) return false
        // Set only here, because the end of the previous connection clears it.
        toHandOver = waking
        current.update { it.copy(busy = true, waking = waking != null, connected = false, problem = null) }
        var problem: MacProblem? = null
        var wasConnected = false
        try {
            withTimeoutOrNull(if (waking != null) WAKE_MS else Long.MAX_VALUE) {
                runInterruptible(Dispatchers.IO) {
                    val link = link ?: MacLink(
                        PhoneIdentity.stored("link"), Build.MODEL, SystemClock::elapsedRealtime,
                    ).also { link = it }
                    val (opened, mac) = open(link)
                    connection = opened
                    save(mac)
                }
            } ?: throw LinkException(LinkFailure.UNREACHABLE)
            wasConnected = true
            current.update { it.copy(busy = false, connected = true) }
            sync?.connected(connection!!)
            // The Mac first settles the places changed while it slept, and refuses a transfer until then.
            if (toHandOver != null) main.postDelayed(handOverAfterWaking, 500)
            val unpaired = runInterruptible(Dispatchers.IO) { link!!.serve(connection!!, { main.post(it) }) { sync } }
            if (unpaired) {
                forget()
                sync?.unpaired()
                current.value = MacState()
            }
            problem = if (unpaired) MacProblem.UNPAIRED else MacProblem.UNREACHABLE
        } catch (error: LinkException) {
            problem = if (waking != null && error.failure == LinkFailure.UNREACHABLE) MacProblem.NOT_WOKEN else problem(error.failure, pairing)
            if (problem == MacProblem.FORGOTTEN) current.update { it.copy(forgotten = true) }
        } catch (_: IOException) {
            problem = MacProblem.STORAGE
        } catch (_: GeneralSecurityException) {
            problem = MacProblem.KEY
        } finally {
            connection?.close()
            connection = null
            sync?.disconnected()
            toHandOver = null
            main.removeCallbacks(handOverAfterWaking)
            current.update { it.copy(busy = false, waking = false, connected = false, problem = problem) }
        }
        return wasConnected && problem == MacProblem.UNREACHABLE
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

    companion object {
        private const val HOLD_MS = 600_000L
        private const val WAKE_MS = 30_000L
        private val RETRIES_S = listOf(1, 2, 5, 10, 30) + List(10) { 60 }

        @SuppressLint("StaticFieldLeak") // Holds only the application context.
        private var instance: MacModel? = null

        fun get(context: Context) = instance ?: MacModel(context.applicationContext).also { instance = it }
    }
}
