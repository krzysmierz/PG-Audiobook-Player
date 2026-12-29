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
import kotlin.test.assertNotEquals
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
import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.BookState
import pg.audiobook.domain.FIRST_CYCLE
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Revision
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.TrackPosition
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

    @Test
    fun `adopted place moves the player without sound and survives a restart`() {
        val player = recognized(restore(state(offsetMs = 1_000)))
        val book = assertNotNull(player.openBook)
        val target = TrackPosition(2, 1_500)
        val revision = Revision(player.openRecord!!.revision.counters + ("mac" to 1))
        assertTrue(player.commit { it.with(book, it.books.getValue(book).adopt(remote(target, revision), "phone", 0, emptyList())) })
        assertEquals(target, player.trackPosition)
        assertFalse(player.playWhenReady)
        runUntil { player.playbackState == Player.STATE_READY }
        assertEquals(target, player.trackPosition)
        assertEquals(revision, saved().record?.revision)

        val second = recognized(player())
        assertEquals(target, second.trackPosition)
        assertEquals(book, second.openBook)
        assertEquals(player.library.installation, second.library.installation)
    }

    @Test
    fun `refused save moves nothing`() {
        val player = recognized(restore(state(offsetMs = 1_000)))
        val book = assertNotNull(player.openBook)
        val before = player.library
        stateFile.delete()
        stateFile.mkdir()
        stateFile.resolve("x").writeText("")
        assertFalse(player.commit { it.with(book, it.books.getValue(book).set(remote(TrackPosition(1, 0), Revision()), "phone", 0)) })
        assertEquals(TrackPosition(0, 1_000), player.trackPosition)
        assertEquals(before, player.library)
        assertEquals(StorageProblem.NOT_SAVED, player.storageProblem)
    }

    @Test
    fun `reopened book returns to its place and another book keeps its own`() {
        val player = recognized(restore(state(track = 2, offsetMs = 500)))
        player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
        player.prepare()
        recognized(player)
        assertEquals(TrackPosition.START, player.trackPosition)
        player.setMediaItems(tracks.map { it.toMediaItem() })
        player.prepare()
        recognized(player)
        assertEquals(TrackPosition(2, 500), player.trackPosition)
    }

    @Test
    fun `only a seek replaces the saved place of a reopened book`() {
        listOf(false, true).forEach { seeks ->
            val player = recognized(restore(state(track = 2, offsetMs = 500)))
            player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
            player.prepare()
            recognized(player)
            player.setMediaItems(tracks.map { it.toMediaItem() })
            player.prepare()
            if (seeks) player.seekTo(0, 700)
            player.play()
            assertNull(player.openBook)
            recognized(player)
            assertTrue(player.isActive)
            assertEquals(if (seeks) 0 else 2, player.currentMediaItemIndex)
            assertEquals(if (seeks) 0 else 2, saved().record?.place?.track)
            player.pause()
        }
    }

    @Test
    fun `place chosen before recognition survives a restart`() {
        val player = recognized(restore(state(track = 0, offsetMs = 500)))
        player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
        recognized(player)
        player.setMediaItems(tracks.map { it.toMediaItem() })
        player.seekTo(2, 1_000)
        assertNull(player.openBook)
        player.release()
        players.remove(player)
        assertEquals(TrackPosition(2, 1_000), recognized(player()).trackPosition)
    }

    @Test
    fun `choices before recognition survive opening another book`() {
        val player = recognized(restore(state(track = 2, offsetMs = 500)))
        val book = player.openBook!!
        player.setMediaItems(tracks.map { it.toMediaItem() })
        player.seekTo(1, 1_500)
        player.setPlaybackSpeed(1.5f)
        assertNull(player.openBook)
        player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
        player.setPlaybackSpeed(1f)
        recognized(player)
        val left = player.library.books.getValue(book)
        assertEquals(TrackPosition(1, 1_500) to 150, left.place to left.ratePercent)
        assertEquals(TrackPosition.START, player.trackPosition)
        player.setMediaItems(tracks.map { it.toMediaItem() })
        recognized(player)
        assertEquals(TrackPosition(1, 1_500), player.trackPosition)
        assertEquals(1.5f, player.playbackParameters.speed)
    }

    @Test
    fun `missing file still belongs to the same copy`() = assertEquals(1_200, placeAfterLosingAFile(changesAnother = false))

    @Test
    fun `changed file without a date makes another copy also when one is missing`() =
        assertEquals(500, placeAfterLosingAFile(changesAnother = true))

    /** The place saved for the old copy after choosing 1.2 s in its files and opening another book. */
    private fun placeAfterLosingAFile(changesAnother: Boolean): Long {
        file(0).setLastModified(0)
        val book = closed(recognized(restore(state(offsetMs = 500)))).openBook!!
        file(2).delete()
        if (changesAnother) {
            file(0).writeBytes(file(0).readBytes().also { it[100] = 1 })
            file(0).setLastModified(0)
        }
        val player = player()
        player.seekTo(0, 1_200)
        player.setMediaItems(tracks.subList(1, 2).map { it.toMediaItem() })
        return recognized(player).library.books.getValue(book).place.offsetMs
    }

    @Test
    fun `files replaced with another known copy keep its own place and progress`() {
        val player = recognized(restore(state(offsetMs = 300).copy(tracks = tracks.take(1))))
        val book = player.openBook
        player.setMediaItems(tracks.subList(1, 2).map { it.toMediaItem() })
        player.prepare()
        recognized(player).play()
        runUntil { player.currentPosition > 1_000 }
        player.pause()
        closed(player)
        file(1).writeBytes(file(0).readBytes())

        val replaced = recognized(player())
        assertEquals(book, replaced.openBook)
        assertEquals(TrackPosition(0, 300), replaced.trackPosition)
        replaced.seekTo(0, 700)
        assertEquals(TrackPosition(0, 300), replaced.openRecord?.furthest)
    }

    private fun file(track: Int) = File(Uri.parse(tracks[track].uri).path!!)

    private fun closed(player: BookPlayer) = player.also {
        it.release()
        players.remove(it)
    }

    @Test
    fun `start is reported again when the sound begins`() {
        val player = recognized(restore(state()))
        val soundAtStart = mutableListOf<Boolean>()
        player.onChange = { if (it == PlayerChange.STARTED) soundAtStart += player.isPlaying }
        player.seekTo(2, 0)
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        player.play()
        runUntil { player.currentPosition > 100 }
        assertEquals(listOf(false, true), soundAtStart)
    }

    @Test
    fun `place outside the opened files is ignored`() {
        val player = recognized(restore(state()))
        val book = player.openBook!!
        player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
        recognized(player)
        assertTrue(player.commit { it.with(book, BookRecord(0, TrackPosition(50, 0))) })
        player.setMediaItems(tracks.map { it.toMediaItem() })
        recognized(player)
        assertEquals(book, player.openBook)
        assertEquals(TrackPosition.START, player.trackPosition)
        assertEquals(TrackPosition.START, saved().record?.place)
    }

    @Test
    fun `speed from before synchronization gets a revision`() {
        val player = recognized(restore(state().copy(rate = 1.5f)))
        assertEquals(150, player.openRecord?.ratePercent)
        assertEquals(Revision(mapOf(player.library.installation to 1)), player.openRecord?.rateRevision)
    }

    @Test
    fun `playing after the end starts a new cycle that can be undone`() {
        val player = recognized(playToEnd())
        val changes = mutableListOf<PlayerChange>()
        player.onChange = { changes += it }
        runUntil { PlayerChange.PAUSED in changes }
        changes.clear()
        Util.handlePlayButtonAction(player)
        runUntil { PlayerChange.STARTED in changes }
        player.pause()
        runUntil { PlayerChange.PAUSED in changes }
        assertNotEquals(FIRST_CYCLE, player.openRecord?.cycle)
        assertEquals(listOf(PlayerChange.MOVED, PlayerChange.STARTED, PlayerChange.PAUSED), changes.filter { it != PlayerChange.PROGRESS })
        player.undo()
        assertEquals(FIRST_CYCLE, player.openRecord?.cycle)
        assertEquals(2, player.currentMediaItemIndex)
    }

    @Test
    fun `older copy of the state becomes a new installation`() {
        val first = recognized(restore(state(offsetMs = 1_000)))
        val copy = stateFile.readBytes()
        val second = recognized(player())
        second.seekTo(1, 0)
        assertEquals(first.library.installation, second.library.installation)
        first.release()
        players.remove(first)

        stateFile.writeBytes(copy)
        val restored = recognized(player())
        assertNotEquals(first.library.installation, restored.library.installation)
        restored.seekTo(1, 500)
        assertEquals(1, restored.openRecord!!.revision[restored.library.installation])
        assertEquals(1, restored.openRecord!!.revision[first.library.installation])
    }

    @Test
    fun `pausing for synchronization saves at once`() {
        val player = recognized(restore(state()))
        player.play()
        runUntil { player.currentPosition > 500 }
        player.pauseForSync()
        assertFalse(player.isActive)
        assertEquals(player.trackPosition, player.library.books.getValue(player.openBook!!).place)
    }

    // Start after a transfer

    private fun offer(place: TrackPosition, rate: Int = 100) = BookState(
        place = place, furthest = place, revision = Revision(mapOf("mac" to 1)), ratePercent = rate, rateRevision = Revision(mapOf("mac" to 1)),
    )

    private fun begin(player: BookPlayer, place: TrackPosition, rate: Int = 100) {
        var grows = false
        player.begin(place, rate) { grows = true }
        runUntil { grows }
    }

    private fun keep(player: BookPlayer, state: BookState) = player.keepBegun {
        it.with(player.openBook!!, it.books.getValue(player.openBook!!).transferred(state, it.installation, 0, emptyList()))
    }

    @Test
    fun `begun place is saved only after the sound and plays on`() {
        val player = recognized(restore(state(offsetMs = 500)))
        val changes = mutableListOf<PlayerChange>()
        player.onChange = { changes += it }
        val place = TrackPosition(2, 1_000)
        begin(player, place, rate = 150)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(TrackPosition(0, 500), player.openRecord?.place)
        assertEquals(500, saved().offsetMs)
        assertFalse(player.isActive)
        assertEquals(emptyList(), changes)

        assertTrue(keep(player, offer(place, rate = 150)))
        assertTrue(player.isActive)
        assertEquals(PlayerChange.STARTED, changes.first())
        assertEquals(150, player.openRecord?.ratePercent)
        assertEquals(1.5f, saved().rate)
        runUntil { player.trackPosition > TrackPosition(2, 1_800) }
        player.pause()
        runUntil { PlayerChange.PAUSED in changes }
        assertEquals(1, changes.count { it == PlayerChange.STARTED })
        assertFalse(PlayerChange.MOVED in changes)
        assertEquals(2, saved().track)
        assertEquals(player.openRecord?.place, player.openRecord?.furthest)
    }

    @Test
    fun `abandoned start returns to the own place`() {
        val player = recognized(restore(state(offsetMs = 500)))
        val before = player.library
        begin(player, TrackPosition(2, 1_000), rate = 150)
        player.stopBegun()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.isActive)
        assertEquals(TrackPosition(0, 500), player.trackPosition)
        assertEquals(1f, player.playbackParameters.speed)
        assertEquals(before.books, player.library.books)
        player.save()
        assertEquals(TrackPosition(0, 500), player.openRecord?.place)
        assertEquals(before.books.values.single().revision, player.openRecord?.revision)
    }

    @Test
    fun `start that cannot be saved keeps the own place`() {
        val player = recognized(restore(state(offsetMs = 500)))
        val before = player.library.books
        begin(player, TrackPosition(2, 1_000))
        folder.root.setWritable(false)
        try {
            assertFalse(keep(player, offer(TrackPosition(2, 1_000))))
            player.stopBegun()
        } finally {
            folder.root.setWritable(true)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.isActive)
        assertEquals(before, player.library.books)
        assertEquals(TrackPosition(0, 500), player.trackPosition)
    }

    @Test
    fun `pause during a begun start asks to give it up`() {
        val player = recognized(restore(state(offsetMs = 500)))
        begin(player, TrackPosition(2, 1_000))
        player.onChange = { if (it == PlayerChange.PAUSED) player.stopBegun() }
        player.pause()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.playWhenReady)
        assertEquals(TrackPosition(0, 500), player.trackPosition)
    }

    @Test
    fun `another book opened during a begun start keeps the own speed`() {
        val player = recognized(restore(state(offsetMs = 500)))
        begin(player, TrackPosition(2, 1_000), rate = 200)
        player.setMediaItems(tracks.take(1).map { it.toMediaItem() })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1f, player.playbackParameters.speed)
        assertEquals(1f, saved().rate)
        assertFalse(player.isActive)
    }

    @Test
    fun `readiness notices a changed and a missing file`() {
        val player = recognized(restore(state()))
        fun refusal(track: Int): SyncRefusal? {
            var answer: Pair<SyncRefusal?, Unit>? = null
            player.checkReadiness(TrackPosition(track, 0)) { answer = it to Unit }
            val deadline = System.nanoTime() + 10_000_000_000
            while (answer == null) {
                check(System.nanoTime() < deadline) { "No answer" }
                Thread.sleep(5) // Files are checked on a real thread.
                shadowOf(Looper.getMainLooper()).idle()
            }
            return answer.first
        }
        assertNull(refusal(1))
        file(1).appendBytes(ByteArray(2))
        assertEquals(SyncRefusal.COPY_DIFFERS, refusal(1))
        file(1).delete()
        assertEquals(SyncRefusal.FILE_UNAVAILABLE, refusal(1))
    }

    @Test
    fun `play from any button waits when synchronization takes it over`() {
        val player = recognized(restore(state()))
        player.onPlayRequest = { true }
        Util.handlePlayButtonAction(player)
        player.setPlayWhenReady(true)
        assertFalse(player.playWhenReady)
        player.startListening()
        assertTrue(player.playWhenReady)
    }

    private fun remote(place: TrackPosition, revision: Revision) = BookState(place = place, furthest = place, revision = revision)

    private fun recognized(player: BookPlayer): BookPlayer {
        val deadline = System.nanoTime() + 10_000_000_000
        while (player.openBook == null) {
            check(System.nanoTime() < deadline) { "Copy not recognized" }
            Thread.sleep(5) // Files are hashed on a real thread.
            shadowOf(Looper.getMainLooper()).idle()
        }
        return player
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
        val context = RuntimeEnvironment.getApplication()
        return BookPlayer(exo, StateStore(stateFile), CopyReader(context), PhoneDevice(context)).also { players += it }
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
