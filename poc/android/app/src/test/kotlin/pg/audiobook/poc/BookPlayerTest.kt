package pg.audiobook.poc

import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.TestExoPlayerBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pg.audiobook.domain.globalPosition

/** Three silent WAV files of 2 s, 3 s and 4 s. The clock advances as fast as the player asks. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BookPlayerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val stateFile by lazy { folder.root.resolve("state.json") }
    private val tracks by lazy { listOf(2, 3, 4).map(::silence) }
    private val players = mutableListOf<BookPlayer>()

    @AfterTest
    fun release() = players.forEach { it.release() }

    @Test
    fun `reached interruption does not move the rewind boundary`() {
        val player = restore(state(track = 1, offsetMs = 1_500, interruptionMs = 1_500, pausedAgoMs = 300_000))
        player.play()
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(0, player.currentPosition)
    }

    @Test
    fun `skip stops at the end of the book and play starts it over`() {
        val player = restore(state(track = 2, offsetMs = 1_000))
        player.seekForward()
        assertEquals(2, player.currentMediaItemIndex)
        assertTrue(player.currentPosition in 3_999L..4_000L)

        player.play()
        assertEquals(0, player.currentMediaItemIndex)
    }

    @Test
    fun `play near the end follows the opened file instead of the imported duration`() {
        val player = restore(state(track = 2, offsetMs = 3_910, lastDurationMs = 3_900))
        assertEquals(4_000, player.duration)
        Util.handlePlayButtonAction(player)
        player.pause()
        assertEquals(2, saved().track)
        assertTrue(saved().offsetMs >= 3_910)
    }

    @Test
    fun `play requested before the last file opens keeps the saved position`() {
        val player = restoreWithoutWaiting(state(track = 2, offsetMs = 3_910, lastDurationMs = 3_900))
        Util.handlePlayButtonAction(player)
        assertEquals(C.TIME_UNSET, player.duration)
        runUntil { player.isPlaying }
        player.pause()
        assertEquals(2, saved().track)
        assertTrue(saved().offsetMs >= 3_910)
    }

    @Test
    fun `play requested at the end before the last file opens starts the book over`() {
        listOf(4_000L to 300_000L, 4_100L to 300_000L, 4_100L to 0L).forEach { (imported, pause) ->
            val player = restoreWithoutWaiting(
                state(track = 2, offsetMs = 4_000, lastDurationMs = imported, pausedAgoMs = pause),
            )
            Util.handlePlayButtonAction(player)
            assertEquals(C.TIME_UNSET, player.duration)
            runUntil { player.isPlaying }
            assertEquals(0, player.currentMediaItemIndex)
            player.pause()
        }
    }

    @Test
    fun `rewind while opening keeps the interruption until a manual seek`() {
        val player = restoreWithoutWaiting(
            state(track = 2, offsetMs = 3_910, lastDurationMs = 3_900, pausedAgoMs = 300_000),
        )
        Util.handlePlayButtonAction(player)
        runUntil { player.isPlaying }
        player.pause()
        assertEquals(2, player.currentMediaItemIndex)
        assertTrue(player.currentPosition < 500)
        assertEquals(8_910L, saved().interruptionMs)
        player.seekTo(2, 1_000)
        assertNull(saved().interruptionMs)
    }

    @Test
    fun `pause before the last file opens cancels the postponed resume`() {
        val player = restoreWithoutWaiting(state(track = 2, offsetMs = 4_000, pausedAgoMs = 300_000))
        Util.handlePlayButtonAction(player)
        player.pause()
        runUntil { player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED }
        assertFalse(player.playWhenReady)
        assertEquals(2, player.currentMediaItemIndex)
    }

    @Test
    fun `skip reaches the real end and play starts over for any imported duration`() {
        listOf(3_900L, 4_100L, null).forEach { lastDurationMs ->
            val player = restore(state(track = 2, offsetMs = 1_000, lastDurationMs = lastDurationMs))
            player.seekForward()
            assertTrue(player.currentPosition in 3_999L..4_000L, "$lastDurationMs: ${player.currentPosition}")

            Util.handlePlayButtonAction(player)
            assertEquals(0, player.currentMediaItemIndex, "$lastDurationMs")
        }
    }

    @Test
    fun `speed changed while paused is saved`() {
        restore(state()).setPlaybackSpeed(1.5f)
        assertEquals(1.5f, saved().rate)
    }

    @Test
    fun `seek after the end stays paused`() {
        val player = playToEnd()
        assertFalse(player.playWhenReady)
        player.seekBack()
        runUntil { player.playbackState == Player.STATE_READY }
        assertFalse(player.playWhenReady)
    }

    @Test
    fun `play from the media session after the end starts the book over`() {
        val player = playToEnd()
        Util.handlePlayButtonAction(player)
        assertTrue(player.playWhenReady)
        assertEquals(0, player.currentMediaItemIndex)
    }

    @Test
    fun `speed changed while playing is saved at once and shortens the save interval`() {
        val player = restore(state())
        player.play()
        runUntil { player.isPlaying }
        player.setPlaybackSpeed(3f)
        assertEquals(3f, saved().rate)

        stateFile.delete()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_700))
        assertTrue(stateFile.exists())
    }

    @Test
    fun `released player stops saving`() {
        val player = restore(state())
        player.play()
        runUntil { player.isPlaying }
        player.release()
        players.clear()
        stateFile.delete()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertFalse(stateFile.exists())
    }

    @Test
    fun `replacing the book does not start it`() {
        val player = restore(state())
        player.play()
        runUntil { player.isPlaying }
        player.setMediaItems(tracks.takeLast(1).map { it.toMediaItem() })
        player.prepare()
        assertFalse(player.playWhenReady)
        assertEquals(tracks.takeLast(1), saved().tracks)
    }

    @Test
    fun `playback error stops playback and stays visible`() {
        // Deleted before the player opens the book, because it buffers the next file ahead.
        File(Uri.parse(tracks[1].uri).path!!).delete()
        val player = restore(state())
        player.play()
        runUntil { player.playerError != null }
        assertFalse(player.playWhenReady)
        assertEquals(1, player.currentMediaItemIndex)
    }

    @Test
    fun `unreadable state is reported and preserved`() {
        val badIndex = Json.encodeToString(state(track = 7))
        listOf("{broken", badIndex).forEach { contents ->
            folder.root.listFiles()!!.forEach { it.delete() }
            stateFile.writeText(contents)
            val player = player()
            assertEquals(StorageProblem.UNREADABLE, player.storageProblem)
            assertEquals(0, player.mediaItemCount)

            player.setMediaItems(tracks.map { it.toMediaItem() })
            assertNull(player.storageProblem)
            assertEquals(tracks, saved().tracks)
            val preserved = folder.root.listFiles()!!.single { "uszkodzony" in it.name }
            assertEquals(contents, preserved.readText())
        }
    }

    @Test
    fun `mp3 time follows the frames through missing, false and damaged data`() {
        val low = mp3Frame(bitrateIndex = 5, size = 208)
        val high = mp3Frame(bitrateIndex = 9, size = 417)
        folder.newFile("1 without header.mp3").writeBytes(repeated(low, 78) + repeated(high, 78))
        // The table promises 1000 frames, the file holds 100.
        folder.newFile("2 cut.mp3").writeBytes(xingFrame(frames = 1_000) + repeated(low, 100))
        folder.newFile("3 damaged.mp3").writeBytes(repeated(high, 50) + ByteArray(300) + repeated(low, 50))
        val tracks = runBlocking { readFolder(RuntimeEnvironment.getApplication(), folder.root) }
        assertEquals(listOf<Long?>(4_075, 2_612, 2_612), tracks.map { it.durationMs })

        val player = player()
        player.setMediaItems(tracks.map { it.toMediaItem() })
        player.prepare()
        player.play()
        runUntil { player.currentMediaItemIndex == 1 }
        assertEquals(2_612, awaitDuration(player))
        player.seekTo(2, 2_000)
        assertEquals(2_612, awaitDuration(player))
        assertEquals(8_687, globalPosition(player.trackDurationsMs, player.trackPosition))
        player.play()
        runUntil { player.playbackState == Player.STATE_ENDED || player.playerError != null }
        assertNull(player.playerError)
    }

    private fun awaitDuration(player: BookPlayer): Long {
        runUntil { player.playbackState == Player.STATE_READY && player.duration != C.TIME_UNSET }
        return player.duration
    }

    /** Mono MPEG-1 Layer III at 44.1 kHz. */
    private fun mp3Frame(bitrateIndex: Int, size: Int) =
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), (bitrateIndex shl 4).toByte(), 0xC0.toByte()).copyOf(size)

    private fun xingFrame(frames: Int) = mp3Frame(bitrateIndex = 5, size = 208).also {
        ByteBuffer.wrap(it, 21, 12).put("Xing".toByteArray()).putInt(1).putInt(frames)
    }

    private fun repeated(frame: ByteArray, count: Int) = ByteArray(frame.size * count) { frame[it % frame.size] }

    private fun state(
        track: Int = 0, offsetMs: Long = 0, interruptionMs: Long? = null, pausedAgoMs: Long = 0,
        lastDurationMs: Long? = 4_000,
    ) = SavedState(
        tracks.dropLast(1) + tracks.last().copy(durationMs = lastDurationMs),
        track, offsetMs, 1f, interruptionMs, System.currentTimeMillis() - pausedAgoMs,
    )

    private fun restore(state: SavedState): BookPlayer =
        restoreWithoutWaiting(state).also { player -> runUntil { player.playbackState == Player.STATE_READY } }

    private fun restoreWithoutWaiting(state: SavedState): BookPlayer {
        stateFile.writeText(Json.encodeToString(state))
        return player()
    }

    private fun playToEnd(): BookPlayer {
        val player = restore(state(track = 2, offsetMs = 3_900))
        player.play()
        runUntil { player.playbackState == Player.STATE_ENDED }
        return player
    }

    private fun player(): BookPlayer {
        val exo: ExoPlayer = TestExoPlayerBuilder(RuntimeEnvironment.getApplication())
            .setMediaSourceFactory(mediaSourceFactory(RuntimeEnvironment.getApplication()))
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(15_000)
            .build()
        return BookPlayer(exo, StateStore(stateFile)).also { players += it }
    }

    private fun saved() = assertNotNull(StateStore(stateFile).load())

    private fun runUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not met" }
            shadowOf(Looper.getMainLooper()).runOneTask()
        }
    }

    private fun silence(seconds: Int): SavedTrack {
        val dataSize = 8_000 * 2 * seconds
        val file = folder.newFile("$seconds.wav")
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataSize)
        file.writeBytes(header.array() + ByteArray(dataSize))
        return SavedTrack(Uri.fromFile(file).toString(), file.name, seconds * 1_000L)
    }
}
