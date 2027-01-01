package pg.audiobook.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL

/** Statements of one task on the only connection. */
class Session(private val connection: SQLiteConnection) {
    fun run(sql: String, vararg values: Any?) = connection.prepare(sql).use {
        it.bind(values)
        it.step()
        Unit
    }

    fun <T> all(sql: String, vararg values: Any?, read: (SQLiteStatement) -> T): List<T> = connection.prepare(sql).use {
        it.bind(values)
        buildList { while (it.step()) add(read(it)) }
    }

    fun <T : Any> one(sql: String, vararg values: Any?, read: (SQLiteStatement) -> T?): T? = connection.prepare(sql).use {
        it.bind(values)
        if (it.step()) read(it) else null
    }

    fun long(sql: String, vararg values: Any?): Long = one(sql, *values) { it.getLong(0) }!!

    fun insert(sql: String, vararg values: Any?): Long {
        run(sql, *values)
        return long("SELECT last_insert_rowid()")
    }

    /** Runs [block] completely or not at all. */
    fun <T> transaction(block: () -> T): T {
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            return block().also { connection.execSQL("COMMIT") }
        } catch (e: Throwable) {
            // A failed COMMIT, for example on a full disk, can already have rolled back.
            if (connection.inTransaction()) connection.execSQL("ROLLBACK")
            throw e
        }
    }

    /** The number of a change in the shared data, which the other device uses to ask for newer ones. */
    fun nextSeq(): Long {
        run("UPDATE meta SET seq = seq + 1")
        return long("SELECT seq FROM meta")
    }

    private fun SQLiteStatement.bind(values: Array<out Any?>) = values.forEachIndexed { index, value ->
        when (value) {
            null -> bindNull(index + 1)
            is Long -> bindLong(index + 1, value)
            is Int -> bindLong(index + 1, value.toLong())
            is Boolean -> bindLong(index + 1, if (value) 1 else 0)
            is String -> bindText(index + 1, value)
            is ByteArray -> bindBlob(index + 1, value)
            else -> error("Unsupported value ${value::class}")
        }
    }
}

fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)
fun SQLiteStatement.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)
