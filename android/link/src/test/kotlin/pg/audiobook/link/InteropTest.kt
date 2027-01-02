package pg.audiobook.link

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.Revision
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.parsePairingLink

/** The phone against the Mac over a real connection, both with their real libraries. Only the players are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
abstract class InteropTest {
    @Serializable
    protected data class MacHistory(val cycle: String, val place: TrackPosition, val isUndone: Boolean)

    @Serializable
    protected data class MacBook(
        val title: String, val uid: String? = null, val copy: String? = null, val cover: String? = null, val cycle: String, val place: TrackPosition,
        val furthest: TrackPosition, val revision: Revision, val isFinished: Boolean, val isShelved: Boolean, val hasCopy: Boolean,
        val ratePercent: Int, val files: Int, val history: List<MacHistory>, val question: String? = null,
    )

    @Serializable
    protected data class MacView(
        val installation: String, val books: List<MacBook>, val skipForwardMs: Long, val isReady: Boolean, val isPlaying: Boolean, val isSyncing: Boolean,
        val needsConfirmation: Boolean, val questions: Int, val notice: String? = null, val phonePlace: TrackPosition? = null,
    )

    @get:Rule
    val temporary = TemporaryFolder()
    private val probe = MacProbe()
    private val link = MacLink(identity, System::currentTimeMillis)
    private lateinit var pair: PairedMac
    private var connection: LinkConnection? = null
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "main") }.asCoroutineDispatcher()

    protected val phoneContext get() = dispatcher

    @Volatile
    protected var clock = 0L
    protected lateinit var phone: TestPhone
    protected lateinit var phoneFiles: File
    protected lateinit var macFiles: File

    /** Messages that match are lost on the way. */
    internal var losesIncoming: (LinkMessage) -> Boolean = { false }
    internal var losesOutgoing: (LinkMessage) -> Boolean = { false }

    /** Runs on the main thread before the phone handles a message. */
    internal var beforeHandling: (LinkMessage) -> Unit = {}
    internal val received = ConcurrentLinkedQueue<LinkMessage>()
    internal val sent = ConcurrentLinkedQueue<LinkMessage>()

    @Before
    fun start() {
        probe.launch()
        phoneFiles = temporary.newFolder("telefon").canonicalFile
        macFiles = temporary.newFolder("mac").canonicalFile
        phone = TestPhone(temporary.newFolder("baza"), dispatcher) { clock }
        val offer = assertIs<PairingLink.Offer>(parsePairingLink(probe.tell("offer").substringAfter("LINK ")))
        link.pair(probe.addresses, offer.code, offer.macKeyHash, greeting()) { pair = it }.connection.close()
        settleDisconnect()
    }

    @After
    fun stop() {
        connection?.close()
        probe.close()
        if (::phone.isInitialized) phone.close()
        dispatcher.close()
    }

    private fun greeting() = Greeting("Pixel", phone.library.installation, runBlocking { phone.shared.received() })

    protected fun tell(command: String) = assertEquals("OK", probe.tell(command), command)
    protected fun ask(command: String): String = probe.tell(command)
    protected fun mac(): MacView = probe.tell("show").let { json.decodeFromString(it) }
    protected fun onMac(title: String): MacBook = mac().books.single { it.title == title }

    // Files

    /** 100 s each. Every letter is another recording. */
    protected fun book(folder: File, title: String, recordings: String = "abc") = recordings.forEachIndexed { index, recording ->
        val frame = ByteArray(104) { recording.code.toByte() }
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x10, 0).copyInto(frame)
        val file = folder.resolve("$title/0${index + 1}.mp3").apply { parentFile!!.mkdirs() }
        file.writeBytes(ByteArray(104 * 3829) { frame[it % 104] })
    }

    protected fun importBoth() {
        phone.import(phoneFiles)
        tell("import ${macFiles.path}")
    }

    /** The same book open on both devices. */
    protected fun shareBook(title: String = "Lalka") {
        book(phoneFiles, title)
        book(macFiles, title)
        importBoth()
        phone.open(title)
        tell("open $title")
    }

    // Connection

    protected fun connect() {
        val opened = link.connect(pair, probe.addresses, greeting())
        connection = opened.connection
        var receive: (LinkMessage) -> Unit = {}
        phone.onMain {
            receive = phone.sync.connected(opened.greeting, { message ->
                sent += message
                if (!losesOutgoing(message)) opened.connection.send(message)
            }, opened.connection::close)
        }
        thread(isDaemon = true) {
            while (true) {
                val message = try {
                    opened.connection.receive(null)
                } catch (_: LinkException) {
                    return@thread
                }
                received += message
                if (!losesIncoming(message)) phone.onMain {
                    beforeHandling(message)
                    receive(message)
                }
            }
        }
    }

    /** Waits until the catalogue and the places from before the connection are on both devices. */
    protected fun connectAndSettle() {
        connect()
        await("the exchange") { view.isReady && mac().isReady }
        quiet()
    }

    protected fun disconnect() {
        connection?.close()
        connection = null
        phone.onMain { phone.sync.disconnected() }
        losesIncoming = { false }
        losesOutgoing = { false }
        beforeHandling = {}
        settleDisconnect()
        received.clear()
        sent.clear()
    }

    private fun settleDisconnect() = await("the end of the connection") { probe.tell("state").endsWith("offline") }

    /** Past the synchronization, as a repeated or a hostile message. */
    internal fun resend(message: LinkMessage) = connection!!.send(message)

    protected val view get() = phone.sync.view.value

    protected fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) {
                "No $what\nphone: ${phone.player.openListening}\nview: $view\nsent: ${sent.map { it.type }}\nreceived: ${received.map { it.type }}\nmac: ${probe.tell("show")}"
            }
            Thread.sleep(20)
        }
    }

    /** Nothing came or went for a while. */
    protected fun quiet() {
        val end = System.nanoTime() + 20_000_000_000
        var count = -1
        while (count != sent.size + received.size) {
            count = sent.size + received.size
            check(System.nanoTime() < end) { "The devices never stop\nsent: ${sent.size}\nreceived: ${received.size}" }
            Thread.sleep(250)
        }
    }

    /** Both devices hold the same place and revision and nothing waits for an answer. */
    protected fun assertAgreed(track: Int, offsetMs: Long, furthest: TrackPosition = TrackPosition(track, offsetMs), title: String = "Lalka") {
        val place = TrackPosition(track, offsetMs)
        await("agreement at $place") { onMac(title).let { it.place == place && it.revision == phone.listening(title).revision } && phone.listening(title).place == place }
        quiet()
        val mine = phone.listening(title)
        val theirs = onMac(title)
        assertEquals(place to place, mine.place to theirs.place)
        assertEquals(furthest to furthest, mine.furthest to theirs.furthest)
        assertEquals(mine.revision, theirs.revision)
        assertEquals(mine.cycle, theirs.cycle)
        assertEquals(mine.finishedAtMs != null, theirs.isFinished)
        // What the screens show is also what the next start finds.
        assertEquals(mine.revision to place, phone.book(title).listening.let { it.revision to it.place })
        assertEquals(0 to 0, mac().questions to view.questions.size)
        assertEquals(phone.history(title).map { it.entry.place to it.isUndone }.toSet(), theirs.history.map { it.place to it.isUndone }.toSet())
        assertEquals(phone.history(title).size, theirs.history.size)
    }

    /** Both devices stop at the same place, 50 s into the second file. */
    protected fun agree() {
        shareBook()
        phone.onMain {
            phone.player.seek(1, 0)
            phone.player.listen(50_000)
        }
        connect()
        assertAgreed(1, 50_000)
    }

    protected fun listen(ms: Long) = phone.onMain {
        phone.player.play()
        phone.player.listen(ms)
        phone.player.pause()
    }

    protected fun listenOnMac(ms: Long) {
        tell("play")
        tell("listen $ms")
        tell("pause")
    }

    companion object {
        protected val json = Json { ignoreUnknownKeys = true }

        @JvmStatic
        protected lateinit var identity: PhoneIdentity

        @BeforeClass
        @JvmStatic
        fun makeKeys() {
            identity = TestKeys.identity(TestKeys.store())
        }
    }
}
