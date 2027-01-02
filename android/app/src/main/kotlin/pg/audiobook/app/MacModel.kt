package pg.audiobook.app

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.SyncedBooks
import pg.audiobook.link.Greeting
import pg.audiobook.link.LinkConnection
import pg.audiobook.link.LinkException
import pg.audiobook.link.LinkFailure
import pg.audiobook.link.LinkedMac
import pg.audiobook.link.MacAddress
import pg.audiobook.link.MacLink
import pg.audiobook.link.PairedMac
import pg.audiobook.link.PhoneIdentity
import pg.audiobook.link.PhoneSync
import pg.audiobook.link.findMacs


/** Android asks for this permission since version 17 (API 37). */
fun mayUseLocalNetwork(context: Context) =
    Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(ACCESS_LOCAL_NETWORK) == PERMISSION_GRANTED

enum class MacProblem {
    WRONG_CODE, OTHER_MAC, NOT_FOUND, FORGOTTEN, UNREACHABLE, PHONE_OUTDATED, MAC_OUTDATED, OTHER_CODE, STORAGE, KEY, UNPAIRED,
    NO_PERMISSION, MAC_STORAGE,
}

data class MacState(
    val mac: PairedMac? = null, val isBusy: Boolean = false, val problem: MacProblem? = null,
    /** The Mac refused the key of this phone, so only pairing again helps. */
    val isForgotten: Boolean = false,
)

/**
 * Keeps the link while the app is open, and without it while somebody listens here and 10 min longer (K-7). Playback does
 * not depend on it. Lives as long as the process. Main thread only.
 */
class MacModel(
    private val context: Context, private val scope: CoroutineScope, private val books: SyncedBooks, private val forgetPartner: suspend () -> Unit,
    /** Waits until the library is open. */
    private val awaitReady: suspend () -> Unit,
) {
    val sync = PhoneSync(books, scope, SystemClock::elapsedRealtime)
    /** The separate copy for tests talks to its own copy on the Mac. */
    private val port = if (".proba" in context.packageName) 47822 else 47821
    private val file = AtomicFile(context.filesDir.resolve("mac.json"))
    private val current = MutableStateFlow(MacState())
    val state: StateFlow<MacState> = current

    private var isVisible = false
    private var isListening = false

    /** When the listening stopped. Null while it goes on or before the first one. */
    private var quietSinceMs: Long? = null

    private val link by lazy { MacLink(PhoneIdentity.stored("link"), SystemClock::elapsedRealtime) }
    @Volatile private var connection: LinkConnection? = null
    private var job: Job? = null

    /** A cancelled connection may still save the pair while it ends, so everything that changes the pair waits for it. */
    private val turn = Mutex()
    private val main = Handler(Looper.getMainLooper())

    init {
        current.value = try {
            MacState(mac = if (file.baseFile.exists()) Json.decodeFromString<PairedMac>(file.readFully().decodeToString()) else null)
        } catch (_: IOException) {
            MacState(problem = MacProblem.STORAGE)
        } catch (_: SerializationException) {
            MacState(problem = MacProblem.STORAGE)
        }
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
    private val isHeld get() = isListening || quietSinceMs?.let { SystemClock.elapsedRealtime() - it < HOLD_MS } == true

    fun listeningChanged(isPlaying: Boolean) {
        if (isPlaying == isListening) return
        isListening = isPlaying
        if (isPlaying) {
            quietSinceMs = null
            connect()
            return
        }
        quietSinceMs = SystemClock.elapsedRealtime()
        main.postDelayed({ if (!isWanted) disconnect() }, HOLD_MS)
    }

    // Connection

    fun report(problem: MacProblem) = current.update { it.copy(problem = problem) }

    fun pair(offer: PairingLink.Offer) = pair(offer.code, offer.macKeyHash) { offer.addresses.map { MacAddress(it, offer.port) } }

    /** Without an address the phone asks every Mac on the network. Only the one showing this code can answer. */
    fun pair(code: PairingCode, address: String?) = pair(code, null) {
        address?.let { listOf(MacAddress(it, port)) } ?: findMacs(context)
    }

    private fun pair(code: PairingCode, macKeyHash: ByteArray?, addresses: () -> List<MacAddress>) =
        run(isPairing = true) { me -> link.pair(addresses(), code, macKeyHash, me, ::save) }

    /** A typed [address] is the last resort when the Mac's address changed and the network blocks discovery. */
    fun connect(address: String? = null) {
        if (current.value.mac == null || !mayUseLocalNetwork(context)) return
        if (current.value.isBusy || sync.view.value.isConnected) return
        run { me -> if (address == null) openPaired(me) else link.connect(current.value.mac!!, listOf(MacAddress(address, port)), me) }
    }

    private fun openPaired(me: Greeting): LinkedMac {
        val mac = current.value.mac!!
        return try {
            link.connect(mac, listOf(mac.address), me)
        } catch (error: LinkException) {
            // The address may belong to another device now, so look for the paired Mac before giving up.
            if (error.failure != LinkFailure.UNREACHABLE && error.failure != LinkFailure.WRONG_MAC) throw error
            link.connect(mac, findMacs(context), me)
        }
    }

    fun disconnect() {
        job?.cancel()
        sync.disconnected()
        // The cancelled job ends later, and until then connect() would take the old connection for a working one.
        current.update { it.copy(isBusy = false) }
    }

    /** The library is replaced, and with it the counters that the Mac knows. */
    suspend fun pauseFor(work: suspend () -> Unit) {
        disconnect()
        turn.withLock { work() }
        if (isWanted) connect()
    }

    fun unpair() {
        val previous = job
        job = scope.launch {
            // Leaving the app must not stop this halfway.
            withContext(NonCancellable) {
                connection?.let { open -> runInterruptible(Dispatchers.IO) { link.unpair(open) } }
                previous?.cancel()
                sync.disconnected()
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

    private fun run(isPairing: Boolean = false, open: (Greeting) -> LinkedMac) {
        job?.cancel()
        job = scope.launch {
            awaitReady()
            turn.withLock { hold(isPairing, open) }
            if (canRetry) reconnect()
        }
    }

    /** A lost connection comes back by itself. */
    private suspend fun reconnect() {
        var delays = RETRIES_S.iterator()
        while (delays.hasNext()) {
            delay(delays.next() * 1_000L)
            if (!isWanted || current.value.mac == null || current.value.isForgotten) return
            val wasConnected = turn.withLock { hold(isPairing = false, ::openPaired) }
            if (!canRetry) return
            if (wasConnected) delays = RETRIES_S.iterator()
        }
    }

    /** Trying again would not help with other problems, and it would hide the message about them. */
    private val canRetry get() = current.value.problem == MacProblem.UNREACHABLE

    /** Connects and stays until the connection ends. `false` when there was none. */
    private suspend fun hold(isPairing: Boolean, open: (Greeting) -> LinkedMac): Boolean {
        // An unpairing may have just ended. Connecting now would bring the removed Mac back.
        if (!isPairing && current.value.mac == null) return false
        current.update { it.copy(isBusy = true, problem = null) }
        var problem: MacProblem? = null
        var wasConnected = false
        try {
            val me = Greeting(Build.MODEL, books.installation, books.received())
            val linked = runInterruptible(Dispatchers.IO) {
                open(me).also {
                    connection = it.connection
                    save(it.mac)
                }
            }
            wasConnected = true
            current.update { it.copy(isBusy = false) }
            val isUnpaired = runInterruptible(Dispatchers.IO) { link.serve(linked, sync) { main.post(it) } }
            if (isUnpaired) {
                forget()
                current.value = MacState()
            }
            problem = if (isUnpaired) MacProblem.UNPAIRED else MacProblem.UNREACHABLE
        } catch (error: LinkException) {
            Log.w("MacModel", "No connection with the Mac", error)
            problem = problem(error.failure, isPairing)
            if (problem == MacProblem.FORGOTTEN) current.update { it.copy(isForgotten = true) }
        } catch (_: IOException) {
            problem = MacProblem.STORAGE
        } catch (_: GeneralSecurityException) {
            problem = MacProblem.KEY
        } finally {
            connection?.close()
            connection = null
            sync.disconnected()
            current.update { it.copy(isBusy = false, problem = problem) }
        }
        return wasConnected && problem == MacProblem.UNREACHABLE
    }

    private fun problem(failure: LinkFailure, isPairing: Boolean) = when (failure) {
        LinkFailure.REFUSED -> if (isPairing) MacProblem.WRONG_CODE else MacProblem.FORGOTTEN
        LinkFailure.WRONG_MAC -> if (isPairing) MacProblem.OTHER_MAC else MacProblem.UNREACHABLE
        LinkFailure.UNREACHABLE -> if (isPairing) MacProblem.NOT_FOUND else MacProblem.UNREACHABLE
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
        current.update { it.copy(mac = mac, isForgotten = false) }
    }

    private suspend fun forget() {
        file.delete()
        if (file.baseFile.exists()) throw IOException("mac.json not removed")
        forgetPartner()
    }

    private companion object {
        const val HOLD_MS = 600_000L
        val RETRIES_S = listOf(1, 2, 5, 10, 30) + List(10) { 60 }
    }
}
