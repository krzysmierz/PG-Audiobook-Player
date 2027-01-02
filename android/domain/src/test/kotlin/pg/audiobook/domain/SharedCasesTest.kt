package pg.audiobook.domain

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class SharedCasesTest {
    @Serializable
    data class RewindCase(
        val name: String, val position: Long, val interruption: Long?, val pause: Long, val boundary: Long, val expected: Long,
        val expectedInterruption: Long?, val rule: RewindRule = RewindRule(),
    )

    @Serializable
    data class GlobalCase(val name: String, val durations: List<Long?>, val track: Int, val offset: Long, val global: Long?)

    @Serializable
    data class ResumeCase(
        val name: String, val durations: List<Long?>, val track: Int, val offset: Long, val interruption: Long?, val pause: Long,
        val expected: Long?, val expectedInterruption: Long?, val chapters: List<Long> = emptyList(),
    )

    @Serializable
    data class ChapterCase(val name: String, val chapters: List<Long>, val global: Long, val expected: Int?)

    @Serializable
    data class ChapterStepCase(
        val name: String, val durations: List<Long?>, val chapters: List<TrackPosition>, val place: TrackPosition,
        val previous: TrackPosition, val next: TrackPosition?,
    )

    @Serializable
    data class SkipCase(
        val name: String, val durations: List<Long?>, val track: Int, val offset: Long, val delta: Long, val expected: TrackPosition?,
    )

    /** [hex] padded with zeros to [size] bytes and repeated. */
    @Serializable
    data class Mp3Bytes(val hex: String, val size: Int, val repeat: Int)

    @Serializable
    data class Mp3Seek(val timeMs: Long, val frame: Int, val offset: Int)

    @Serializable
    data class Mp3Expected(
        val sampleRate: Int, val frames: Int, val durationMs: Long, val declaredFrames: Long?, val segments: List<List<Int>>,
        val seeks: List<Mp3Seek>,
    )

    @Serializable
    data class Mp3Case(val name: String, val data: List<Mp3Bytes>, val expected: Mp3Expected?)

    @Serializable
    data class RevisionCase(val name: String, val a: Revision, val b: Revision, val order: String, val joined: Revision)

    @Serializable
    data class CopyCase(val name: String, val hashes: List<String?>, val uid: String?, val fingerprint: String?)

    /** One of the fields is set. */
    @Serializable
    data class Step(
        val listen: TrackPosition? = null, val jump: TrackPosition? = null, val resume: TrackPosition? = null, val accept: Boolean = false,
    )

    @Serializable
    data class ProgressCase(
        val name: String, val durations: List<Long?>, val furthest: TrackPosition, val start: TrackPosition, val steps: List<Step>,
        val expected: TrackPosition, val needsConfirmation: Boolean,
    )

    @Serializable
    enum class Operation {
        @SerialName("move") MOVE,
        @SerialName("rate") RATE,
        @SerialName("startCycle") START_CYCLE,
        @SerialName("finish") FINISH,
        @SerialName("unfinish") UNFINISH,
        @SerialName("adopt") ADOPT,
        @SerialName("set") SET,
        @SerialName("keep") KEEP,
        @SerialName("undo") UNDO,
        @SerialName("propose") PROPOSE,
    }

    @Serializable
    data class OperationCase(
        val name: String, val operation: Operation, val by: String, val nowMs: Long, val record: Listening, val expected: Listening,
        val place: TrackPosition? = null, val furthest: TrackPosition? = null, val ratePercent: Int? = null, val cycle: String? = null,
        val state: BookState = BookState(), val joint: Boolean = false, val entry: HistoryEntry? = null, val finishedAtMs: Long? = null, val cycleFurthest: TrackPosition? = null,
        /** What is known here about the cycle of [state]. */
        val past: PastCycle? = null,
        val winner: Side = Side.MAC, val proposed: Proposed? = null, val remembered: List<HistoryEntry> = emptyList(),
    )

    @Serializable
    data class Proposed(val cycle: String, val revision: Revision, val place: TrackPosition, val furthest: TrackPosition, val finishedAtMs: Long? = null)

    @Serializable
    data class ConflictCase(val name: String, val mac: BookState, val phone: BookState, val expected: String)

    @Serializable
    data class SyncSetCase(
        val name: String, val copy: String, val question: Boolean, val playing: Boolean, val grant: String, val basisIsCurrent: Boolean, val refusal: SyncRefusal?,
    )

    @Serializable
    data class RecordCase(
        val name: String, val mine: Revision?, val theirs: Revision, val by: String, val mineDeleted: Boolean = false, val theirsDeleted: Boolean = false,
        val expected: String, val revision: Revision,
    )

    @Serializable
    data class TrackOrderCase(
        val name: String, val mine: String, val mineRevision: Revision, val theirs: String, val theirsRevision: Revision, val by: String,
        val expected: String, val revision: Revision,
    )

    @Serializable
    data class RemovalCase(val name: String, val hasCopy: Boolean, val revision: Revision, val removal: Revision, val removes: Boolean)

    @Serializable
    data class OrderCase(val name: String, val sorted: List<String>)

    @Serializable
    data class GroupingCase(
        val name: String, val files: List<ScannedFile>, val rules: Map<String, SplitRule> = emptyMap(), val wholeSource: Boolean = false,
        val books: List<FoundBook>, val undecided: List<UndecidedFiles>,
    )

    @Serializable
    data class MetadataCase(val name: String, val book: String, val files: List<ScannedFile>, val expected: BookDescription)

    @Serializable
    data class FileWithChapters(val path: String, val tags: Tags = Tags(), val chapters: List<FileChapter>)

    @Serializable
    data class ExpectedChapter(val title: String, val place: TrackPosition)

    @Serializable
    data class FileChaptersCase(val name: String, val files: List<FileWithChapters>, val expected: List<ExpectedChapter>)

    private val json = Json { ignoreUnknownKeys = true }

    private inline fun <reified T> cases(file: String): List<T> =
        json.decodeFromString<List<T>>(File(System.getProperty("sharedCases"), file).readText()).also { assertTrue(it.isNotEmpty()) }

    @Test
    fun rewind() = cases<RewindCase>("rewind.json").forEach {
        val expected = RewindResult(it.expected, it.expectedInterruption)
        assertEquals(expected, resumeAfterPause(it.position, it.interruption, it.pause, it.boundary, it.rule), it.name)
    }

    @Test
    fun `global position`() = cases<GlobalCase>("global-position.json").forEach {
        val position = TrackPosition(it.track, it.offset)
        assertEquals(it.global, globalPosition(it.durations, position), it.name)
        it.global?.let { global -> assertEquals(position, trackPosition(it.durations, global), it.name) }
    }

    @Test
    fun `resume in a book`() = cases<ResumeCase>("resume-in-book.json").forEach {
        assertEquals(
            it.expected?.let { position -> RewindResult(position, it.expectedInterruption) },
            resumeInBook(it.durations, TrackPosition(it.track, it.offset), it.interruption, it.pause, it.chapters), it.name,
        )
    }

    @Test
    fun chapters() = cases<ChapterCase>("chapters.json").forEach { assertEquals(it.expected, chapterAt(it.chapters, it.global), it.name) }

    @Test
    fun `steps between chapters`() = cases<ChapterStepCase>("chapter-steps.json").forEach {
        assertEquals(it.previous, previousChapter(it.chapters, it.place, it.durations), it.name)
        assertEquals(it.next, nextChapter(it.chapters, it.place), it.name)
    }

    @Test
    fun skip() = cases<SkipCase>("skip.json").forEach {
        assertEquals(it.expected, skipTarget(it.durations, TrackPosition(it.track, it.offset), it.delta), it.name)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `mp3 index`() = cases<Mp3Case>("mp3-index.json").forEach { case ->
        val bytes = ByteArrayOutputStream()
        case.data.forEach { part -> repeat(part.repeat) { bytes.write(part.hex.hexToByteArray().copyOf(part.size)) } }
        val found = indexMp3(ByteBuffer.wrap(bytes.toByteArray()))?.let {
            Mp3Expected(
                it.sampleRate, it.frames, it.durationMs, it.declaredFrames, it.runs.map { run -> listOf(run.frame, run.offset) },
                case.expected?.seeks.orEmpty().map { seek ->
                    val point = it.seekPoint(seek.timeMs * 1000)
                    assertEquals(point, it.pointAt(point.offset.toLong()), case.name)
                    Mp3Seek(seek.timeMs, point.frame, point.offset)
                },
            )
        }
        assertEquals(case.expected, found, case.name)
    }

    @Test
    fun revisions() = cases<RevisionCase>("revisions.json").forEach {
        assertEquals(it.order, it.a.comparedTo(it.b).name.lowercase(), it.name)
        assertEquals(it.joined, it.a.joinedWith(it.b), it.name)
    }

    @Test
    fun `identity of copies and editions`() = cases<CopyCase>("copies.json").forEach {
        assertEquals(it.fingerprint, copyFingerprint(it.hashes), it.name)
        assertEquals(it.uid, editionUid(it.hashes), it.name)
    }

    @Test
    fun progress() = cases<ProgressCase>("progress.json").forEach {
        var place = it.start
        val progress = it.steps.fold(Progress.restored(it.furthest, it.start, it.durations)) { progress, step ->
            place = step.listen ?: step.jump ?: step.resume ?: place
            when {
                step.listen != null -> progress.listen(place, it.durations)
                step.jump != null -> progress.jump(place, it.durations)
                step.resume != null -> progress.resume(place)
                else -> progress.accept(place)
            }
        }
        assertEquals(it.expected to it.needsConfirmation, progress.furthest to progress.needsConfirmation, it.name)
    }

    @Test
    fun `book operations`() = cases<OperationCase>("book-operations.json").forEach {
        val remembered = when (it.operation) {
            Operation.ADOPT -> if (it.joint) it.record.losingTo(it.state, it.nowMs) else emptyList()
            Operation.SET -> it.record.losingTo(it.state, it.nowMs)
            Operation.UNDO -> listOf(it.record.toHistory(it.nowMs))
            else -> emptyList()
        }
        assertEquals(it.remembered, remembered, it.name)
        val record = when (it.operation) {
            Operation.MOVE -> it.record.move(assertNotNull(it.place), assertNotNull(it.furthest), null, it.nowMs, it.by)
            Operation.RATE -> it.record.withRate(assertNotNull(it.ratePercent), it.by)
            Operation.START_CYCLE -> it.record.startCycle(assertNotNull(it.cycle), it.by, it.nowMs)
            Operation.FINISH -> it.record.finish(it.by, it.nowMs)
            Operation.UNFINISH -> it.record.unfinish(it.by)
            Operation.ADOPT -> it.record.adopt(it.state, it.past, it.by, it.nowMs)
            Operation.SET -> it.record.set(it.state, it.past, it.by, it.nowMs)
            Operation.KEEP -> it.record.keepPlace(it.state, it.by)
            Operation.UNDO -> it.record.undo(assertNotNull(it.entry), it.finishedAtMs, it.cycleFurthest, it.by, it.nowMs)
            Operation.PROPOSE -> {
                val mac = SyncedBook("", null, emptyList(), emptyList(), hasCopy = true, it.record).toState(it.nowMs)
                val (next, proposal) = it.record.propose(it.winner, it.state, mac, it.by)
                val found = proposal.state.run { Proposed(cycle, revision, place, furthest, finishedAtMs) }
                assertEquals(it.proposed, found, it.name)
                next
            }
        }
        assertEquals(it.expected, record, it.name)
    }

    @Test
    fun `natural order`() = cases<OrderCase>("natural-order.json").forEach {
        assertEquals(it.sorted, it.sorted.reversed().sortedWith(naturalOrder), it.name)
    }

    @Test
    fun grouping() = cases<GroupingCase>("grouping.json").forEach {
        assertEquals(Grouping(it.books, it.undecided), groupFiles(it.files.reversed(), it.rules, it.wholeSource), it.name)
        assertEquals(it.undecided, undecidedFolders(it.undecided.flatMap { set -> set.files }), it.name)
    }

    @Test
    fun metadata() = cases<MetadataCase>("metadata.json").forEach {
        assertEquals(it.expected, describeBook(it.book, it.files.map { file -> file.tags }), it.name)
    }

    @Test
    fun `chapters of files`() = cases<FileChaptersCase>("file-chapters.json").forEach {
        val found = chaptersOf(it.files.map { file -> ChapterSource(file.path, file.tags, file.chapters) }) { number -> "Rozdział $number" }
        assertEquals(it.expected, found.map { chapter -> ExpectedChapter(chapter.title, chapter.place) }, it.name)
    }

    @Test
    fun conflicts() = cases<ConflictCase>("conflicts.json").forEach { assertEquals(it.expected, judge(it.mac, it.phone).name.lowercase(), it.name) }

    @Test
    fun `sync refusals`() = cases<SyncSetCase>("sync-set.json").forEach {
        val found = syncRefusal(CopyMatch.valueOf(it.copy.uppercase()), it.question, it.playing, GrantCheck.valueOf(it.grant.uppercase()), it.basisIsCurrent)
        assertEquals(it.refusal, found, it.name)
    }

    @Test
    fun `shared records`() = cases<RecordCase>("records.json").forEach {
        val found = settleRecord(it.mine, it.theirs, Side.valueOf(it.by.uppercase()), it.by, it.mineDeleted, it.theirsDeleted)
        assertEquals(it.expected to it.revision, found.change.name.lowercase() to found.revision, it.name)
    }

    @Test
    fun `order of files`() = cases<TrackOrderCase>("track-order.json").forEach {
        fun hashes(text: String) = text.map(Char::toString)
        val found = settleOrder(hashes(it.mine), it.mineRevision, hashes(it.theirs), it.theirsRevision, Side.valueOf(it.by.uppercase()), it.by)
        val order = if (found?.change == RecordChange.TAKE) it.theirs else it.mine
        assertEquals(it.expected to it.revision, order to (found?.revision ?: it.mineRevision), it.name)
    }

    @Test
    fun removals() = cases<RemovalCase>("removals.json").forEach { assertEquals(it.removes, removes(it.removal, it.revision, it.hasCopy), it.name) }
}
