package pg.audiobook.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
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
)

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
                resumeInBook(it.durations, TrackPosition(it.track, it.offset), it.interruption, it.pause),
                it.name,
            )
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
