package pg.audiobook.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
data class RewindCase(
    val name: String,
    val position: Long,
    val interruption: Long?,
    val pause: Long,
    val boundary: Long,
    val expected: Long,
    val expectedInterruption: Long?,
)

@Serializable
data class GlobalCase(val name: String, val durations: List<Long?>, val track: Int, val offset: Long, val global: Long?)

@Serializable
data class ResumeCase(
    val name: String,
    val durations: List<Long?>,
    val track: Int,
    val offset: Long,
    val interruption: Long?,
    val pause: Long,
    val expected: Long?,
    val expectedInterruption: Long?,
    val chapters: List<Long> = emptyList(),
)

@Serializable
data class ChapterCase(val name: String, val chapters: List<Long>, val global: Long, val expected: Int?)

/** [hex] padded with zeros to [size] bytes and repeated. */
@Serializable
data class Mp3Bytes(val hex: String, val size: Int, val repeat: Int)

@Serializable
data class Mp3Seek(val timeMs: Long, val frame: Int, val offset: Int)

@Serializable
data class Mp3Expected(
    val sampleRate: Int,
    val frames: Int,
    val durationMs: Long,
    val declaredFrames: Long?,
    val segments: List<List<Int>>,
    val seeks: List<Mp3Seek>,
)

@Serializable
data class Mp3Case(val name: String, val data: List<Mp3Bytes>, val expected: Mp3Expected?)

@Serializable
data class SkipCase(
    val name: String, val durations: List<Long?>, val track: Int, val offset: Long, val delta: Long, val expected: Long?,
)

class SharedCasesTest {
    private val casesDir = File(System.getProperty("sharedCases"))

    @Test
    fun rewindMatchesSharedCases() {
        val cases = Json.decodeFromString<List<RewindCase>>(casesDir.resolve("rewind.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach {
            assertEquals(
                RewindResult(it.expected, it.expectedInterruption),
                resumeAfterPause(it.position, it.interruption, it.pause, it.boundary),
                it.name,
            )
        }
    }

    @Test
    fun globalPositionMatchesSharedCases() {
        val cases = Json.decodeFromString<List<GlobalCase>>(casesDir.resolve("global-position.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach {
            val position = TrackPosition(it.track, it.offset)
            assertEquals(it.global, globalPosition(it.durations, position), it.name)
            it.global?.let { global -> assertEquals(position, trackPosition(it.durations, global), it.name) }
        }
    }

    @Test
    fun resumeInBookMatchesSharedCases() {
        val cases = Json.decodeFromString<List<ResumeCase>>(casesDir.resolve("resume-in-book.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach {
            assertEquals(
                it.expected?.let { position -> RewindResult(position, it.expectedInterruption) },
                resumeInBook(it.durations, TrackPosition(it.track, it.offset), it.interruption, it.pause, it.chapters),
                it.name,
            )
        }
    }

    @Test
    fun chapterMatchesSharedCases() {
        val cases = Json.decodeFromString<List<ChapterCase>>(casesDir.resolve("chapters.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach { assertEquals(it.expected, chapterAt(it.chapters, it.global), it.name) }
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun mp3IndexMatchesSharedCases() {
        val cases = Json.decodeFromString<List<Mp3Case>>(casesDir.resolve("mp3-index.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach { case ->
            val bytes = ByteArrayOutputStream()
            case.data.forEach { part -> repeat(part.repeat) { bytes.write(part.hex.hexToByteArray().copyOf(part.size)) } }
            val index = indexMp3(ByteBuffer.wrap(bytes.toByteArray()))
            val found = index?.let {
                Mp3Expected(
                    it.sampleRate, it.frames, it.durationMs, it.declaredFrames,
                    it.runs.map { run -> listOf(run.frame, run.offset) },
                    case.expected?.seeks.orEmpty().map { seek ->
                        val point = it.seekPoint(seek.timeMs * 1000)
                        assertEquals(point, it.pointAt(point.offset.toLong()), case.name)
                        Mp3Seek(seek.timeMs, point.frame, point.offset)
                    },
                )
            }
            assertEquals(case.expected, found, case.name)
        }
    }

    @Test
    fun skipMatchesSharedCases() {
        val cases = Json.decodeFromString<List<SkipCase>>(casesDir.resolve("skip.json").readText())
        assertTrue(cases.isNotEmpty())
        cases.forEach {
            assertEquals(it.expected, skipTarget(it.durations, TrackPosition(it.track, it.offset), it.delta), it.name)
        }
    }
}
