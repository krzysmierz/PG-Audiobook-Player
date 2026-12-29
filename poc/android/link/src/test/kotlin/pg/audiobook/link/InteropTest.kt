package pg.audiobook.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import pg.audiobook.domain.BookState
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.Revision
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.parsePairingLink
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone's rules against the Mac's over a real connection. Both players are simulated, so every case is repeatable. */
abstract class InteropTest {
    @Serializable
    protected data class MacRecord(
        val cycle: String, val revision: Revision, val place: TrackPosition, val furthest: TrackPosition,
        val ratePercent: Int, val rateRevision: Revision, val history: List<HistoryEntry>, val question: String? = null,
    )

    @Serializable
    protected data class MacView(
        val record: MacRecord? = null, val playing: Boolean, val connected: Boolean, val syncing: Boolean,
        val needsConfirmation: Boolean, val notice: String? = null, val questions: Int, val phonePlace: TrackPosition? = null,
        val phoneIsSameBook: Boolean, val transfer: String? = null, val transferNotice: String? = null, val handedOver: String? = null,
        val begins: Int = 0,
    )

    protected val probe = MacProbe()
    protected val link = MacLink(identity, "Pixel", System::currentTimeMillis)
    protected lateinit var pair: PairedMac
    protected var connection: LinkConnection? = null
    protected val phone = SimulatedPlayer()
    protected var clock = 0L
    protected val timers = mutableListOf<Pair<Long, () -> Unit>>()
    protected var sync = newSync()
        private set

    private fun newSync() = PhoneSync(
        phone, { clock }, System::currentTimeMillis, { delay, action -> timers += clock + delay to action },
    ) {}

    /** Messages that match are lost on the way. */
    internal var losesIncoming: (LinkMessage) -> Boolean = { false }
    internal var losesOutgoing: (LinkMessage) -> Boolean = { false }

    /** Runs before the phone handles a message. */
    internal var beforeHandling: (LinkMessage) -> Unit = {}
    internal val received = mutableListOf<LinkMessage>()
    internal val sent = mutableListOf<LinkMessage>()

    @Before
    fun start() {
        probe.launch()
        val offer = assertIs<PairingLink.Offer>(parsePairingLink(probe.tell("offer").substringAfter("LINK ")))
        link.pair(probe.addresses, offer.code, offer.macKeyHash) { pair = it }.first.close()
        settleDisconnect()
        phone.open("a", "b", "c")
        tell("open a,b,c")
    }

    @After
    fun stop() {
        connection?.close()
        probe.close()
    }

    protected fun tell(command: String) = assertEquals("OK", probe.tell(command), command)

    protected val json = Json { ignoreUnknownKeys = true }
    protected fun mac(): MacView = json.decodeFromString(probe.tell("show"))
    protected fun record() = assertNotNull(mac().record)
    protected val mine get() = assertNotNull(phone.openRecord)

    protected fun connect() {
        val opened = link.connect(pair, probe.addresses).first
        connection = opened
        sync.connected { message ->
            sent += message
            if (!losesOutgoing(message)) opened.send(message)
        }
    }

    /** The phone's app is killed and opened again. */
    protected fun crashPhone() {
        connection?.close()
        connection = null
        timers.clear()
        phone.crash()
        sync = newSync()
        disconnect()
    }

    protected fun disconnect() {
        connection?.close()
        connection = null
        sync.disconnected()
        losesIncoming = { false }
        losesOutgoing = { false }
        beforeHandling = {}
        settleDisconnect()
    }

    protected fun settleDisconnect() {
        val end = System.nanoTime() + 5_000_000_000
        while (mac().connected) check(System.nanoTime() < end) { "The Mac did not notice the disconnection" }
    }

    /** Handles what has arrived. `false` when nothing came for 60 ms. */
    protected fun pumpOnce(): Boolean {
        val message = try {
            connection?.receive(60) ?: return false
        } catch (_: LinkException) {
            return false
        }
        received += message
        if (losesIncoming(message)) return true
        beforeHandling(message)
        assertTrue(sync.handle(message), "${message.type} is damaged")
        return true
    }

    protected fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "$what\nphone: ${phone.openRecord}\nview: ${sync.view}\nmac: ${probe.tell("show")}" }
            pumpOnce()
        }
    }

    protected fun quiet() {
        while (pumpOnce()) continue
    }

    /** Both devices hold the same place and revision and nothing waits for an answer. */
    protected fun assertAgreed(track: Int, offsetMs: Long, furthest: TrackPosition = TrackPosition(track, offsetMs)) {
        await("No agreement at $track, $offsetMs") {
            val theirs = record()
            mine.place == TrackPosition(track, offsetMs) && theirs.place == mine.place && theirs.revision == mine.revision
        }
        quiet()
        val theirs = record()
        assertEquals(TrackPosition(track, offsetMs) to TrackPosition(track, offsetMs), mine.place to theirs.place)
        assertEquals(furthest to furthest, mine.furthest to theirs.furthest)
        assertEquals(mine.revision, theirs.revision)
        assertEquals(mine.cycle, theirs.cycle)
        assertEquals(0, mac().questions)
        assertNull(theirs.question)
        assertTrue(sync.view.questions.isEmpty())
        assertFalse(phone.isActive || mac().playing)
    }

    /** Both devices stop at the same place, 10 min into the second file. */
    protected fun agree() {
        phone.play()
        phone.seek(1, 0)
        phone.listen(600_000)
        phone.pauseForSync()
        connect()
        assertAgreed(1, 600_000)
    }

    protected fun listenOffline(ms: Long) {
        phone.play()
        phone.listen(ms)
        phone.pauseForSync()
    }

    protected fun listenOnMac(ms: Long) {
        tell("play")
        tell("listen $ms")
        tell("pause")
    }

    protected fun elapse(ms: Long) {
        clock += ms
        timers.filter { it.first <= clock }.also(timers::removeAll).forEach { it.second() }
    }

    companion object {
        @JvmStatic
        protected lateinit var identity: PhoneIdentity

        @BeforeClass
        @JvmStatic
        fun makeKeys() {
            identity = TestKeys.identity(TestKeys.store())
        }
    }
}
