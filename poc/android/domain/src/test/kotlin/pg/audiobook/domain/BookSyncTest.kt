package pg.audiobook.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BookSyncTest {
    @Serializable
    data class RevisionCase(val name: String, val a: Revision, val b: Revision, val order: String, val joined: Revision)

    @Serializable
    data class CopyCase(val name: String, val hashes: List<String?>, val expected: String?)

    @Serializable
    data class FurthestCase(
        val name: String, val durations: List<Long?>, val furthest: TrackPosition, val anchor: TrackPosition,
        val position: TrackPosition, val expected: TrackPosition,
    )

    @Serializable
    data class Device(val cycle: String, val place: TrackPosition, val furthest: TrackPosition, val playing: Boolean) {
        val state get() = BookState(cycle = cycle, place = place, furthest = furthest, playing = playing)
    }

    @Serializable
    data class ConflictCase(val name: String, val mac: Device, val phone: Device, val expected: String)

    @Serializable
    data class SyncSetCase(
        val name: String, val copy: String, val question: Boolean, val playing: Boolean, val grant: String,
        val basisIsCurrent: Boolean, val refusal: SyncRefusal?, val recognizing: Boolean = false,
    )

    @Serializable
    enum class Operation {
        @SerialName("move") MOVE,
        @SerialName("adopt") ADOPT,
        @SerialName("set") SET,
        @SerialName("keep") KEEP,
        @SerialName("undo") UNDO,
        @SerialName("reopen") REOPEN,
        @SerialName("transfer") TRANSFER,
    }

    @Serializable
    data class OperationCase(
        val name: String, val operation: Operation, val by: String, val record: BookRecord, val expected: BookRecord,
        val place: TrackPosition? = null, val furthest: TrackPosition? = null, val state: BookState? = null,
        val joint: Boolean = false, val draft: BookRecord? = null, val hasChosenPlace: Boolean = false,
        val hasChosenRate: Boolean = false, val nowMs: Long, val durations: List<Long?>,
    )

    private inline fun <reified T> cases(file: String): List<T> =
        Json.decodeFromString<List<T>>(File(System.getProperty("sharedCases"), file).readText()).also { assertTrue(it.isNotEmpty()) }

    @Test
    fun `revisions match shared cases`() = cases<RevisionCase>("revisions.json").forEach {
        assertEquals(it.order, it.a.comparedTo(it.b).name.lowercase(), it.name)
        assertEquals(it.joined, it.a.joinedWith(it.b), it.name)
    }

    @Test
    fun `copies match shared cases`() =
        cases<CopyCase>("copies.json").forEach { assertEquals(it.expected, copyFingerprint(it.hashes), it.name) }

    @Test
    fun `furthest progress matches shared cases`() = cases<FurthestCase>("furthest.json").forEach {
        assertEquals(it.expected, furthestProgress(it.furthest, it.anchor, it.position, it.durations), it.name)
    }

    @Test
    fun `conflicts match shared cases`() = cases<ConflictCase>("conflicts.json").forEach {
        assertEquals(it.expected, judge(it.mac.state, it.phone.state).name.lowercase(), it.name)
    }

    @Test
    fun `sync refusal matches shared cases`() = cases<SyncSetCase>("sync-set.json").forEach {
        val refusal = syncRefusal(
            it.recognizing, CopyMatch.valueOf(it.copy.uppercase()), it.question, it.playing,
            GrantCheck.valueOf(it.grant.uppercase()), it.basisIsCurrent,
        )
        assertEquals(it.refusal, refusal, it.name)
    }

    @Test
    fun `book operations match shared cases`() = cases<OperationCase>("book-operations.json").forEach {
        val record = when (it.operation) {
            Operation.MOVE -> it.record.move(assertNotNull(it.place), assertNotNull(it.furthest), null, it.nowMs, it.by)
            Operation.ADOPT -> it.record.adopt(assertNotNull(it.state), it.by, it.nowMs, it.durations, it.joint)
            Operation.SET -> it.record.set(assertNotNull(it.state), it.by, it.nowMs)
            Operation.TRANSFER -> it.record.transferred(assertNotNull(it.state), it.by, it.nowMs, it.durations)
            Operation.KEEP -> it.record.keepPlace(assertNotNull(it.state), it.by)
            Operation.UNDO -> it.record.undo(it.by, it.nowMs)
            Operation.REOPEN -> it.record.reopened(
                assertNotNull(it.draft), it.hasChosenPlace, it.hasChosenRate, it.by, it.nowMs, it.durations,
            )
        }
        assertEquals(it.expected, record, it.name)
    }
}
