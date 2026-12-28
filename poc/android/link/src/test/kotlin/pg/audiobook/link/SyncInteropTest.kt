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
class SyncInteropTest {
    @Serializable
    private data class MacRecord(
        val cycle: String, val revision: Revision, val place: TrackPosition, val furthest: TrackPosition,
        val ratePercent: Int, val rateRevision: Revision, val history: List<HistoryEntry>, val question: String? = null,
    )

    @Serializable
    private data class MacView(
        val record: MacRecord? = null, val playing: Boolean, val connected: Boolean, val syncing: Boolean,
        val needsConfirmation: Boolean, val notice: String? = null, val questions: Int, val phonePlace: TrackPosition? = null,
        val phoneIsSameBook: Boolean,
    )

    private val probe = MacProbe()
    private val link = MacLink(identity, "Pixel", System::currentTimeMillis)
    private lateinit var pair: PairedMac
    private var connection: LinkConnection? = null
    private val phone = SimulatedPlayer()
    private var clock = 0L
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val sync = PhoneSync(
        phone, { clock }, System::currentTimeMillis, { delay, action -> timers += clock + delay to action },
    ) {}

    /** Messages that match are lost on the way. */
    private var losesIncoming: (LinkMessage) -> Boolean = { false }
    private var losesOutgoing: (LinkMessage) -> Boolean = { false }

    /** Runs before the phone handles a message. */
    private var beforeHandling: (LinkMessage) -> Unit = {}
    private val received = mutableListOf<LinkMessage>()
    private val sent = mutableListOf<LinkMessage>()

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

    private fun tell(command: String) = assertEquals("OK", probe.tell(command), command)

    private val json = Json { ignoreUnknownKeys = true }
    private fun mac(): MacView = json.decodeFromString(probe.tell("show"))
    private fun record() = assertNotNull(mac().record)
    private val mine get() = assertNotNull(phone.openRecord)

    private fun connect() {
        val opened = link.connect(pair, probe.addresses).first
        connection = opened
        sync.connected { message ->
            sent += message
            if (!losesOutgoing(message)) opened.send(message)
        }
    }

    private fun disconnect() {
        connection?.close()
        connection = null
        sync.disconnected()
        losesIncoming = { false }
        losesOutgoing = { false }
        beforeHandling = {}
        settleDisconnect()
    }

    private fun settleDisconnect() {
        val end = System.nanoTime() + 5_000_000_000
        while (mac().connected) check(System.nanoTime() < end) { "The Mac did not notice the disconnection" }
    }

    /** Handles what has arrived. `false` when nothing came for 60 ms. */
    private fun pumpOnce(): Boolean {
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

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "$what\nphone: ${phone.openRecord}\nview: ${sync.view}\nmac: ${probe.tell("show")}" }
            pumpOnce()
        }
    }

    private fun quiet() {
        while (pumpOnce()) continue
    }

    /** Both devices hold the same place and revision and nothing waits for an answer. */
    private fun assertAgreed(track: Int, offsetMs: Long, furthest: TrackPosition = TrackPosition(track, offsetMs)) {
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
    private fun agree() {
        phone.play()
        phone.seek(1, 0)
        phone.listen(600_000)
        phone.pauseForSync()
        connect()
        assertAgreed(1, 600_000)
    }

    private fun listenOffline(ms: Long) {
        phone.play()
        phone.listen(ms)
        phone.pauseForSync()
    }

    private fun listenOnMac(ms: Long) {
        tell("play")
        tell("listen $ms")
        tell("pause")
    }

    private fun elapse(ms: Long) {
        clock += ms
        timers.filter { it.first <= clock }.also(timers::removeAll).forEach { it.second() }
    }

    // One-sided changes

    @Test
    fun bothDirectionsWithoutConflict() {
        agree()
        listenOffline(30_000)
        assertAgreed(1, 630_000)
        listenOnMac(20_000)
        assertAgreed(1, 650_000)
        assertTrue(mine.history.isEmpty())
        listenOffline(10_000)
        assertAgreed(1, 660_000)
        assertEquals(TrackPosition(1, 660_000), sync.view.mac?.place)
        assertEquals(TrackPosition(1, 660_000), mac().phonePlace)
    }

    @Test
    fun rewindMadeOfflineWinsOverTheFurthestProgress() {
        agree()
        disconnect()
        phone.seek(0, 5_000)
        connect()
        assertAgreed(0, 5_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(1, 600_000), record().history.last().place)
        disconnect()
        tell("seek 0 90000")
        connect()
        assertAgreed(0, 90_000, TrackPosition(1, 600_000))
    }

    @Test
    fun lostAcknowledgementChangesNothing() {
        agree()
        disconnect()
        listenOffline(30_000)
        connect()
        losesIncoming = { true }
        await("STATE_ACK") { received.any { it.type == "STATE_ACK" } }
        disconnect()
        val before = record()
        connect()
        assertAgreed(1, 630_000)
        assertEquals(before, record())
    }

    @Test
    fun macStartsFromThePhonesPlaceInABookOpenedLater() {
        phone.open("x", "y")
        phone.seek(1, 70_000)
        connect()
        quiet()
        disconnect()
        tell("open x,y")
        assertEquals(TrackPosition(1, 70_000), record().place)
    }

    // Independent changes

    @Test
    fun furtherProgressWinsAndTheOtherPlaceStaysInHistory() {
        agree()
        disconnect()
        listenOffline(10_000)
        listenOnMac(60_000)
        connect()
        assertAgreed(1, 660_000)
        assertEquals(TrackPosition(1, 610_000), mine.history.last().place)

        disconnect()
        listenOffline(90_000)
        listenOnMac(10_000)
        connect()
        assertAgreed(1, 750_000)
        assertEquals(TrackPosition(1, 670_000), record().history.last().place)
        tell("undo")
        assertAgreed(1, 670_000, TrackPosition(1, 750_000))
    }

    @Test
    fun tieAsksAndChangesNothingUntilAnswered() {
        val question = makeTie()
        assertEquals(TrackPosition(0, 10_000), mine.place)
        assertEquals(TrackPosition(0, 20_000), record().place)
        assertEquals(question.id, record().question)
        sync.answer(question, Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(0, 10_000), mine.history.last().place)
    }

    @Test
    fun questionKeepsItsIdAfterReconnectingAndMacCanAnswer() {
        val question = makeTie()
        disconnect()
        assertTrue(sync.view.questions.isEmpty())
        connect()
        await("question") { sync.view.questions.isNotEmpty() }
        assertEquals(question.id, sync.view.questions.single().id)
        tell("answer phone")
        assertAgreed(0, 10_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(0, 20_000), record().history.last().place)
    }

    @Test
    fun differentCyclesAskAndKeepTheirOwnProgress() {
        agree()
        disconnect()
        tell("cycle")
        listenOnMac(40_000)
        listenOffline(10_000)
        connect()
        await("question") { sync.view.questions.isNotEmpty() && mac().questions == 1 }
        sync.answer(sync.view.questions.single(), Side.MAC)
        assertAgreed(0, 40_000)
        val old = mine.history.last()
        assertEquals("1" to TrackPosition(1, 610_000), old.cycle to old.furthest)
    }

    @Test
    fun onlyTheFirstOfTwoAnswersCounts() {
        val question = makeTie()
        tell("answer mac")
        sync.answer(question, Side.PHONE)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
    }

    @Test
    fun listeningDuringAQuestionDoesNotAnswerIt() {
        val question = makeTie()
        phone.play()
        phone.listen(5_000)
        elapse(15_000)
        phone.listen(5_000)
        quiet()
        assertEquals(1, mac().questions)
        assertEquals(TrackPosition(0, 20_000), record().place)
        phone.pauseForSync()
        quiet()
        listenOnMac(700_000)
        quiet()
        assertEquals(question.id, sync.view.questions.single().id)
        assertEquals(TrackPosition(0, 20_000), phone.openRecord!!.place)
        sync.answer(question, Side.PHONE)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(0, 720_000), record().history.last().place)
    }

    @Test
    fun chosenPhoneKeepsPlaying() {
        val question = makeTie()
        phone.play()
        phone.listen(5_000)
        sync.answer(question, Side.PHONE)
        await("answer") { mac().questions == 0 && sync.view.questions.isEmpty() }
        assertTrue(phone.isActive)
        phone.listen(20_000)
        phone.pauseForSync()
        assertAgreed(0, 35_000, TrackPosition(1, 600_000))
    }

    @Test
    fun phoneThatWasNotChosenPauses() {
        val question = makeTie()
        phone.play()
        phone.listen(5_000)
        sync.answer(question, Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(0, 15_000), mine.history.last().place)
    }

    @Test
    fun macThatWasNotChosenPausesAndTheChosenMacKeepsPlaying() {
        val first = makeTie()
        tell("play")
        tell("listen 5000")
        sync.answer(first, Side.PHONE)
        assertAgreed(0, 10_000, TrackPosition(1, 600_000))
        assertEquals(TrackPosition(0, 25_000), record().history.last().place)

        disconnect()
        phone.seek(0, 11_000)
        tell("seek 0 22000")
        connect()
        await("question") { sync.view.questions.isNotEmpty() }
        tell("play")
        tell("listen 5000")
        tell("answer mac")
        await("answer") { sync.view.questions.isEmpty() && mac().questions == 0 }
        assertTrue(mac().playing)
        tell("listen 5000")
        tell("pause")
        assertAgreed(0, 32_000, TrackPosition(1, 600_000))
    }

    @Test
    fun secondQuestionOnTheSameConnectionReachesThePhone() {
        val first = makeTie()
        sync.answer(first, Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
        tell("play")
        tell("listen 2000")
        phone.seek(0, 90_000)
        await("question") { mac().questions == 1 && sync.view.questions.isNotEmpty() }
        val second = sync.view.questions.single()
        assertTrue(first.id != second.id)
        tell("pause")
        sync.answer(second, Side.PHONE)
        assertAgreed(0, 90_000, TrackPosition(1, 600_000))
    }

    @Test
    fun largeLibraryDoesNotBlockTheConnection() {
        repeat(150) { tell("open $it") }
        tell("open a,b,c")
        connect()
        Thread.sleep(500) // The phone starts reading only after it has saved the Mac.
        await("all books") { phone.library.books.size == 151 }
    }

    @Test
    fun lostResultIsSentAgain() {
        agree()
        disconnect()
        listenOffline(10_000)
        listenOnMac(60_000)
        connect()
        losesIncoming = { it.type == "RESOLVED" }
        await("RESOLVED") { received.any { it.type == "RESOLVED" } }
        assertEquals(TrackPosition(1, 610_000), mine.place)
        disconnect()
        connect()
        assertAgreed(1, 660_000)
        val counters = received.filter { it.type == "RESOLVED" }.map { it.body.state!!.revision[macId()] }
        assertEquals(counters.distinct(), counters)
    }

    @Test
    fun acceptedResultCountsWhenItsAnswerIsLost() {
        agree()
        disconnect()
        listenOffline(90_000)
        listenOnMac(10_000)
        connect()
        losesOutgoing = { it.re != null }
        await("RESOLVED") { received.any { it.type == "RESOLVED" } }
        phone.seek(0, 1_000)
        disconnect()
        connect()
        assertAgreed(0, 1_000, TrackPosition(1, 690_000))
        assertEquals(1, received.count { it.type == "RESOLVED" })
    }

    @Test
    fun placeChangedOnTheMacBeforeTheResultWasTakenIsNotLost() {
        agree()
        disconnect()
        listenOffline(10_000)
        listenOnMac(60_000)
        connect()
        beforeHandling = {
            if (it.type == "RESOLVED") {
                beforeHandling = {}
                tell("seek 2 7000")
            }
        }
        assertAgreed(2, 7_000, TrackPosition(1, 660_000))
    }

    @Test
    fun placeChangedOnThePhoneBeforeTheResultArrivedIsNotLost() {
        agree()
        disconnect()
        listenOffline(90_000)
        listenOnMac(10_000)
        connect()
        beforeHandling = {
            if (it.type == "RESOLVED") {
                beforeHandling = {}
                phone.seek(2, 7_000)
            }
        }
        assertAgreed(2, 7_000, TrackPosition(1, 690_000))
    }

    @Test
    fun oneSidedChangeInTheFirstSecondsOfListeningDoesNotMoveThePlayer() {
        agree()
        disconnect()
        phone.seek(0, 1_000)
        tell("play")
        tell("listen 2000")
        connect()
        quiet()
        assertTrue(mac().playing)
        tell("pause")
        assertAgreed(1, 602_000)
        assertEquals(TrackPosition(0, 1_000), mine.history.last().place)
    }

    @Test
    fun oneSidedChangeOnTheMacDoesNotMoveThePlayingPhone() {
        agree()
        disconnect()
        tell("seek 0 1000")
        phone.play() // Nothing new is saved yet, so only the rule protects the place.
        connect()
        await("question") { sync.view.questions.isNotEmpty() }
        assertTrue(phone.isActive)
        assertEquals(TrackPosition(1, 600_000), mine.place)
    }

    @Test
    fun playingDeviceKeepsItsPlaceAgainstFurtherProgress() {
        agree()
        disconnect()
        listenOnMac(90_000)
        phone.play()
        phone.listen(10_000)
        connect()
        await("agreement") { record().place == TrackPosition(1, 610_000) }
        assertTrue(phone.isActive)
        assertEquals(TrackPosition(1, 690_000), record().history.last().place)
        phone.pauseForSync()
        assertAgreed(1, 610_000, TrackPosition(1, 690_000))
    }

    @Test
    fun speedHasItsOwnRevisionAndPhoneWins() {
        agree()
        disconnect()
        val before = mine.revision
        tell("rate 150")
        phone.edit { it.withRate(125, "phone") }
        connect()
        await("speed") { record().ratePercent == 125 && mine.rateRevision == record().rateRevision }
        assertAgreed(1, 600_000)
        assertEquals(before, mine.revision)
        tell("rate 200")
        await("speed") { mine.ratePercent == 200 }
    }

    // One active session (D-08)

    @Test
    fun macPausesWhenBothPlayAlsoWithDifferentBooks() {
        agree()
        disconnect()
        phone.open("x")
        phone.play()
        phone.listen(5_000)
        tell("play")
        tell("listen 5000")
        connect()
        await("pause") { !mac().playing }
        assertTrue(phone.isActive)
        assertEquals("pausedForPhone", mac().notice)
        tell("play")
        await("pause") { !mac().playing }
        assertEquals(TrackPosition(1, 605_000), record().place)
    }

    @Test
    fun macKeepsPlayingWhenThePhoneHasNoSound() {
        agree()
        disconnect()
        phone.play()
        phone.hasSound = false
        tell("play")
        connect()
        await("check") { sent.any { it.type == "STATE" && it.re != null && it.body.state?.playing == false } }
        quiet()
        assertTrue(mac().playing)
    }

    // Synchronizuj

    @Test
    fun syncWorksBothWaysWithoutStartingSound() {
        agree()
        disconnect()
        phone.seek(0, 3_000)
        losesOutgoing = { it.type == "STATE" }
        connect()
        sync.sync()
        assertAgreed(0, 3_000, TrackPosition(1, 600_000))
        assertEquals(PhoneSync.Notice.SetOnMac, sync.view.notice)
        assertEquals("setByPhone", mac().notice)
        assertEquals(TrackPosition(1, 600_000), record().history.last().place)

        tell("seek 0 44000")
        tell("sync")
        assertAgreed(0, 44_000, TrackPosition(1, 600_000))
        assertEquals("setOnPhone", mac().notice)
        assertEquals(PhoneSync.Notice.SetByMac, sync.view.notice)
    }

    @Test
    fun syncBeforeTheStatesAreExchangedIsRetriedOnce() {
        agree()
        disconnect()
        phone.seek(0, 3_000)
        connect()
        sync.sync()
        await("result") { sync.view.notice != null }
        assertEquals(PhoneSync.Notice.SetOnMac, sync.view.notice)
        assertAgreed(0, 3_000, TrackPosition(1, 600_000))
        assertEquals(listOf("STALE"), received.filter { it.type == "REFUSED" }.map { it.body.reason })
    }

    @Test
    fun activeMacAsksForConfirmation() {
        agree()
        tell("play")
        tell("listen 5000")
        await("state") { sync.view.mac?.playing == true }
        phone.seek(0, 3_000)
        sync.sync()
        await("confirmation") { sync.view.needsConfirmation }
        assertTrue(mac().playing)
        tell("listen 5000")
        sync.confirm()
        assertAgreed(0, 3_000, TrackPosition(1, 610_000))
        assertEquals(TrackPosition(1, 610_000), record().history.last().place)
    }

    @Test
    fun activePhoneAsksForConfirmation() {
        agree()
        phone.play()
        phone.listen(5_000)
        quiet()
        tell("seek 0 3000")
        tell("sync")
        await("confirmation") { mac().needsConfirmation }
        assertTrue(phone.isActive)
        tell("confirm")
        assertAgreed(0, 3_000, TrackPosition(1, 605_000))
        assertEquals(TrackPosition(1, 605_000), mine.history.last().place)
    }

    @Test
    fun consentEndsWithAPauseOnTheReceiverOrAfterAMinute() {
        agree()
        listOf("pause", "advance 60").forEach { event ->
            tell("play")
            tell("listen 5000")
            quiet()
            sync.sync()
            await("confirmation") { sync.view.needsConfirmation }
            val place = record().place
            tell(event)
            sync.confirm()
            await("refusal") { sync.view.notice != null }
            val expected = if (event == "pause") SyncRefusal.GRANT_VOID else SyncRefusal.GRANT_EXPIRED
            assertEquals(PhoneSync.Notice.Refused(expected), sync.view.notice)
            assertEquals(place, record().place)
            tell("pause")
            quiet()
        }
    }

    @Test
    fun delayedAndRepeatedCommandsDoNotOverwriteANewerPlace() {
        agree()
        disconnect()
        phone.seek(0, 3_000)
        connect()
        quiet()
        var late: LinkMessage? = null
        losesOutgoing = { message -> (message.type == "SYNC_SET" && late == null).also { if (it) late = message } }
        sync.sync()
        tell("seek 0 50000")
        connection!!.send(assertNotNull(late))
        await("refusal") { received.any { it.type == "REFUSED" } }
        assertEquals("STALE", received.last { it.type == "REFUSED" }.body.reason)
        await("retry") { sync.view.notice == PhoneSync.Notice.SetOnMac }
        assertAgreed(0, 3_000, TrackPosition(1, 600_000))

        val done = sent.last { it.type == "SYNC_SET" }
        tell("seek 0 70000")
        assertAgreed(0, 70_000, TrackPosition(1, 600_000))
        connection!!.send(done)
        await("answer") { received.count { it.re == done.id } == 2 }
        val (first, second) = received.filter { it.re == done.id }
        assertEquals(first.type to first.body, second.type to second.body)
        assertAgreed(0, 70_000, TrackPosition(1, 600_000))
    }

    @Test
    fun resultCrossingWithSyncLeavesThePlaceChosenByTheUser() {
        agree()
        disconnect()
        listenOffline(10_000)
        listenOnMac(60_000)
        connect()
        beforeHandling = {
            if (it.type == "RESOLVED") {
                beforeHandling = {}
                sync.sync()
            }
        }
        assertAgreed(1, 610_000, TrackPosition(1, 660_000))
        assertEquals(PhoneSync.Notice.SetOnMac, sync.view.notice)
        assertEquals(TrackPosition(1, 660_000), record().history.last().place)
    }

    @Test
    fun senderThatMovedBeforeTheAnswerKeepsItsPlace() {
        agree()
        beforeHandling = {
            if (it.type == "SYNC_APPLIED") {
                beforeHandling = {}
                phone.seek(2, 9_000)
            }
        }
        phone.seek(0, 3_000)
        sync.sync()
        assertAgreed(2, 9_000, TrackPosition(1, 600_000))
    }

    @Test
    fun lostAnswerToSyncIsReportedAndSettledAfterReconnecting() {
        agree()
        phone.seek(0, 3_000)
        quiet()
        losesIncoming = { it.type == "SYNC_APPLIED" }
        sync.sync()
        await("answer") { received.any { it.type == "SYNC_APPLIED" } }
        elapse(10_000)
        assertEquals(PhoneSync.Notice.NoAnswer, sync.view.notice)
        disconnect()
        connect()
        assertAgreed(0, 3_000, TrackPosition(1, 600_000))
    }

    @Test
    fun syncIsRefusedDuringAQuestionFromBothSides() {
        makeTie()
        sync.sync()
        await("refusal") { sync.view.notice == PhoneSync.Notice.Refused(SyncRefusal.CONFLICT) }
        tell("sync")
        await("refusal") { mac().notice.orEmpty().contains("conflict") }
        assertEquals(TrackPosition(0, 10_000), mine.place)
        assertEquals(TrackPosition(0, 20_000), record().place)
        sync.answer(sync.view.questions.single(), Side.PHONE)
        assertAgreed(0, 10_000, TrackPosition(1, 600_000))
        assertNull(sync.view.notice)
        assertNull(mac().notice)
    }

    // The open files are still being checked, so the player may be playing the very book in question.

    @Test
    fun macPlayingAnUnrecognizedBookIsNotMoved() {
        agree()
        tell("files unknown")
        tell("play")
        tell("listen 20000")
        phone.seek(0, 3_000)
        sync.sync()
        await("refusal") { sync.view.notice == PhoneSync.Notice.Refused(SyncRefusal.CHECKING) }
        assertTrue(mac().playing)
        tell("files known")
        await("place") { mine.place == TrackPosition(1, 620_000) }
        assertTrue(mac().playing)
        assertEquals(TrackPosition(1, 620_000), record().place)
        assertEquals(TrackPosition(0, 3_000), mine.history.last().place)
    }

    @Test
    fun phonePlayingAnUnrecognizedBookIsNotMoved() {
        agree()
        phone.startRecognizing()
        phone.play()
        phone.listen(20_000)
        tell("seek 0 3000")
        tell("sync")
        await("refusal") { mac().notice.orEmpty().contains("checking") }
        assertTrue(phone.isActive)
        phone.recognize()
        await("place") { record().place == TrackPosition(1, 620_000) }
        assertTrue(phone.isActive)
        assertEquals(TrackPosition(1, 620_000), mine.place)
        assertEquals(TrackPosition(0, 3_000), record().history.last().place)
    }

    @Test
    fun independentChangesDuringRecognitionStillAsk() {
        agree()
        disconnect()
        tell("files unknown")
        tell("seek 0 20000")
        phone.seek(0, 10_000)
        connect()
        quiet()
        assertTrue(sync.view.questions.isEmpty())
        tell("files known")
        await("question") { sync.view.questions.isNotEmpty() && mac().questions == 1 }
        assertEquals(TrackPosition(0, 10_000), mine.place)
        phone.startRecognizing()
        sync.answer(sync.view.questions.single(), Side.MAC)
        await("answer to repeat") { !sync.view.questions.single().isAnswered }
        phone.recognize()
        quiet()
        assertEquals(TrackPosition(0, 10_000), mine.place)
        sync.answer(sync.view.questions.single(), Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
    }

    // Copies

    @Test
    fun anotherCopyIsOnlyShown() {
        phone.open("a", "b", "other")
        phone.seek(1, 90_000)
        connect()
        await("place") { mac().phonePlace == TrackPosition(1, 90_000) }
        assertFalse(mac().phoneIsSameBook)
        assertEquals(TrackPosition.START, record().place)
        sync.sync()
        await("refusal") { sync.view.notice != null }
        assertEquals(PhoneSync.Notice.Refused(SyncRefusal.COPY_DIFFERS), sync.view.notice)
        phone.open("x")
        sync.sync()
        await("refusal") { sync.view.notice == PhoneSync.Notice.Refused(SyncRefusal.NO_COPY) }
        assertEquals(TrackPosition.START, record().place)
    }

    @Test
    fun sameFilesWithAnotherMeasuredLengthStillSynchronize() {
        phone.fileMs = 3_599_500
        agree()
        phone.seek(2, 5_000)
        assertAgreed(2, 5_000, TrackPosition(1, 600_000))
    }

    // Installations and storage

    @Test
    fun restoredOlderCopyTakesTheNewerPlaceInsteadOfRepeatingNumbers() {
        agree()
        disconnect()
        val backup = phone.library
        listenOffline(30_000)
        connect()
        assertAgreed(1, 630_000)
        disconnect()

        phone.library = backup.asNewInstallation()
        phone.commit { it }
        phone.open("a", "b", "c")
        phone.seek(1, 600_000)
        connect()
        assertAgreed(1, 630_000)

        disconnect()
        phone.library = backup.asNewInstallation()
        phone.open("a", "b", "c")
        phone.seek(0, 8_000)
        connect()
        await("question or result") { mac().questions == 1 || mine.place == TrackPosition(1, 630_000) }
        assertEquals(TrackPosition(1, 630_000), record().place)
    }

    @Test
    fun newInstallationOnTheMacStartsItsOwnCounter() {
        agree()
        listenOnMac(20_000)
        assertAgreed(1, 620_000)
        disconnect()
        tell("new")
        listenOnMac(20_000)
        connect()
        assertAgreed(1, 640_000)
        assertEquals(3, mine.revision.counters.size)
    }

    @Test
    fun fullDiskOnTheMacChangesNothingAndIsNotAcknowledged() {
        agree()
        tell("disk full")
        received.clear()
        phone.seek(0, 2_000)
        sync.sync()
        await("refusal") { sync.view.notice == PhoneSync.Notice.Refused(SyncRefusal.STORAGE) }
        assertEquals(TrackPosition(1, 600_000), record().place)
        tell("disk ok")
        quiet()
        tell("open x") // A closed book takes another way to the disk.
        tell("disk full")
        phone.seek(0, 3_000)
        await("storage") { mac().notice == "storage" }
        quiet()
        assertTrue(received.none { it.type == "SYNC_APPLIED" })
        assertEquals(null, received.find { it.type == "STATE_ACK" && it.body.basis == mine.revision })
        tell("disk ok")
        tell("open a,b,c")
        disconnect()
        connect()
        assertAgreed(0, 3_000, TrackPosition(1, 600_000))
    }

    @Test
    fun fullDiskOnThePhoneKeepsItsPlaceWithoutALoop() {
        agree()
        disconnect()
        listenOffline(10_000)
        listenOnMac(60_000)
        phone.isDiskFull = true
        connect()
        await("RESOLVED") { received.any { it.type == "RESOLVED" } }
        quiet()
        assertEquals(1, received.count { it.type == "RESOLVED" })
        assertEquals(PhoneSync.Notice.Storage, sync.view.notice)
        assertEquals(TrackPosition(1, 610_000), mine.place)
        phone.isDiskFull = false
        disconnect()
        connect()
        assertAgreed(1, 660_000)
    }

    // Messages

    @Test
    fun answerThatWasNotSavedCanBeRepeated() {
        val question = makeTie()
        tell("disk full")
        sync.answer(question, Side.MAC)
        await("question again") { mac().notice == "storage" && !sync.view.questions.single().isAnswered }
        tell("disk ok")
        phone.isDiskFull = true
        sync.answer(question, Side.MAC)
        await("problem") { sync.view.notice == PhoneSync.Notice.Storage && !sync.view.questions.single().isAnswered }
        quiet()
        phone.isDiskFull = false
        sync.answer(question, Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
    }

    @Test
    fun answerRefusedWhileTheMacRecognizesFilesIsNotRepeatedByItself() {
        val question = makeTie()
        beforeHandling = {
            if (it.type == "RESOLVED") {
                tell("files unknown")
                phone.isDiskFull = true
            }
        }
        sync.answer(question, Side.MAC)
        await("problem") { sync.view.notice == PhoneSync.Notice.Storage }
        beforeHandling = {}
        phone.isDiskFull = false
        tell("files known")
        quiet()
        assertEquals(TrackPosition(0, 10_000), mine.place)
        assertEquals(TrackPosition(0, 20_000), record().place)
        sync.answer(sync.view.questions.single(), Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 600_000))
    }

    @Test
    fun acceptedAnswerIsNotAskedAgainWhenTheMacCannotSaveIt() {
        val question = makeTie()
        beforeHandling = { if (it.type == "RESOLVED") tell("disk full") }
        sync.answer(question, Side.PHONE)
        await("problem") { mac().notice == "storage" }
        tell("answer mac")
        quiet()
        assertTrue(sync.view.questions.isEmpty())
        tell("disk ok")
        // Any action on the Mac saves the result again.
        tell("rate 110")
        assertAgreed(0, 10_000, TrackPosition(1, 600_000))
    }

    @Test
    fun damagedStateClosesTheConnection() {
        agree()
        val bad = listOf(
            mine.state(TrackPosition(3, 0)), mine.state(TrackPosition(-1, 0)), mine.state(TrackPosition(0, -1)),
            mine.state(TrackPosition(0, Long.MAX_VALUE)),
        )
        bad.forEach { state ->
            connection!!.send(LinkMessage("STATE", LinkBody(state = state)))
            await("close") { !mac().connected }
            disconnect()
            connect()
            assertAgreed(1, 600_000)
        }
    }

    @Test
    fun unpairingClosesTheQuestionWithoutMovingAnyone() {
        makeTie()
        tell("unpair")
        assertEquals(TrackPosition(0, 20_000), record().place)
        assertNull(record().question)
        assertEquals(TrackPosition(0, 10_000), mine.place)
    }

    private fun pg.audiobook.domain.BookRecord.state(place: TrackPosition) =
        BookState(phone.openBook, true, cycle, revision, place = place, furthest = furthest)

    private fun macId() = record().revision.counters.keys.single { it != "phone" }

    /** The same furthest progress and different places. */
    private fun makeTie(): PhoneSync.Question {
        agree()
        disconnect()
        phone.seek(0, 10_000)
        tell("seek 0 20000")
        connect()
        await("question") { sync.view.questions.isNotEmpty() && mac().questions == 1 }
        return sync.view.questions.single()
    }

    companion object {
        private lateinit var identity: PhoneIdentity

        @BeforeClass
        @JvmStatic
        fun makeKeys() {
            identity = TestKeys.identity(TestKeys.store())
        }
    }
}
