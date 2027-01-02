package pg.audiobook.link

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import pg.audiobook.domain.BookState
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.TrackPosition

class SyncInteropTest : InteropTest() {
    private val mine get() = phone.listening("Lalka")
    private val theirs get() = onMac("Lalka")
    private fun history() = phone.history("Lalka").map { it.entry.place }
    private fun seek(track: Int, offsetMs: Long) = phone.onMain { phone.player.seek(track, offsetMs) }
    private fun notice() = view.notice

    /** The same furthest progress with the phone at 10 s and the Mac at 20 s. */
    private fun makeTie(): PhoneSync.Question {
        agree()
        disconnect()
        seek(0, 10_000)
        tell("seek 0 20000")
        connect()
        await("the question") { view.questions.isNotEmpty() && mac().questions == 1 }
        quiet()
        return view.questions.single()
    }

    private fun answer(question: PhoneSync.Question, side: Side) = phone.onMain { phone.sync.answer(question.id, side) }

    // One-sided changes

    @Test
    fun `places go both ways without a history`() {
        agree()
        listen(10_000)
        assertAgreed(1, 60_000)
        listenOnMac(5_000)
        assertAgreed(1, 65_000)
        assertEquals(TrackPosition(1, 65_000), view.states.values.single().place)
        assertEquals(emptyList(), history())
    }

    @Test
    fun `a rewind made offline holds against the furthest progress and can be taken back on the other device`() {
        agree()
        disconnect()
        seek(0, 5_000)
        connect()
        assertAgreed(0, 5_000, TrackPosition(1, 50_000))
        assertEquals(listOf(TrackPosition(1, 50_000)), history())
        tell("undo")
        assertAgreed(1, 50_000)
        assertEquals(listOf(TrackPosition(0, 5_000) to false, TrackPosition(1, 50_000) to true), phone.history("Lalka").map { it.entry.place to it.isUndone })
    }

    @Test
    fun `a finished book and a new cycle go over`() {
        agree()
        phone.onMain { phone.player.finish() }
        assertAgreed(1, 50_000)
        assertTrue(theirs.isFinished)
        disconnect()
        tell("cycle")
        listenOnMac(7_000)
        connect()
        assertAgreed(0, 7_000)
        assertFalse(theirs.isFinished)
        assertEquals("1", phone.history("Lalka").single().entry.cycle)
    }

    @Test
    fun `a book finished and started again offline keeps its end on the other device`() {
        agree()
        disconnect()
        phone.onMain {
            phone.player.finish()
            phone.player.startCycle()
        }
        connect()
        assertAgreed(0, 0)
        disconnect()
        connectAndSettle()
        tell("undo")
        await("the finished cycle") { theirs.isFinished && theirs.cycle == "1" }
    }

    @Test
    fun `a change made right after a new cycle does not lose the end of the previous one`() {
        agree()
        disconnect()
        phone.onMain {
            phone.player.finish()
            phone.player.startCycle()
        }
        connect()
        assertAgreed(0, 0)
        runBlocking { phone.library.setShelved(phone.row("Lalka")!!.id, true) }
        await("the shelf") { theirs.isShelved }
        disconnect()
        connectAndSettle()
        tell("undo")
        await("the finished cycle") { mine.finishedAtMs != null && mine.cycle == "1" && theirs.isFinished }
    }

    @Test
    fun `going back to a finished cycle keeps the progress made after the entry`() {
        agree()
        seek(0, 1_000)
        seek(2, 20_000)
        listen(1_000)
        phone.onMain {
            phone.player.finish()
            phone.player.startCycle()
        }
        assertAgreed(0, 0)
        val oldest = phone.history("Lalka").last()
        assertEquals(TrackPosition(1, 50_000), oldest.entry.furthest)
        phone.onMain {
            phone.player.edit(remembers = true) { undo(oldest.entry, oldest.finishedAtMs, oldest.cycleFurthest, it, System.currentTimeMillis()) }
            phone.player.onChange(PlayerChange.MOVED)
        }
        assertAgreed(1, 50_000, TrackPosition(2, 21_000))
    }

    @Test
    fun `going back to a cycle that ended on the other device does not take its end away`() {
        agree()
        seek(0, 1_000)
        quiet()
        disconnect()
        tell("seek 2 20000")
        listenOnMac(1_000)
        tell("finish")
        tell("cycle")
        connect()
        assertAgreed(0, 0)
        val oldest = phone.history("Lalka").last()
        phone.onMain {
            phone.player.edit(remembers = true) { undo(oldest.entry, oldest.finishedAtMs, oldest.cycleFurthest, it, System.currentTimeMillis()) }
            phone.player.onChange(PlayerChange.MOVED)
        }
        assertAgreed(1, 50_000, TrackPosition(2, 21_000))
        assertTrue(theirs.isFinished)
        disconnect()
        connectAndSettle()
        assertAgreed(1, 50_000, TrackPosition(2, 21_000))
    }

    @Test
    fun `the last places of books go over although others are opened at once`() {
        agree()
        book(phoneFiles, "Potop", "xy")
        book(phoneFiles, "Faraon", "vw")
        phone.import(phoneFiles)
        quiet()
        val (second, third) = phone.book("Potop") to phone.book("Faraon")
        phone.onMain {
            phone.player.listen(9_000)
            phone.player.open(second)
            phone.player.seek(1, 27_000)
            phone.player.open(third)
        }
        await("the last places") { theirs.place == TrackPosition(1, 59_000) && onMac("Potop").place == TrackPosition(1, 27_000) }
    }

    @Test
    fun `a lost acknowledgement changes nothing`() {
        agree()
        losesIncoming = { it.type == "STATE_ACK" }
        listen(10_000)
        await("the place on the Mac") { theirs.place == TrackPosition(1, 60_000) }
        disconnect()
        val before = mine
        connect()
        assertAgreed(1, 60_000)
        assertEquals(before, mine)
    }

    // Independent changes

    @Test
    fun `further progress wins and the other place stays in the history of both`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        connect()
        assertAgreed(1, 70_000)
        assertEquals(listOf(TrackPosition(1, 55_000)), history())
        disconnect()
        listen(20_000)
        listenOnMac(5_000)
        connect()
        assertAgreed(1, 90_000)
        assertEquals(listOf(TrackPosition(1, 75_000), TrackPosition(1, 55_000)), history())
    }

    @Test
    fun `a tie asks and changes nothing until the answer`() {
        val question = makeTie()
        assertEquals(TrackPosition(0, 10_000) to TrackPosition(0, 20_000), mine.place to theirs.place)
        assertEquals(question.id, theirs.question)
        answer(question, Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 50_000))
        assertTrue(TrackPosition(0, 10_000) in history())
    }

    @Test
    fun `a question keeps its name after reconnecting and the Mac can answer`() {
        val question = makeTie()
        disconnect()
        assertEquals(0, view.questions.size)
        connect()
        await("the question") { view.questions.isNotEmpty() }
        assertEquals(question.id, view.questions.single().id)
        tell("answer phone")
        assertAgreed(0, 10_000, TrackPosition(1, 50_000))
        assertTrue(TrackPosition(0, 20_000) in history())
    }

    @Test
    fun `different cycles ask and keep their own progress`() {
        agree()
        disconnect()
        tell("cycle")
        listenOnMac(40_000)
        listen(10_000)
        connect()
        await("the question") { view.questions.isNotEmpty() }
        answer(view.questions.single(), Side.MAC)
        assertAgreed(0, 40_000)
        val old = phone.history("Lalka").first { it.entry.place == TrackPosition(1, 60_000) }.entry
        assertEquals("1" to TrackPosition(1, 60_000), old.cycle to old.furthest)
    }

    @Test
    fun `listening during a question does not answer it`() {
        makeTie()
        listen(3_000)
        quiet()
        assertEquals(1 to 1, view.questions.size to mac().questions)
        assertEquals(TrackPosition(0, 13_000), view.questions.single().phone.place)
        assertEquals(TrackPosition(0, 13_000) to TrackPosition(0, 20_000), mine.place to theirs.place)
        answer(view.questions.single(), Side.PHONE)
        assertAgreed(0, 13_000, TrackPosition(1, 50_000))
    }

    @Test
    fun `the chosen phone plays on and the phone that was not chosen stops`() {
        val question = makeTie()
        phone.onMain { phone.player.play() }
        answer(question, Side.PHONE)
        await("the result") { view.questions.isEmpty() && mac().questions == 0 }
        quiet()
        assertTrue(phone.player.isActive)
        assertEquals(TrackPosition(0, 10_000) to TrackPosition(0, 10_000), mine.place to theirs.place)

        disconnect()
        phone.onMain { phone.player.pause() }
        seek(0, 30_000)
        tell("seek 0 40000")
        phone.onMain { phone.player.play() }
        connect()
        await("the second question") { view.questions.isNotEmpty() }
        answer(view.questions.single(), Side.MAC)
        await("silence") { !phone.player.isActive }
        assertAgreed(0, 40_000, TrackPosition(1, 50_000))
    }

    @Test
    fun `a lost result is sent again after reconnecting`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        losesIncoming = { it.type == "RESOLVED" }
        connect()
        await("the result") { received.any { it.type == "RESOLVED" } }
        quiet()
        assertEquals(TrackPosition(1, 55_000), mine.place)
        disconnect()
        connect()
        assertAgreed(1, 70_000)
    }

    @Test
    fun `an accepted result counts when its answer is lost`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        losesOutgoing = { it.type == "STATE" && it.re != null }
        connect()
        await("the result on the phone") { mine.place == TrackPosition(1, 70_000) }
        disconnect()
        connect()
        assertAgreed(1, 70_000)
    }

    @Test
    fun `a place changed on the phone before the result came is not lost`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        var isFirst = true
        beforeHandling = {
            if (it.type == "RESOLVED" && isFirst) {
                isFirst = false
                phone.player.listen(30_000)
            }
        }
        connect()
        assertAgreed(1, 85_000)
        assertTrue(TrackPosition(1, 70_000) in history())
    }

    @Test
    fun `the place of the Mac stays in the history when the phone starts before the result comes`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        beforeHandling = { if (it.type == "RESOLVED" && !phone.player.isActive) phone.player.play() }
        connect()
        assertAgreed(1, 55_000, TrackPosition(1, 70_000))
        assertEquals(listOf(TrackPosition(1, 70_000)), history())
    }

    @Test
    fun `a result for files that have just changed is not taken`() {
        agree()
        disconnect()
        listen(5_000)
        listenOnMac(20_000)
        book(phoneFiles, "inne", "d")
        var changes = 0
        beforeHandling = {
            if (it.type == "RESOLVED" && !phone.player.isActive) {
                phone.player.play()
                phone.beforeChange = {
                    if (++changes == 2) {
                        phoneFiles.resolve("inne/01.mp3").renameTo(phoneFiles.resolve("Lalka/00.mp3"))
                        phone.import(phoneFiles)
                    }
                }
            }
        }
        connect()
        await("the result") { changes >= 2 }
        quiet()
        assertEquals(emptyList(), history())
    }

    @Test
    fun `a playing device keeps its place against further progress`() {
        agree()
        disconnect()
        listenOnMac(30_000)
        phone.onMain {
            phone.player.play()
            phone.player.listen(1_000)
        }
        connect()
        await("the joint state") { theirs.place == TrackPosition(1, 51_000) && theirs.furthest == TrackPosition(1, 80_000) }
        assertEquals(TrackPosition(1, 51_000) to TrackPosition(1, 80_000), mine.place to mine.furthest)
        assertTrue(phone.player.isActive)
        quiet()
        assertTrue(TrackPosition(1, 80_000) in history())
    }

    @Test
    fun `speed has its own revision and the phone wins`() {
        agree()
        disconnect()
        phone.onMain { phone.player.setRate(125) }
        tell("rate 150")
        connect()
        await("one speed") { mine.ratePercent == 125 && theirs.ratePercent == 125 }
        assertAgreed(1, 50_000)
        tell("rate 200")
        await("the next speed") { mine.ratePercent == 200 }
        assertEquals(emptyList(), history())
    }

    // One session

    @Test
    fun `the Mac stops when both play, also with another book`() {
        shareBook()
        book(macFiles, "Potop", "xy")
        tell("import ${macFiles.path}")
        tell("open Potop")
        connectAndSettle()
        disconnect()
        tell("play")
        phone.onMain { phone.player.play() }
        connect()
        await("silence on the Mac") { !mac().isPlaying }
        assertTrue(phone.player.isActive)
        assertEquals("pausedForPhone", mac().notice)
    }

    @Test
    fun `the Mac plays on when the phone has no sound`() {
        agree()
        disconnect()
        phone.player.hasSound = false
        tell("play")
        phone.onMain { phone.player.play() }
        connect()
        await("the check") { received.any { it.type == "STATE_GET" } }
        quiet()
        assertTrue(mac().isPlaying)
    }

    // Synchronizuj

    @Test
    fun `sync works both ways without sound`() {
        agree()
        disconnect()
        tell("open Lalka")
        tell("seek 0 30000")
        connect()
        assertAgreed(0, 30_000, TrackPosition(1, 50_000))
        seek(2, 1_000)
        quiet()
        phone.onMain { phone.sync.sync() }
        await("the answer") { notice() == PhoneSync.Notice.SetOnMac }
        assertAgreed(2, 1_000, TrackPosition(1, 50_000))
        tell("seek 0 1000")
        tell("sync")
        await("the answer on the Mac") { mac().notice == "setOnPhone" }
        assertAgreed(0, 1_000, TrackPosition(1, 50_000))
        assertFalse(phone.player.isActive || mac().isPlaying)
    }

    @Test
    fun `a playing Mac asks for a confirmation`() {
        agree()
        tell("play")
        phone.onMain { phone.sync.sync() }
        await("the question") { view.needsConfirmation }
        assertTrue(mac().isPlaying)
        phone.onMain { phone.sync.confirm() }
        await("the answer") { notice() == PhoneSync.Notice.SetOnMac }
        assertFalse(mac().isPlaying)
        assertAgreed(1, 50_000)
    }

    @Test
    fun `a playing phone asks for a confirmation that a pause takes away`() {
        agree()
        phone.onMain { phone.player.play() }
        quiet()
        tell("sync")
        await("the question") { mac().needsConfirmation }
        phone.onMain { phone.player.pause() }
        tell("confirm")
        await("the refusal") { mac().notice == "refused(Optional(Domain.SyncRefusal.grantVoid))" }
        tell("sync")
        await("the answer") { mac().notice == "setOnPhone" }
        assertAgreed(1, 50_000)
    }

    @Test
    fun `a book started just before a sync is saved asks for a confirmation`() {
        agree()
        tell("seek 0 30000")
        quiet()
        var changes = 0
        phone.beforeChange = {
            if (++changes == 2) {
                phone.player.seek(2, 7_000)
                phone.player.play()
            }
        }
        tell("sync")
        await("the question") { mac().needsConfirmation }
        assertEquals(TrackPosition(2, 7_000) to true, mine.place to phone.player.isActive)
    }

    @Test
    fun `anything that the user does during a confirmed sync takes the consent back`() {
        agree()
        book(phoneFiles, "Potop", "xy")
        phone.import(phoneFiles)
        quiet()
        val other = phone.book("Potop")
        fun actDuringChange(number: Int, act: () -> Unit) {
            phone.beforeChange = {}
            phone.open("Lalka")
            phone.onMain { phone.player.play() }
            quiet()
            tell("sync")
            await("the question") { mac().needsConfirmation }
            var changes = 0
            phone.beforeChange = { if (++changes == number) act() }
            tell("confirm")
            await("the refusal") { mac().notice == "refused(Optional(Domain.SyncRefusal.grantVoid))" }
            tell("seek 0 1000")
            quiet()
        }
        for (number in 1..3) {
            actDuringChange(number) {
                phone.player.pause()
                phone.player.seek(2, 7_000L + number)
            }
            assertTrue(TrackPosition(2, 7_000L + number) in history())
            actDuringChange(number) { phone.player.open(other) }
        }
    }

    @Test
    fun `files that changed during a sync keep their own place`() {
        agree()
        book(phoneFiles, "inne", "d")
        beforeHandling = {
            if (it.type == "SYNC_APPLIED") {
                phoneFiles.resolve("inne/01.mp3").renameTo(phoneFiles.resolve("Lalka/00.mp3"))
                phone.import(phoneFiles)
                phone.player.open(phone.book("Lalka"))
            }
        }
        phone.onMain { phone.sync.sync() }
        await("the refusal") { notice() == PhoneSync.Notice.Refused(SyncRefusal.COPY_DIFFERS) }
        assertEquals(TrackPosition(2, 50_000), mine.place)
    }

    @Test
    fun `a consent lasts a minute`() {
        agree()
        tell("play")
        phone.onMain { phone.sync.sync() }
        await("the question") { view.needsConfirmation }
        tell("advance 61")
        phone.onMain { phone.sync.confirm() }
        await("the refusal") { notice() == PhoneSync.Notice.Refused(SyncRefusal.GRANT_EXPIRED) }
        assertTrue(mac().isPlaying)
    }

    @Test
    fun `a repeated command does not move a newer place`() {
        agree()
        losesIncoming = { it.type == "STATE" }
        seek(0, 40_000)
        quiet()
        phone.onMain { phone.sync.sync() }
        await("the answer") { notice() == PhoneSync.Notice.SetOnMac }
        val command = sent.last { it.type == "SYNC_SET" }
        tell("seek 2 9000")
        val answers = received.count { it.type == "SYNC_APPLIED" }
        resend(command)
        await("the same answer") { received.count { it.type == "SYNC_APPLIED" } > answers }
        resend(command.copy(id = "late"))
        await("the refusal") { received.any { it.type == "REFUSED" && it.re == "late" && it.body.reason == "STALE" } }
        assertEquals(TrackPosition(2, 9_000), theirs.place)
    }

    @Test
    fun `sync waits for the answer to a question and needs the files`() {
        makeTie()
        phone.onMain { phone.sync.sync() }
        await("the refusal") { notice() == PhoneSync.Notice.Refused(SyncRefusal.CONFLICT) }
        tell("sync")
        await("the refusal on the Mac") { mac().notice == "refused(Optional(Domain.SyncRefusal.conflict))" }
        answer(view.questions.single(), Side.PHONE)
        assertAgreed(0, 10_000, TrackPosition(1, 50_000))
        tell("forget")
        quiet()
        phone.onMain { phone.sync.sync() }
        await("the missing copy") { notice() == PhoneSync.Notice.Refused(SyncRefusal.NO_COPY) }
    }

    @Test
    fun `no answer ends the command and the place goes over after reconnecting`() {
        agree()
        losesIncoming = { it.type == "SYNC_APPLIED" }
        seek(0, 3_000)
        quiet()
        phone.onMain { phone.sync.sync() }
        await("the answer on the way") { received.any { it.type == "SYNC_APPLIED" } }
        disconnect()
        assertEquals(PhoneSync.Notice.NoAnswer, notice())
        connect()
        assertAgreed(0, 3_000, TrackPosition(1, 50_000))
    }

    // Failures

    @Test
    fun `a full disk on the Mac changes nothing there and is not acknowledged`() {
        agree()
        tell("disk full")
        received.clear()
        listen(10_000)
        await("the refusal") { mac().notice == "storage" }
        quiet()
        assertEquals(TrackPosition(1, 50_000), theirs.place)
        assertFalse(received.any { it.type == "STATE_ACK" })
        phone.onMain { phone.sync.sync() }
        await("the refused sync") { notice() == PhoneSync.Notice.Refused(SyncRefusal.STORAGE) }
        tell("disk ok")
        listen(1_000)
        assertAgreed(1, 61_000)
    }

    @Test
    fun `a full disk on the phone keeps its place without a loop`() {
        agree()
        phone.isDiskFull = true
        listenOnMac(10_000)
        await("the refusal") { notice() == PhoneSync.Notice.Storage }
        quiet()
        val messages = received.size + sent.size
        assertEquals(TrackPosition(1, 50_000), mine.place)
        Thread.sleep(500)
        assertEquals(messages, received.size + sent.size)
        phone.isDiskFull = false
        disconnect()
        connect()
        assertAgreed(1, 60_000)
    }

    @Test
    fun `an answer that was not saved can be repeated`() {
        val question = makeTie()
        phone.isDiskFull = true
        answer(question, Side.MAC)
        await("the refusal") { notice() == PhoneSync.Notice.Storage && view.questions.singleOrNull()?.isAnswered == false }
        phone.isDiskFull = false
        quiet()
        answer(view.questions.single(), Side.MAC)
        assertAgreed(0, 20_000, TrackPosition(1, 50_000))
    }

    @Test
    fun `a restored older copy takes the newer place instead of repeating numbers`() {
        agree()
        disconnect()
        runBlocking { phone.library.backUp() }
        connect()
        listen(20_000)
        assertAgreed(1, 70_000)
        disconnect()
        val old = phone.library.installation
        runBlocking { phone.library.restore(phone.library.backups().first()) }
        assertNotEquals(old, phone.library.installation)
        phone.open("Lalka")
        assertEquals(TrackPosition(1, 50_000), mine.place)
        connect()
        assertAgreed(1, 70_000)
        listen(5_000)
        assertAgreed(1, 75_000)
        assertTrue(mine.revision[phone.library.installation] > 0)
    }

    @Test
    fun `a damaged state closes the connection`() {
        agree()
        val state = BookState(uid = phone.row("Lalka")!!.uid, place = TrackPosition(-1, 0))
        resend(message("STATE", LinkBody(state = state)))
        await("the end") { ask("state").endsWith("offline") }
        assertEquals(TrackPosition(1, 50_000), theirs.place)
    }

    @Test
    fun `unpairing closes the question without moving anyone`() {
        makeTie()
        tell("unpair")
        await("the end") { ask("state") == "STATE none offline" && theirs.question == null }
        assertEquals(TrackPosition(0, 10_000) to TrackPosition(0, 20_000), mine.place to theirs.place)
    }
}
