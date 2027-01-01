package pg.audiobook.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Robolectric gives the driver a working `android.database.SQLException`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val folder by lazy { temporary.newFolder() }
    private val opened = mutableListOf<Database>()
    private var clock = 1_000L

    private fun database(migrations: Migrations = Migrations.Released) =
        Database(folder, BundledSQLiteDriver(), migrations) { clock++ }.also { opened += it }

    private fun Database.addBook(title: String) =
        session.run("INSERT INTO edition (added_at, title, seq) VALUES (0, ?, ?)", title, session.nextSeq())

    private fun Database.titles() = session.all("SELECT title FROM edition ORDER BY id") { it.getText(0) }
    private fun Database.installation() = session.one("SELECT installation FROM meta") { it.getText(0) }
    private fun second(sql: String) = Migrations { if (it == 2) sql else Migrations.Released.read(it) }

    @AfterTest
    fun close() = opened.forEach { it.close() }

    @Test
    fun `the released schema opens and survives a restart`() {
        val first = database().apply { open() }
        first.addBook("Lalka")
        val installation = first.installation()
        first.close()
        val again = database().apply { open() }
        assertEquals(listOf("Lalka"), again.titles())
        assertEquals(installation, again.installation())
        assertEquals("wal", again.session.one("PRAGMA journal_mode") { it.getText(0) })
        assertEquals(1, again.session.long("PRAGMA foreign_keys"))
    }

    @Test
    fun `a second connection cannot use the database`() {
        database().open()
        assertFailsWith<DatabaseProblem.Unavailable> { database().open() }
    }

    @Test
    fun `a failed transaction changes nothing`() {
        val database = database().apply { open() }
        assertFailsWith<IllegalStateException> {
            database.session.transaction {
                database.addBook("Lalka")
                error("stop")
            }
        }
        assertEquals(emptyList(), database.titles())
    }

    @Test
    fun `a migration keeps the data and a copy from before`() {
        database().apply { open() }.also { it.addBook("Lalka") }.close()
        val migrated = database(second("ALTER TABLE edition ADD COLUMN note TEXT;\nPRAGMA user_version = 2;\n")).apply { open() }
        assertEquals(listOf("Lalka"), migrated.titles())
        assertTrue(folder.resolve("kopie/przed-migracja-z-1.db").exists())
    }

    @Test
    fun `a broken migration leaves the old database`() {
        database().apply { open() }.also { it.addBook("Lalka") }.close()
        listOf(
            "CREATE TABLE extra (a);\nINSERT INTO edition (id) VALUES (9);\nPRAGMA user_version = 2;\n",
            "CREATE TABLE extra (a);\nDELETE FROM edition;\nPRAGMA user_version = 2;\n",
            "CREATE TABLE extra (a);\n",
        ).forEach { assertFailsWith<DatabaseProblem.NotMigrated> { database(second(it)).open() } }
        val old = database().apply { open() }
        assertEquals(listOf("Lalka"), old.titles())
        assertEquals(0, old.session.long("SELECT count(*) FROM sqlite_schema WHERE name = 'extra'"))
    }

    @Test
    fun `a newer database is not touched`() {
        database(second("PRAGMA user_version = 2;\n")).apply { open() }.close()
        val before = folder.resolve("pg.db").readBytes()
        assertFailsWith<DatabaseProblem.Newer> { database().open() }
        assertTrue(before.contentEquals(folder.resolve("pg.db").readBytes()))
    }

    @Test
    fun `only the three newest copies stay`() {
        val database = database().apply { open() }
        repeat(5) { database.backUp() }
        val times = database.backups().map { it.atMs }
        assertEquals(3, times.size)
        assertEquals(times.sortedDescending(), times)
        assertEquals(clock - 1, times.first())
    }

    @Test
    fun `restoring a copy keeps the replaced data and starts a new installation`() {
        val database = database().apply { open() }
        database.addBook("Lalka")
        database.backUp()
        database.addBook("Faraon")
        val installation = database.installation()
        database.restore(database.backups().single())
        assertEquals(listOf("Lalka"), database.titles())
        assertNotEquals(installation, database.installation())

        database.restore(database.backups().first())
        assertEquals(listOf("Lalka", "Faraon"), database.titles())
    }

    @Test
    fun `a damaged database is reported, kept and replaced only on request`() {
        val database = database().apply { open() }
        repeat(200) { database.addBook("Książka numer $it") }
        database.backUp()
        database.close()
        val file = folder.resolve("pg.db")
        val damaged = file.readBytes().also { it.fill(0x55, 5_000, it.size) }
        file.writeBytes(damaged)

        val broken = database()
        assertFailsWith<DatabaseProblem.Damaged> { broken.open() }
        assertTrue(damaged.contentEquals(file.readBytes()))
        broken.restore(broken.backups().first())
        assertEquals(200, broken.titles().size)
        val kept = folder.listFiles()!!.single { it.name.startsWith("uszkodzona-") }
        assertTrue(damaged.contentEquals(File(kept, "pg.db").readBytes()))
    }

    @Test
    fun `the last changes of a damaged database are set aside with it`() {
        val running = database().apply { open() }
        repeat(200) { running.addBook("Książka numer $it") }
        running.session.all("PRAGMA wal_checkpoint(TRUNCATE)") { }
        running.addBook("Ostatnia")
        val files = listOf("pg.db", "pg.db-wal").associateWith { folder.resolve(it).readBytes() }
        running.close()
        val damaged = files.getValue("pg.db").also { it.fill(0x55, 5_000, it.size) }
        folder.resolve("pg.db").writeBytes(damaged)
        folder.resolve("pg.db-wal").writeBytes(files.getValue("pg.db-wal"))

        val broken = database()
        repeat(2) { assertFailsWith<DatabaseProblem.Damaged> { broken.open() } }
        broken.setAside()
        broken.open()
        val kept = folder.listFiles()!!.single { it.name.startsWith("uszkodzona-") }
        assertTrue(files.getValue("pg.db-wal").contentEquals(File(kept, "pg.db-wal").readBytes()))
        assertFalse(folder.resolve("pg.db-wal.zachowany").exists())
    }

    @Test
    fun `an emptied or lost database is not a first start`() {
        val database = database().apply { open() }
        database.addBook("Lalka")
        database.backUp()
        database.backUp()
        database.close()
        folder.resolve("pg.db").writeBytes(ByteArray(0))
        database.backups().first().file.writeBytes(ByteArray(0))
        assertFailsWith<DatabaseProblem.Damaged> { database.open() }
        folder.resolve("pg.db").delete()
        assertFailsWith<DatabaseProblem.Damaged> { database.open() }
        assertEquals(listOf(false, true), database.backups().map(database::isIntact))
        database.restore(database.backups().last())
        assertEquals(listOf("Lalka"), database.titles())
    }

    @Test
    fun `a refused file is reported and the next opening works`() {
        database().apply { open() }.also { it.addBook("Lalka") }.close()
        val stamp = folder.resolve("pg.stamp")
        stamp.delete()
        stamp.mkdir()
        val database = database()
        assertFailsWith<DatabaseProblem.Unavailable> { database.open() }
        assertFalse(database.isOpen)
        stamp.delete()
        database.open()
        assertEquals(listOf("Lalka"), database.titles())
    }

    @Test
    fun `a damaged copy is not restored`() {
        val database = database().apply { open() }
        database.addBook("Lalka")
        database.backUp()
        val backup = database.backups().single()
        backup.file.writeBytes(ByteArray(8_192) { 1 })
        assertFailsWith<DatabaseProblem.Damaged> { database.restore(backup) }
        assertEquals(listOf("Lalka"), database.titles())
        assertFalse(folder.resolve("pg.db.new").exists())
        assertTrue(folder.resolve("kopie").listFiles()!!.none { it.name.endsWith(".new") })
    }
}
