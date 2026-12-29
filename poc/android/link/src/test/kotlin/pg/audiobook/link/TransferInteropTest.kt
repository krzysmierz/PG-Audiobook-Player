package pg.audiobook.link

import org.junit.Test
import pg.audiobook.domain.Revision
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.TrackPosition
import pg.audiobook.link.PhoneTransfer.Notice
import pg.audiobook.link.PhoneTransfer.Progress
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** **Przenieś odtwarzanie** between the phone's code and the Mac's, in both directions. */
class TransferInteropTest : InteropTest() {
    /** The same actions on either device. */
    private abstract inner class Device {
        abstract val name: String
        abstract val isPlaying: Boolean
        abstract val begins: Int
        abstract val place: TrackPosition
        abstract val notice: String?
        abstract val progress: String?
        abstract val isPending: Boolean
        abstract fun press()
        abstract fun play()
        abstract fun pause()
        abstract fun handOver()
        abstract fun cancel()
        abstract fun listen(ms: Long)
        abstract fun seek(track: Int, ms: Long)
        abstract fun disturb()
        abstract fun fillDisk(full: Boolean)
        abstract fun crash()
        abstract fun refuse(reason: SyncRefusal?)
        abstract fun soundStarts(starts: Boolean)
        abstract fun grow()

        /** "hold" makes the next checks wait, "skip" only the held ones, and "answer" finishes them. */
        abstract fun checks(what: String)
        abstract fun unpair()
        abstract fun rate(percent: Int)
        abstract fun open(vararg files: String)

        /** Messages sent by this device, which are lost when they match. */
        abstract fun loses(which: (LinkMessage) -> Boolean)
        val other: Device get() = if (this === onPhone) onMac else onPhone
    }

    private val onPhone = object : Device() {
        override val name = "phone"
        override val isPlaying get() = phone.isActive
        override val begins get() = phone.begins
        override val place get() = mine.place
        override val notice get() = sync.view.transfer.notice?.toString()?.replaceFirstChar { it.lowercase() }
        override val progress get() = sync.view.transfer.progress?.name?.lowercase()?.replace("_", "")
        override val isPending get() = phone.library.handedOver != null
        override fun press() = phone.press()
        override fun play() = phone.play()
        override fun pause() = phone.pause()
        override fun handOver() = sync.transfer.handOver()
        override fun cancel() = sync.transfer.cancel()
        override fun listen(ms: Long) = phone.listen(ms)
        override fun seek(track: Int, ms: Long) = phone.seek(track, ms)
        override fun disturb() = phone.onChange(pg.audiobook.domain.PlayerChange.DISTURBED)
        override fun fillDisk(full: Boolean) {
            phone.isDiskFull = full
        }
        override fun crash() = crashPhone()
        override fun refuse(reason: SyncRefusal?) {
            phone.refusal = reason
        }
        override fun soundStarts(starts: Boolean) {
            phone.startsSound = starts
        }
        override fun grow() {
            phone.grow()
        }
        private var late = listOf<() -> Unit>()
        override fun checks(what: String) = when (what) {
            "hold" -> phone.heldChecks = mutableListOf()
            "skip" -> {
                late = phone.heldChecks.orEmpty()
                phone.heldChecks = null
            }
            else -> late.forEach { it() }
        }
        override fun unpair() = sync.unpaired()
        override fun rate(percent: Int) = phone.edit { it.withRate(percent, "phone") }
        override fun open(vararg files: String) = phone.open(*files)
        override fun loses(which: (LinkMessage) -> Boolean) {
            losesOutgoing = which
        }
    }

    private val onMac = object : Device() {
        override val name = "Mac"
        override val isPlaying get() = mac().playing
        override val begins get() = mac().begins
        override val place get() = record().place
        override val notice get() = mac().transferNotice
        override val progress get() = mac().transfer?.lowercase()
        override val isPending get() = mac().handedOver != null
        override fun press() = tell("press")
        override fun play() = tell("play")
        override fun pause() = tell("pause")
        override fun handOver() = tell("transfer")
        override fun cancel() = tell("stop-transfer")
        override fun listen(ms: Long) = tell("listen $ms")
        override fun seek(track: Int, ms: Long) = tell("seek $track $ms")
        override fun disturb() = tell("disturb")
        override fun fillDisk(full: Boolean) = tell(if (full) "disk full" else "disk ok")
        override fun crash() {
            tell("crash")
            disconnect()
        }
        override fun refuse(reason: SyncRefusal?) = tell("refuse ${reason ?: "none"}")
        override fun soundStarts(starts: Boolean) = tell(if (starts) "sound ok" else "sound none")
        override fun grow() = tell("grow")
        override fun checks(what: String) = tell("checks $what")
        override fun unpair() = tell("unpair")
        override fun rate(percent: Int) = tell("rate $percent")
        override fun open(vararg files: String) = tell("open ${files.joinToString(",")}")
        override fun loses(which: (LinkMessage) -> Boolean) {
            losesIncoming = which
        }
    }

    /** Time passes on both devices. */
    private fun pass(ms: Long) {
        quiet()
        elapse(ms)
        tell("advance ${ms / 1000.0}")
        quiet()
    }

    private fun eachDirection(test: (source: Device, receiver: Device) -> Unit) {
        listOf(onPhone, onMac).forEach { source ->
            reset()
            try {
                test(source, source.other)
            } catch (error: Throwable) {
                throw AssertionError("From the ${source.name}: ${error.message}", error)
            }
        }
    }

    private var round = 0
    private val files get() = arrayOf("a$round", "b$round", "c$round")

    /** Both devices have listened to 10 min of the second file of a new book and are connected. */
    private fun reset() {
        round++
        disconnect()
        listOf(onPhone, onMac).forEach {
            it.fillDisk(false)
            it.refuse(null)
            it.soundStarts(true)
            it.pause()
            it.open(*files)
        }
        phone.needsTap = false
        phone.seek(1, 0)
        listenOffline(600_000)
        connect()
        quiet()
        sent.clear()
        received.clear()
        await("Same start") { onPhone.place == TrackPosition(1, 600_000) && onMac.place == onPhone.place && mine.revision == record().revision }
    }

    private fun startOn(source: Device) {
        source.play()
        source.listen(20_000)
        quiet()
    }

    private fun assertOnly(playing: Device?) {
        quiet()
        assertEquals(listOf(playing === onPhone, playing === onMac), listOf(onPhone.isPlaying, onMac.isPlaying), "Playing phone, Mac\n${trace()}")
    }

    private fun trace() = "view: ${sync.view}\nmac: ${probe.tell("show")}\nsent: ${sent.map { it.type }}\nreceived: ${received.map { it.type }}"

    /** After the end of listening both devices agree again. */
    private fun assertSettled() {
        quiet()
        onPhone.pause()
        onMac.pause()
        quiet()
        assertFalse(onPhone.isPending || onMac.isPending)
        assertNull(onPhone.progress)
        assertNull(onMac.progress)
        await("Agreement ${trace()}") { mine.place == record().place && mine.revision == record().revision }
        assertEquals(mine.rateRevision, record().rateRevision)
        assertEquals(mine.ratePercent, record().ratePercent)
        assertEquals(mine.furthest, record().furthest)
        assertEquals(0, mac().questions)
    }

    private fun ofType(vararg types: String): (LinkMessage) -> Boolean = { it.type in types }

    @Test
    fun soundMovesWithTheFinalPlaceAndSpeed() = eachDirection { source, receiver ->
        startOn(source)
        source.rate(if (source === onPhone) 125 else 150)
        source.listen(1_234)
        source.handOver()
        await("Sound on the ${receiver.name}") { receiver.isPlaying }
        assertOnly(receiver)
        assertEquals(TrackPosition(1, 621_234), receiver.place)
        assertEquals("startedThere", source.notice)
        assertEquals("startedHere", receiver.notice)
        assertEquals(1, (sent + received).count { it.type == "START" })
        val speeds = mine.ratePercent to record().ratePercent
        assertEquals(speeds.first, speeds.second)
        assertEquals(if (source === onPhone) 125 else 150, speeds.first)
        receiver.listen(30_000)
        assertSettled()
        assertEquals(TrackPosition(1, 651_234), source.place)
    }

    @Test
    fun rewindBeforeTheTransferKeepsTheFurthestProgress() = eachDirection { source, receiver ->
        startOn(source)
        source.seek(1, 200_000)
        source.handOver()
        await("Sound") { receiver.isPlaying }
        assertEquals(TrackPosition(1, 200_000), receiver.place)
        assertSettled()
        assertEquals(TrackPosition(1, 620_000), mine.furthest)
        assertEquals(TrackPosition(1, 200_000), mine.place)
    }

    @Test
    fun pressingPlayTakesTheSoundOver() = eachDirection { source, receiver ->
        startOn(source)
        source.listen(3_000)
        receiver.press()
        // Pressing again must neither start sound nor spoil the grant.
        receiver.press()
        await("Sound on the ${receiver.name}") { receiver.isPlaying }
        assertOnly(receiver)
        assertEquals(TrackPosition(1, 623_000), receiver.place)
        assertEquals(1, (sent + received).count { it.type == "TAKE" })
        assertSettled()
    }

    @Test
    fun lostMessageNeverGivesTwoSoundsOrLosesThePlace() {
        val lost = listOf("PREPARE", "READY", "START", "STARTED")
        eachDirection { source, receiver ->
            for (type in lost) {
                val before = receiver.begins
                startOn(source)
                val place = source.place
                (if (type in setOf("PREPARE", "START")) source else receiver).loses(ofType(type))
                source.handOver()
                quiet()
                assertFalse(source.isPlaying && receiver.isPlaying, "$type: two sounds")
                losesIncoming = { false }
                losesOutgoing = { false }
                pass(10_000)
                pass(10_000)
                assertOnly(if (type == "STARTED") receiver else source)
                assertEquals(if (type == "STARTED") before + 1 else before, receiver.begins, type)
                assertEquals(place, receiver.place.takeIf { type == "STARTED" } ?: source.place, type)
                assertSettled()
            }
        }
    }

    @Test
    fun lostAnswerToCancelIsAskedAgain() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START"))
        receiver.loses(ofType("CANCELLED"))
        source.handOver()
        pass(5_000)
        assertOnly(null)
        assertEquals("unresolved", source.progress)
        receiver.loses { false }
        pass(5_000)
        assertOnly(source)
        assertEquals("resumed(null)", source.notice?.replace("nil", "null")?.replace("reason=", ""))
        assertSettled()
    }

    @Test
    fun repeatedMessagesDoNotStartSoundAgain() = eachDirection { source, receiver ->
        startOn(source)
        source.handOver()
        await("Sound") { receiver.isPlaying }
        quiet()
        val before = receiver.begins
        receiver.pause()
        quiet()
        val toMac = source === onPhone
        val messages = (if (toMac) sent else received).filter { it.type in setOf("PREPARE", "START", "CANCEL") }
        val answers = (if (toMac) received else sent).filter { it.type in setOf("READY", "STARTED") }
        val answered = if (toMac) received else sent
        for (message in messages) {
            answered.clear()
            if (toMac) connection!!.send(message) else assertTrue(sync.handle(message))
            quiet()
            // The saved result comes back.
            assertEquals(1, answered.count { it.type == "STARTED" }, message.type)
        }
        for (message in answers) if (toMac) assertTrue(sync.handle(message)) else connection!!.send(message)
        quiet()
        assertOnly(null)
        assertEquals(before, receiver.begins)
        assertSettled()
    }

    @Test
    fun repeatedPrepareDuringTheStartDoesNotEndIt() = eachDirection { source, receiver ->
        startOn(source)
        receiver.soundStarts(false)
        source.handOver()
        quiet()
        val toMac = source === onPhone
        val prepare = (if (toMac) sent else received).last { it.type == "PREPARE" }
        if (toMac) connection!!.send(prepare) else assertTrue(sync.handle(prepare))
        quiet()
        assertEquals("startingthere", source.progress)
        receiver.grow()
        assertOnly(receiver)
        assertEquals("startedThere", source.notice)
        assertSettled()
    }

    @Test
    fun lateCheckOfOneTransferDoesNotStartTheNext() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START"))
        source.handOver()
        quiet()
        val start = (if (source === onPhone) sent else received).last { it.type == "START" }
        receiver.checks("hold")
        if (source === onPhone) connection!!.send(start) else assertTrue(sync.handle(start))
        quiet()
        disconnect()
        connect()
        // There was no sound, which is certain although the checks still run.
        assertOnly(source)
        receiver.checks("skip")
        source.loses(ofType("START", "CANCEL"))
        val before = receiver.begins
        source.handOver()
        quiet()
        assertEquals("startinghere", receiver.progress)
        receiver.checks("answer")
        quiet()
        assertEquals(before, receiver.begins)
        source.loses { false }
        pass(10_000)
        assertFalse(source.isPlaying && receiver.isPlaying)
        assertSettled()
    }

    @Test
    fun grantThatExpiresDuringTheLastChecksHasOneResult() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START", "CANCEL"))
        source.handOver()
        quiet()
        val toMac = source === onPhone
        val start = (if (toMac) sent else received).last { it.type == "START" }
        receiver.checks("hold")
        if (toMac) connection!!.send(start) else assertTrue(sync.handle(start))
        val before = receiver.begins
        pass(10_000)
        // A source still without the result asks for it before the checks end.
        source.loses { false }
        pass(5_000)
        receiver.checks("skip")
        receiver.checks("answer")
        quiet()
        val results = (if (toMac) received else sent)
            .filter { it.body.transfer == start.body.transfer && it.type in setOf("STARTED", "FAILED", "REFUSED", "CANCELLED") }
        assertEquals(listOf("GRANT_EXPIRED"), results.map { it.body.reason })
        assertEquals(before, receiver.begins)
        assertOnly(source)
        assertSettled()
    }

    @Test
    fun startThatComesTooLateIsRefused() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START", "CANCEL"))
        source.handOver()
        quiet()
        val start = (if (source === onPhone) sent else received).last { it.type == "START" }
        pass(10_000)
        val before = receiver.begins
        if (source === onPhone) connection!!.send(start) else assertTrue(sync.handle(start))
        quiet()
        assertEquals(before, receiver.begins)
        assertOnly(source)
        assertTrue(source.notice!!.contains("grantExpired") || source.notice!!.contains("GRANT_EXPIRED"), source.notice)
        assertSettled()
    }

    @Test
    fun connectionLostInEveryStepIsResolvedLater() {
        val steps = listOf("PREPARE", "READY", "START", "STARTED")
        eachDirection { source, receiver ->
            for (type in steps) {
                startOn(source)
                val fromPhone = (type in setOf("PREPARE", "START")) == (source === onPhone)
                if (fromPhone) losesOutgoing = ofType(type) else losesIncoming = ofType(type)
                source.handOver()
                quiet()
                disconnect()
                assertFalse(source.isPlaying && receiver.isPlaying, "$type: two sounds")
                if (type == "PREPARE" || type == "READY") assertTrue(source.isPlaying, "$type: the source plays on")
                connect()
                quiet()
                assertOnly(if (type == "STARTED") receiver else source)
                assertSettled()
            }
        }
    }

    @Test
    fun unresolvedTransferComesBeforeTheExchangeOfStates() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START"))
        source.handOver()
        quiet()
        disconnect()
        sent.clear()
        received.clear()
        // Without the answer nothing else may be told.
        receiver.loses(ofType("CANCELLED"))
        connect()
        quiet()
        val told = (if (source === onPhone) sent else received).map { it.type }
        assertEquals("CANCEL", told.first())
        assertFalse("STATE" in told)
        receiver.loses { false }
        pass(5_000)
        assertTrue((if (source === onPhone) sent else received).any { it.type == "STATE" })
        assertOnly(source)
        assertSettled()
    }

    @Test
    fun cancelDuringTheStartWaitsForItsResult() = eachDirection { source, receiver ->
        startOn(source)
        receiver.soundStarts(false)
        source.handOver()
        quiet()
        val start = (if (source === onPhone) sent else received).last { it.type == "START" }
        val cancel = LinkMessage("CANCEL", LinkBody(transfer = start.body.transfer))
        if (source === onPhone) connection!!.send(cancel) else assertTrue(sync.handle(cancel))
        quiet()
        assertFalse((if (source === onPhone) received else sent).any { it.type == "CANCELLED" || it.type == "FAILED" })
        if (receiver === onPhone) phone.grow() else tell("grow")
        assertOnly(receiver)
        assertSettled()
    }

    @Test
    fun confirmedLackOfStartAfterALongTimeStaysSilent() = eachDirection { source, _ ->
        startOn(source)
        source.loses(ofType("START"))
        source.handOver()
        quiet()
        disconnect()
        pass(3_600_000)
        connect()
        assertOnly(null)
        assertTrue(source.notice!!.startsWith("notStarted"), source.notice)
        assertSettled()
    }

    @Test
    fun killedSourceAsksAndStaysSilent() = eachDirection { source, receiver ->
        for (type in listOf("START", "STARTED")) {
            startOn(source)
            (if (type == "START") source else receiver).loses(ofType(type))
            source.handOver()
            quiet()
            assertTrue(source.isPending)
            source.crash()
            assertEquals(type == "STARTED", receiver.isPlaying)
            connect()
            assertOnly(receiver.takeIf { type == "STARTED" })
            assertSettled()
        }
    }

    @Test
    fun killedSourceBeforeThePauseForgetsTheTransfer() = eachDirection { source, receiver ->
        startOn(source)
        receiver.loses(ofType("READY"))
        source.handOver()
        quiet()
        source.crash()
        connect()
        assertOnly(null)
        assertFalse(source.isPending)
        pass(10_000)
        assertSettled()
    }

    @Test
    fun killedReceiverLosesItsGrant() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("START"))
        source.handOver()
        quiet()
        val start = (if (source === onPhone) sent else received).last { it.type == "START" }
        val before = receiver.begins
        receiver.crash()
        connect()
        if (source === onPhone) connection!!.send(start) else assertTrue(sync.handle(start))
        assertOnly(source)
        assertEquals(before, receiver.begins)
        assertSettled()
    }

    @Test
    fun killedReceiverRightAfterTheSoundStartedReportsAnInterruption() = eachDirection { source, receiver ->
        startOn(source)
        receiver.soundStarts(false)
        source.handOver()
        quiet()
        receiver.crash()
        receiver.soundStarts(true)
        connect()
        // There may have been sound, so nothing resumes by itself.
        assertOnly(null)
        assertEquals("interrupted", source.notice)
        assertSettled()
        assertEquals(TrackPosition(1, 620_000), source.place)
    }

    @Test
    fun soundThatDoesNotAdvanceIsAFailure() = eachDirection { source, receiver ->
        startOn(source)
        receiver.soundStarts(false)
        val (place, revision) = receiver.place to if (receiver === onPhone) mine.revision else record().revision
        source.handOver()
        quiet()
        assertOnly(null)
        // Nothing is saved before the sound.
        assertEquals(place, receiver.place)
        assertEquals(revision, if (receiver === onPhone) mine.revision else record().revision)
        pass(3_000)
        assertOnly(source)
        assertTrue(source.notice!!.startsWith("resumed"), source.notice)
        assertSettled()
    }

    @Test
    fun disturbedReceiverRefusesAndTheSourceGoesOn() = eachDirection { source, receiver ->
        for (disturb in listOf<() -> Unit>({ receiver.disturb() }, { receiver.seek(0, 5_000) })) {
            startOn(source)
            val place = source.place
            if (source === onPhone) beforeHandling = { if (it.type == "READY") disturb() }
            else losesOutgoing = { if (it.type == "READY") disturb(); false }
            val before = receiver.begins
            source.handOver()
            quiet()
            beforeHandling = {}
            losesOutgoing = { false }
            assertOnly(source)
            assertEquals(before, receiver.begins)
            assertTrue(source.notice!!.startsWith("resumed"), source.notice)
            assertEquals(place, source.place)
            source.pause()
            quiet()
            // Seeking there was an independent change, which the playing device wins.
            assertSettled()
        }
    }

    @Test
    fun userOnTheSourceBeforeReadyStopsTheTransfer() = eachDirection { source, receiver ->
        startOn(source)
        receiver.loses(ofType("READY"))
        source.handOver()
        quiet()
        source.pause()
        assertOnly(null)
        assertNull(source.progress)
        assertNull(receiver.progress)
        startOn(source)
        source.handOver()
        quiet()
        source.cancel()
        assertOnly(source)
        assertNull(receiver.progress)
        assertSettled()
    }

    @Test
    fun manualResumeBeforeALateResultEndsWithOneSound() = eachDirection { source, receiver ->
        startOn(source)
        receiver.loses(ofType("STARTED"))
        source.handOver()
        quiet()
        assertOnly(receiver)
        source.press()
        source.listen(1_000)
        receiver.loses { false }
        pass(5_000)
        // Two sounds after a manual start follow D-08: the phone plays on.
        assertOnly(onPhone)
        assertSettled()
    }

    @Test
    fun manualResumeWithoutAStartThereKeepsTheUsersSound() = eachDirection { source, _ ->
        startOn(source)
        source.loses(ofType("START"))
        source.handOver()
        quiet()
        source.press()
        source.pause()
        pass(5_000)
        assertOnly(null)
        assertTrue(source.notice!!.startsWith("notStarted"), source.notice)
        assertSettled()
    }

    @Test
    fun transferRightAfterIndependentChangesNeedsAnAnswerOnlyWhenPlacesTie() = eachDirection { source, receiver ->
        disconnect()
        source.seek(0, 10_000)
        receiver.seek(0, 20_000)
        source.play()
        connect()
        source.handOver()
        quiet()
        assertOnly(source)
        assertEquals(1, mac().questions)
        assertEquals(1, sync.view.questions.size)
        sync.answer(sync.view.questions.single(), if (source === onPhone) pg.audiobook.domain.Side.PHONE else pg.audiobook.domain.Side.MAC)
        quiet()
        source.handOver()
        quiet()
        assertOnly(receiver)
        assertEquals(TrackPosition(0, 10_000), receiver.place)
        assertSettled()
    }

    @Test
    fun refusalBeforeThePauseLeavesTheSourcePlaying() = eachDirection { source, receiver ->
        for (reason in listOf(SyncRefusal.LID_CLOSED, SyncRefusal.NO_OUTPUT, SyncRefusal.AUDIO_BUSY, SyncRefusal.FILE_UNAVAILABLE)) {
            startOn(source)
            receiver.refuse(reason)
            source.handOver()
            assertOnly(source)
            assertTrue(source.notice!!.startsWith("refused"), source.notice)
            assertFalse(source.isPending)
        }
        receiver.refuse(null)
        receiver.open("other")
        source.handOver()
        assertOnly(source)
        assertTrue(source.notice!!.contains("ileUnavailable") || source.notice!!.contains("FILE_UNAVAILABLE"), source.notice)
    }

    @Test
    fun fullDiskBlocksTheTransferButNotListening() = eachDirection { source, receiver ->
        startOn(source)
        receiver.fillDisk(true)
        source.handOver()
        assertOnly(source)
        receiver.fillDisk(false)
        source.fillDisk(true)
        source.handOver()
        assertOnly(source)
        assertEquals("storage", source.notice)
        source.fillDisk(false)
        // The disk fills up between READY and the pause.
        if (source === onPhone) beforeHandling = { if (it.type == "READY") phone.isDiskFull = true }
        else losesOutgoing = { if (it.type == "READY") tell("disk full"); false }
        source.handOver()
        quiet()
        assertOnly(source)
        assertEquals("storage", source.notice)
        beforeHandling = {}
        losesOutgoing = { false }
        source.fillDisk(false)
        assertSettled()
    }

    @Test
    fun soundThatCannotBeSavedStopsEverywhere() = eachDirection { source, receiver ->
        startOn(source)
        receiver.soundStarts(false)
        source.handOver()
        quiet()
        receiver.fillDisk(true)
        if (receiver === onPhone) phone.grow() else tell("grow")
        assertOnly(null)
        assertEquals("interrupted", source.notice)
        receiver.fillDisk(false)
        disconnect()
        connect()
        assertSettled()
    }

    @Test
    fun takeWithoutAnAnswerPlaysLocallyAndRejectsTheLatePrepare() = eachDirection { source, receiver ->
        startOn(source)
        source.loses(ofType("PREPARE"))
        receiver.press()
        quiet()
        assertOnly(source)
        val late = (if (source === onPhone) sent else received).last { it.type == "PREPARE" }
        // The other device seems dead, so neither its sound nor its messages reach this one.
        source.loses { true }
        pass(2_000)
        assertTrue(receiver.isPlaying)
        val before = receiver.begins
        source.loses { false }
        if (source === onPhone) connection!!.send(late) else assertTrue(sync.handle(late))
        quiet()
        assertEquals(before, receiver.begins)
        disconnect()
        connect()
        assertOnly(onPhone)
        pass(10_000)
        assertSettled()
    }

    @Test
    fun anotherCopyIsClaimedInsteadOfTransferred() = eachDirection { source, receiver ->
        receiver.open(files[0], files[1], "x")
        startOn(source)
        receiver.press()
        quiet()
        assertOnly(receiver)
        assertEquals(1, (sent + received).count { it.type == "CLAIM" })
        assertEquals(TrackPosition(1, 620_000), source.place)
        assertEquals("pausedForMac".takeIf { source === onPhone } ?: "pausedForPhone", source.notice)
    }

    @Test
    fun refusedTakeFallsBackToTheClaim() = eachDirection { source, receiver ->
        startOn(source)
        if (source === onPhone) phone.open("other") else tell("open other")
        source.play()
        source.loses(ofType("STATE"))
        source.pause()
        source.open(*files)
        source.play()
        source.loses { false }
        receiver.press()
        quiet()
        assertOnly(receiver)
    }

    @Test
    fun refusedClaimStartsNothing() = eachDirection { source, receiver ->
        receiver.open("other")
        startOn(source)
        source.fillDisk(true)
        receiver.press()
        assertOnly(source)
        assertTrue(receiver.notice!!.startsWith("notReleased"), receiver.notice)
        source.fillDisk(false)
    }

    @Test
    fun unansweredClaimPlaysLocallyAndALateOneOnlyPauses() = eachDirection { source, receiver ->
        receiver.open("other")
        startOn(source)
        receiver.loses(ofType("CLAIM"))
        source.loses(ofType("STATE"))
        receiver.press()
        quiet()
        val claim = (if (receiver === onPhone) sent else received).last { it.type == "CLAIM" }
        assertOnly(source)
        // Otherwise the Mac would pause on its own, because the phone plays too.
        receiver.loses(ofType("STATE"))
        pass(2_000)
        assertTrue(receiver.isPlaying)
        source.loses { false }
        receiver.pause()
        if (receiver === onPhone) connection!!.send(claim) else assertTrue(sync.handle(claim))
        quiet()
        // The late RELEASED starts nothing.
        assertEquals("RELEASED", (if (receiver === onPhone) received else sent).last { it.re == claim.id }.type)
        assertOnly(null)
    }

    @Test
    fun sleepBeforeTheAnswerCancelsTheStart() = eachDirection { source, receiver ->
        for (type in listOf("TAKE", "CLAIM")) {
            reset()
            if (type == "CLAIM") receiver.open("other")
            startOn(source)
            receiver.loses(ofType(type))
            receiver.press()
            quiet()
            receiver.disturb()
            pass(3_600_000)
            assertOnly(source)
            assertNull(receiver.progress)
            assertTrue(receiver.notice!!.startsWith("failedHere"), receiver.notice)
        }
    }

    @Test
    fun takeWhenTheOtherHasJustStoppedPlaysLocallyFromItsLastPlace() = eachDirection { source, receiver ->
        startOn(source)
        source.listen(4_000)
        // The news about the pause comes only after TAKE.
        val late = mutableListOf<LinkMessage>()
        source.loses { (it.type == "STATE").also { isState -> if (isState) late += it } }
        source.pause()
        quiet()
        source.loses { false }
        if (source === onPhone) losesOutgoing = { message -> late.forEach { connection!!.send(it) }; late.clear(); false }
        else beforeHandling = { message -> if (message.type == "REFUSED") late.forEach { assertTrue(sync.handle(it)) }.also { late.clear() } }
        receiver.press()
        quiet()
        assertOnly(receiver)
        assertEquals(TrackPosition(1, 624_000), receiver.place)
        assertSettled()
    }

    @Test
    fun phoneDoesNotResumeOverAnotherApp() {
        reset()
        startOn(onPhone)
        onMac.soundStarts(false)
        onPhone.handOver()
        quiet()
        phone.hasOtherSound = true
        pass(3_000)
        assertOnly(null)
        assertTrue(onPhone.notice!!.startsWith("notStarted"), onPhone.notice)
    }

    // Notification, only on the phone

    @Test
    fun touchStartsSoundWithinAMinute() {
        reset()
        startOn(onMac)
        phone.needsTap = true
        onMac.handOver()
        await("notification") { sync.transfer.askingId != null }
        assertOnly(onMac)
        assertEquals("waitingfortap", onMac.progress)
        pass(30_000)
        tell("listen 30000")
        quiet()
        sync.transfer.tapped()
        await("Sound") { phone.isActive }
        assertOnly(onPhone)
        assertEquals(TrackPosition(1, 650_000), mine.place)
        assertSettled()
    }

    @Test
    fun lateTouchStartsNothing() {
        reset()
        startOn(onMac)
        phone.needsTap = true
        onMac.handOver()
        await("notification") { sync.transfer.askingId != null }
        val id = sync.transfer.askingId
        // Android delivers the timer late, so the app checks the time itself.
        clock += 60_000
        sync.transfer.tapped(id)
        quiet()
        assertOnly(onMac)
        assertEquals("refused(Optional(Domain.SyncRefusal.tapExpired))", onMac.notice)
        sync.transfer.tapped(id)
        assertOnly(onMac)
        assertEquals(0, phone.begins)
        assertSettled()
    }

    @Test
    fun lostReadyAfterTheTouchLeavesTheMacPlaying() {
        reset()
        startOn(onMac)
        phone.needsTap = true
        onMac.handOver()
        await("notification") { sync.transfer.askingId != null }
        losesOutgoing = ofType("READY")
        sync.transfer.tapped()
        quiet()
        losesOutgoing = { false }
        pass(10_000)
        assertOnly(onMac)
        pass(60_000)
        assertOnly(onMac)
        assertEquals("noAnswer", onMac.notice)
        assertSettled()
    }

    @Test
    fun newCycleOnThePhoneWhileTheNotificationWaitsIsAConflict() {
        reset()
        startOn(onMac)
        phone.needsTap = true
        onMac.handOver()
        await("notification") { sync.transfer.askingId != null }
        phone.edit { it.startCycle(UUID.randomUUID().toString(), "phone", 0) }
        quiet()
        sync.transfer.tapped()
        quiet()
        assertOnly(onMac)
        assertEquals(0, phone.begins)
        assertEquals(1, mac().questions)
        // The Mac did not even pause.
        assertFalse(received.any { it.type == "START" })
    }

    // Messages

    @Test
    fun secondTransferAtTheSameTimeIsBusy() = eachDirection { source, receiver ->
        startOn(source)
        receiver.loses(ofType("READY"))
        source.handOver()
        quiet()
        val prepare = (if (source === onPhone) sent else received).last { it.type == "PREPARE" }
        val second = prepare.copy(id = "second", body = prepare.body.copy(transfer = "second"))
        if (source === onPhone) connection!!.send(second) else assertTrue(sync.handle(second))
        quiet()
        val answers = if (source === onPhone) received else sent
        assertEquals("BUSY", answers.last { it.body.transfer == "second" }.body.reason)
        receiver.loses { false }
        pass(10_000)
        assertOnly(source)
        assertSettled()
    }

    @Test
    fun startWithoutAGrantIsRefused() = eachDirection { source, receiver ->
        startOn(source)
        val state = if (source === onPhone) sync.stateOf(phone.openBook) else assertNotNull(sync.view.mac)
        val start = LinkMessage("START", LinkBody(state = state, grant = "made up", transfer = "unknown"))
        val before = receiver.begins
        if (source === onPhone) connection!!.send(start) else assertTrue(sync.handle(start))
        quiet()
        assertOnly(source)
        assertEquals(before, receiver.begins)
    }

    @Test
    fun unpairingForgetsAnUnresolvedTransfer() {
        reset()
        startOn(onMac)
        losesIncoming = ofType("START")
        onMac.handOver()
        quiet()
        assertTrue(onMac.isPending)
        tell("unpair")
        assertFalse(onMac.isPending)
        assertNull(onMac.progress)
    }

    @Test
    fun unpairingStopsAStartWithoutAResult() {
        // The Mac last, because it really forgets the phone.
        for (receiver in listOf(onPhone, onMac)) {
            reset()
            startOn(receiver.other)
            val before = receiver.place
            receiver.soundStarts(false)
            receiver.other.handOver()
            quiet()
            assertEquals("startinghere", receiver.progress)
            receiver.unpair()
            assertNull(receiver.progress)
            receiver.grow()
            assertFalse(receiver.isPlaying)
            assertEquals(before, receiver.place)
        }
    }
}
