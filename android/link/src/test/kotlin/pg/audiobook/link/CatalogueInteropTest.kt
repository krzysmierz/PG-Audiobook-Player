package pg.audiobook.link

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import pg.audiobook.domain.TrackPosition

class CatalogueInteropTest : InteropTest() {
    private fun shelve(title: String, isShelved: Boolean = true) = runBlocking { phone.library.setShelved(phone.row(title)!!.id, isShelved) }
    private fun skipForward() = runBlocking { phone.library.settings() }.skipForwardMs
    private fun setSkipForward(ms: Long) = runBlocking { phone.library.save(phone.library.settings().copy(skipForwardMs = ms)) }
    private fun remove(title: String) = runBlocking { phone.shared.remove(phone.row(title)!!.id, isPaired = true) }

    @Test
    fun `books of both devices make one catalogue`() {
        book(phoneFiles, "Lalka", "ab")
        book(macFiles, "Lalka", "ab")
        book(phoneFiles, "Potop", "cd")
        book(macFiles, "Faraon", "ef")
        importBoth()
        connectAndSettle()
        assertEquals(setOf("Lalka", "Potop", "Faraon"), mac().books.map { it.title }.toSet())
        assertEquals(setOf("Lalka", "Potop", "Faraon"), runBlocking { phone.library.books() }.map { it.title }.toSet())
        assertFalse(onMac("Potop").hasCopy)
        assertEquals(phone.row("Lalka")!!.uid, onMac("Lalka").uid)
        assertEquals(listOf(100_023L, 100_023L), phone.book("Faraon").durationsMs)
        assertEquals("Lalka" to true, phone.row("Lalka")!!.let { it.title to it.isOnPartner })
        assertTrue(phone.row("Faraon")!!.let { it.isOnPartner && !it.hasCopy })

        disconnect()
        connectAndSettle()
        val records = (sent + received).mapNotNull { it.body.shared }
        assertEquals(0, records.sumOf { it.editions.size + it.cycles.size + it.history.size + it.settings.size }, "Nothing has changed")
    }

    @Test
    fun `a book known only from the other device keeps its place until its files come`() {
        book(phoneFiles, "Lalka")
        phone.import(phoneFiles)
        phone.open("Lalka")
        phone.onMain { phone.player.seek(1, 30_000) }
        connectAndSettle()
        assertEquals(TrackPosition(1, 30_000), onMac("Lalka").place)
        disconnect()
        book(macFiles, "Prus - Lalka")
        tell("import ${macFiles.path}")
        val found = mac().books.single()
        assertEquals(true to TrackPosition(1, 30_000), found.hasCopy to found.place)
        connectAndSettle()
        assertEquals(1, runBlocking { phone.library.books() }.size)
        assertEquals(1, mac().books.size)
        assertTrue(phone.row("Lalka")!!.isOnPartner)
    }

    @Test
    fun `a book added during the connection is shared with its place`() {
        connectAndSettle()
        book(macFiles, "Lalka")
        tell("import ${macFiles.path}")
        tell("open Lalka")
        tell("seek 2 5000")
        await("the new book") { phone.row("Lalka") != null && phone.listening("Lalka").place == TrackPosition(2, 5_000) }
    }

    @Test
    fun `a cover goes to the phone once`() {
        book(macFiles, "Lalka z okładką i okładka")
        tell("import ${macFiles.path}")
        val cover = assertNotNull(mac().books.single().cover)
        connectAndSettle()
        assertEquals(cover, runBlocking { phone.library.books() }.single().coverHash)
        assertNotNull(runBlocking { phone.library.cover(cover) })
        assertEquals(1, received.count { it.type == "COVER" })
    }

    @Test
    fun `a cover lost on the way is fetched after reconnecting`() {
        book(macFiles, "Lalka okładka")
        tell("import ${macFiles.path}")
        losesIncoming = { it.type == "COVER" }
        connect()
        await("the cover") { received.any { it.type == "COVER" } }
        assertNull(phone.row("Lalka okładka"))
        disconnect()
        connectAndSettle()
        assertNotNull(phone.row("Lalka okładka")!!.coverHash)
    }

    @Test
    fun `settings and shelved books follow and the phone wins independent changes`() {
        shareBook()
        connectAndSettle()
        tell("skip 30000")
        await("the setting") { skipForward() == 30_000L }
        shelve("Lalka")
        await("the shelf") { onMac("Lalka").isShelved }
        disconnect()
        tell("skip 60000")
        setSkipForward(10_000)
        connectAndSettle()
        assertEquals(10_000L to 10_000L, skipForward() to mac().skipForwardMs)
        tell("skip 120000")
        await("the next change") { skipForward() == 120_000L }
    }

    @Test
    fun `another set of files never moves the place`() {
        book(phoneFiles, "Lalka", "abc")
        book(macFiles, "Lalka", "ab")
        importBoth()
        phone.open("Lalka")
        phone.onMain { phone.player.seek(1, 30_000) }
        connectAndSettle()
        val mine = mac().books.single { it.hasCopy }
        assertEquals(TrackPosition.START, mine.place)
        // Both are in the catalogue until the folder on the Mac is complete.
        assertEquals(2, mac().books.size)

        book(macFiles, "Lalka", "abc")
        tell("import ${macFiles.path}")
        await("one book") { mac().books.size == 1 && runBlocking { phone.library.books() }.size == 1 }
        assertEquals(TrackPosition(1, 30_000), mac().books.single().place)
        assertEquals(phone.row("Lalka")!!.uid, mac().books.single().uid)
    }

    @Test
    fun `a confirmed removal reaches the other device and an old state does not bring the book back`() {
        book(phoneFiles, "Lalka")
        phone.import(phoneFiles)
        connectAndSettle()
        assertFalse(phone.row("Lalka")!!.isOnPartner)
        assertFalse(remove("Lalka"), "The phone still has its files")
        phone.forget(phoneFiles)
        quiet()
        assertTrue(remove("Lalka"))
        await("the removal") { mac().books.isEmpty() }
        disconnect()
        connectAndSettle()
        assertEquals(0, mac().books.size + runBlocking { phone.library.books() }.size)

        // Added again, it is newer than its removal.
        phone.import(phoneFiles)
        await("the book again") { mac().books.size == 1 }
        disconnect()
        connectAndSettle()
        assertEquals(1, runBlocking { phone.library.books() }.size)
    }

    @Test
    fun `a removal does not touch a book whose files came back meanwhile`() {
        book(phoneFiles, "Lalka")
        book(macFiles, "Lalka")
        phone.import(phoneFiles)
        phone.open("Lalka")
        phone.onMain {
            phone.player.listen(50_000)
            phone.player.seek(0, 1_000)
            phone.player.openBook = null
        }
        shelve("Lalka")
        connectAndSettle()
        disconnect()
        phone.forget(phoneFiles)
        tell("import ${macFiles.path}")
        assertTrue(remove("Lalka"))
        connectAndSettle()
        await("the return of the book") { phone.row("Lalka") != null }
        quiet()
        assertTrue(onMac("Lalka").hasCopy)
        assertTrue(phone.row("Lalka")!!.let { it.isOnPartner && it.isShelved })
        assertEquals(listOf(TrackPosition(0, 50_000)), phone.history("Lalka").map { it.entry.place })
    }

    @Test
    fun `the history of an incomplete book follows it into the whole one`() {
        book(phoneFiles, "Lalka", "abc")
        book(macFiles, "Lalka", "ab")
        importBoth()
        tell("open Lalka")
        tell("listen 50000")
        tell("seek 0 1000")
        tell("close")
        connectAndSettle()
        book(macFiles, "Lalka", "abc")
        tell("import ${macFiles.path}")
        await("one book") { mac().books.size == 1 && runBlocking { phone.library.books() }.size == 1 }
        quiet()
        assertEquals(listOf(TrackPosition(0, 50_000)), onMac("Lalka").history.map { it.place })
        assertEquals(listOf(TrackPosition(0, 50_000)), phone.history("Lalka").map { it.entry.place })
    }

    @Test
    fun `a book merged on one device and kept on the other ends with one exchange`() {
        book(phoneFiles, "Lalka", "abc")
        book(macFiles, "Lalka", "ab")
        importBoth()
        tell("open Lalka")
        tell("listen 50000")
        tell("seek 0 1000")
        tell("close")
        connectAndSettle()
        disconnect()
        book(macFiles, "Lalka", "abc")
        book(macFiles, "Potop", "xy")
        tell("import ${macFiles.path}")
        book(phoneFiles, "Lalka 2", "ab")
        phone.import(phoneFiles)
        val short = runBlocking { phone.library.books() }.single { it.files == 2 && it.hasCopy }
        phone.onMain {
            phone.player.open(runBlocking { phone.library.book(short.id) }!!)
            phone.player.seek(1, 3_000)
        }
        connectAndSettle()
        assertEquals(3, mac().books.size)
        assertEquals(TrackPosition(1, 3_000), mac().books.single { it.uid == short.uid }.place)
        assertEquals(1, runBlocking { phone.library.history(short.id) }.count { it.entry.place == TrackPosition(0, 50_000) })
    }

    @Test
    fun `the same files share their place also when another book holds their name`() {
        book(phoneFiles, "Lalka", "ab")
        book(macFiles, "Lalka", "ab")
        importBoth()
        book(macFiles, "Lalka", "abc")
        tell("import ${macFiles.path}")
        book(macFiles, "Lalka 2", "ab")
        tell("import ${macFiles.path}")
        tell("open Lalka 2")
        tell("listen 50000")
        connectAndSettle()
        assertEquals(TrackPosition(0, 50_000), phone.book(runBlocking { phone.library.books() }.single { it.hasCopy }.title).listening.place)
        assertEquals(2, mac().books.size)
        assertEquals(2, runBlocking { phone.library.books() }.size)
        disconnect()
        connectAndSettle()
        assertEquals(mac().books.mapNotNull { it.uid }.toSet(), runBlocking { phone.library.books() }.mapNotNull { it.uid }.toSet())
    }

    @Test
    fun `the place from before an accepted change of files reaches the other device`() {
        agree()
        val file = phoneFiles.resolve("Lalka/03.mp3")
        file.writeBytes(file.readBytes().let { it + it.copyOf(104) })
        phone.import(phoneFiles)
        quiet()
        phone.acceptChanged("Lalka")
        await("the place") { onMac("Lalka").history.any { it.place == TrackPosition(1, 50_000) } }
    }

    @Test
    fun `a default speed other than normal settles on both devices`() {
        runBlocking { phone.library.save(phone.library.settings().copy(defaultRatePercent = 125)) }
        shareBook()
        assertEquals(125 to 100, phone.listening("Lalka").ratePercent to onMac("Lalka").ratePercent)
        connectAndSettle()
        assertEquals(125 to 125, phone.listening("Lalka").ratePercent to onMac("Lalka").ratePercent)
    }

    @Test
    fun `a replaced phone gets everything from the Mac`() {
        agree()
        phone.onMain { phone.player.seek(0, 10_000) }
        phone.undo("Lalka")
        assertAgreed(1, 50_000)
        phone.onMain { phone.player.startCycle() }
        listen(5_000)
        assertAgreed(0, 5_000)
        disconnect()
        phone = TestPhone(temporary.newFolder("nowy"), phoneContext) { clock }
        connectAndSettle()
        assertEquals(TrackPosition(0, 5_000), phone.listening("Lalka").place)
        assertEquals(onMac("Lalka").history.map { it.place }, phone.history("Lalka").map { it.entry.place })
        assertEquals(TrackPosition(1, 50_000), phone.history("Lalka").first { it.entry.cycle == "1" }.entry.furthest)
    }

    @Test
    fun `a large library arrives in portions`() {
        repeat(60) { number -> book(phoneFiles, "Książka $number", "${'a' + number % 20}${'A' + number / 20}") }
        phone.import(phoneFiles)
        connect()
        await("all books") { mac().books.size == 60 }
    }
}
