package pg.audiobook.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

sealed class DatabaseProblem(message: String, cause: Throwable?) : IOException(message, cause) {
    class Damaged(cause: Throwable? = null) : DatabaseProblem("The database is damaged", cause)
    /** Another process holds the file or the storage failed. The data can be fine. */
    class Unavailable(cause: Throwable) : DatabaseProblem("The database cannot be opened now", cause)
    class Newer : DatabaseProblem("The database comes from a newer version of the app", null)
    class NotMigrated(cause: Throwable) : DatabaseProblem("The migration failed and changed nothing", cause)
}

/** SQLITE_CORRUPT and SQLITE_NOTADB, which the driver reports only in the message. */
private fun problem(e: SQLiteException) =
    if (Regex("Error code: (11|26)\\b").containsMatchIn(e.message.orEmpty())) DatabaseProblem.Damaged(e) else DatabaseProblem.Unavailable(e)

/** Numbered SQL files shared with the Mac. The driver runs one statement at a time, so they are split here. */
fun interface Migrations {
    fun read(version: Int): String?

    object Released : Migrations {
        override fun read(version: Int) =
            javaClass.getResourceAsStream("/%04d.sql".format(version))?.use { it.readBytes().decodeToString() }
    }
}

/**
 * The database file and its copies. Holds the only connection, because SQLite up to 3.51.2 can damage a WAL database
 * used by two. Not safe for threads, [Library] keeps it on one.
 */
class Database(
    private val folder: File, private val driver: SQLiteDriver, private val migrations: Migrations = Migrations.Released,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val file = folder.resolve("pg.db")
    private val wal = folder.resolve("pg.db-wal")

    /** The WAL from before the last opening, kept until that succeeds. SQLite can delete the original of a damaged database. */
    private val keptWal = folder.resolve("pg.db-wal.zachowany")
    private val stampFile = folder.resolve("pg.stamp")
    private val copies = folder.resolve("kopie")
    private var connection: SQLiteConnection? = null
    private val latest = generateSequence(1) { it + 1 }.takeWhile { migrations.read(it) != null }.last()

    val session: Session
        get() = Session(connection ?: throw DatabaseProblem.Damaged())

    val isOpen get() = connection != null

    /** Never replaces a file it cannot open. That takes [setAside] or [restore], chosen by the user. */
    fun open() {
        check(connection == null)
        try {
            reporting {
                copies.mkdirs()
                keepWal()
                val opened = connect(file).also { connection = it }
                if (Session(opened).long("PRAGMA user_version") > 0) {
                    opened.check()
                } else if (stampFile.exists()) {
                    // There was a library here, so an empty file is a lost one and not the first start.
                    throw DatabaseProblem.Damaged()
                }
                migrate(opened)
                stamp()
                keptWal.delete()
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun keepWal() {
        if (wal.length() == 0L || keptWal.exists()) return
        val draft = folder.resolve("${keptWal.name}.new")
        draft.orDelete {
            Files.copy(wal.toPath(), draft.toPath(), REPLACE_EXISTING)
            Files.move(draft.toPath(), keptWal.toPath(), ATOMIC_MOVE)
        }
    }

    /** An unfinished file would take the last space that the progress needs. */
    private fun File.orDelete(write: () -> Unit) = try {
        write()
    } catch (e: Throwable) {
        delete()
        throw e
    }

    private fun <T> reporting(block: () -> T): T = try {
        block()
    } catch (e: DatabaseProblem) {
        throw e
    } catch (e: SQLiteException) {
        throw problem(e)
    } catch (e: IOException) {
        throw DatabaseProblem.Unavailable(e)
    }

    fun close() {
        connection?.close()
        connection = null
    }

    private fun connect(file: File): SQLiteConnection {
        val opened = openFile(file)
        try {
            listOf("locking_mode = EXCLUSIVE", "journal_mode = WAL", "synchronous = FULL", "foreign_keys = ON").forEach { pragma ->
                Session(opened).all("PRAGMA $pragma") { }
            }
            return opened
        } catch (e: SQLiteException) {
            opened.close()
            throw problem(e)
        }
    }

    private fun openFile(file: File) = try {
        driver.open(file.path)
    } catch (e: SQLiteException) {
        throw problem(e)
    }

    private fun SQLiteConnection.check() {
        if (Session(this).one("PRAGMA quick_check(1)") { it.getText(0) } != "ok") throw DatabaseProblem.Damaged()
    }

    // Migrations

    private fun migrate(connection: SQLiteConnection) {
        val session = Session(connection)
        val version = session.long("PRAGMA user_version").toInt()
        if (version > latest) throw DatabaseProblem.Newer()
        if (version == latest) return
        try {
            if (version > 0) copyTo(copies.resolve("przed-migracja-z-$version.db"))
            session.transaction {
                val before = if (version > 0) session.counts() else null
                for (next in version + 1..latest) statements(migrations.read(next)!!).forEach(connection::execSQL)
                check(session.long("PRAGMA user_version") == latest.toLong()) { "A part of the migration did not run" }
                check(session.all("PRAGMA foreign_key_check") { it.getText(0) }.isEmpty()) { "The migration broke references" }
                check(before == null || before == session.counts()) { "The migration lost rows" }
            }
        } catch (e: Exception) {
            throw DatabaseProblem.NotMigrated(e)
        }
    }

    private fun Session.counts() = listOf("edition", "listening", "history").map { long("SELECT count(*) FROM $it") }

    /** Every statement ends with a semicolon at the end of a line, and nothing else does. */
    private fun statements(sql: String): List<String> =
        sql.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n").split(Regex(";[ \t]*(\n|$)")).filter { it.isNotBlank() }

    /** A database that does not match the file beside it is an older copy, so its counters must not be used again. */
    private fun stamp() {
        val saved = session.one("SELECT stamp FROM meta") { it.getText(0) }
        val next = UUID.randomUUID().toString()
        session.transaction {
            if (saved == null) {
                session.run("INSERT INTO meta (installation, stamp) VALUES (?, ?)", UUID.randomUUID().toString(), next)
            } else {
                session.run("UPDATE meta SET stamp = ?", next)
                if (saved != stampFile.takeIf(File::exists)?.readText()) {
                    session.run("UPDATE meta SET installation = ?, handed_over = NULL", UUID.randomUUID().toString())
                    session.run("UPDATE listening SET spent = 0")
                }
            }
        }
        stampFile.writeText(next)
    }

    // Copies

    /** Newest first. */
    fun backups(): List<Backup> = copies.listFiles().orEmpty()
        .mapNotNull { file -> Regex("kopia-(\\d+)\\.db").matchEntire(file.name)?.let { Backup(file, it.groupValues[1].toLong()) } }
        .sortedByDescending { it.atMs }

    fun backUp() = reporting {
        copyTo(copies.resolve("kopia-${now()}.db"))
        rotate()
    }

    private fun rotate() = backups().drop(KEPT_COPIES).forEach { it.file.delete() }

    /** A copy gets its name only after it has been checked, so a failed one never replaces a good one. */
    private fun copyTo(target: File) {
        val draft = target.resolveSibling("${target.name}.new")
        draft.delete()
        draft.orDelete {
            session.run("VACUUM INTO ?", draft.path)
            verify(draft)
            RandomAccessFile(draft, "rw").use { it.fd.sync() }
            Files.move(draft.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    private fun verify(copy: File) = reporting {
        val opened = openFile(copy)
        try {
            opened.check()
            val version = Session(opened).long("PRAGMA user_version")
            if (version > latest) throw DatabaseProblem.Newer()
            if (version < 1) throw DatabaseProblem.Damaged()
        } finally {
            opened.close()
        }
    }

    fun isIntact(backup: Backup) = try {
        verify(backup.file)
        true
    } catch (e: DatabaseProblem) {
        false
    }

    /**
     * The replaced database stays among the copies, a damaged one under its own name. Without a database but with its
     * stamp, which is what an interruption here leaves, [open] reports a damaged library.
     */
    fun restore(backup: Backup) = reporting {
        verify(backup.file)
        val draft = folder.resolve("pg.db.new")
        draft.orDelete {
            Files.copy(backup.file.toPath(), draft.toPath(), REPLACE_EXISTING)
            if (isOpen) {
                copyTo(copies.resolve("kopia-${now()}.db"))
                close()
                // On a full disk closing can leave it behind, and it must not be read into the restored database.
                wal.delete()
            } else {
                moveAside()
            }
            Files.move(draft.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        // Without this even a copy made a moment ago counts as the current state.
        stampFile.delete()
        rotate()
        open()
    }

    /** Together with the WAL file, which holds the last changes. */
    fun setAside() = reporting {
        moveAside()
        stampFile.delete()
        Unit
    }

    private fun moveAside() {
        check(connection == null)
        val target = folder.resolve("uszkodzona-${now()}").apply { mkdirs() }
        listOf(file, wal).filter(File::exists).forEach { Files.move(it.toPath(), target.resolve(it.name).toPath()) }
        if (keptWal.exists()) Files.move(keptWal.toPath(), target.resolve(wal.name).toPath(), REPLACE_EXISTING)
    }

    private companion object {
        const val KEPT_COPIES = 3
    }
}

data class Backup(val file: File, val atMs: Long)
