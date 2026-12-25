package pg.audiobook.poc

import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.io.IOException
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.resumeInBook
import pg.audiobook.domain.skipTarget
import pg.audiobook.domain.trackPosition

fun SavedTrack.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(uri)
    .setUri(uri)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(android.net.Uri.parse(uri)).build())
    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setDurationMs(durationMs).build())
    .build()

val Player.trackDurationsMs: List<Long?>
    get() = List(mediaItemCount) { getMediaItemAt(it).mediaMetadata.durationMs }

val Player.trackPosition: TrackPosition
    get() = TrackPosition(currentMediaItemIndex, currentPosition)

private val Player.isInLastTrack: Boolean
    get() = currentMediaItemIndex == mediaItemCount - 1

enum class StorageProblem { UNREADABLE, NOT_SAVED }

/** Applies the shared book rules for every caller: app UI, lock screen and media keys. */
@OptIn(UnstableApi::class)
class BookPlayer(private val exo: ExoPlayer, private val store: StateStore) : ForwardingPlayer(exo) {
    private val handler = Handler(exo.applicationLooper)
    private var interruptionMs: Long? = null
    private var pausedAt = System.currentTimeMillis()
    private var rewinding = false
    private var resumeOnceOpened = false

    var onStorageProblemChanged: () -> Unit = {}
    var storageProblem: StorageProblem? = null
        private set(value) {
            if (field == value) return
            field = value
            onStorageProblemChanged()
        }

    private val periodicSave = object : Runnable {
        override fun run() {
            save()
            // At most 5 s of the book may be lost in a crash, so faster playback saves more often.
            handler.postDelayed(this, (5_000 / maxOf(playbackParameters.speed, 1f)).toLong())
        }
    }

    init {
        restore()
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(periodicSave)
                if (isPlaying) {
                    handler.post(periodicSave)
                } else {
                    pausedAt = System.currentTimeMillis()
                    save()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (resumeOnceOpened && playbackState != Player.STATE_BUFFERING) {
                    resumeOnceOpened = false
                    if (exo.playWhenReady && playbackState != Player.STATE_IDLE) return resume()
                }
                // Otherwise a seek or a retry after the end or an error would start playing on its own.
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) exo.pause()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                handler.removeCallbacks(periodicSave)
                if (exo.isPlaying) periodicSave.run() else save()
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                // A seek from a listener can deliver this event after seekTo returns.
                if (rewinding) rewinding = false else onPositionChosen()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
                exo.pause()
                onPositionChosen()
            }
        })
    }

    /** The pause counts from the last chosen place, so resuming never rewinds away from it. */
    private fun onPositionChosen() {
        interruptionMs = null
        pausedAt = System.currentTimeMillis()
        save()
    }

    override fun play() {
        rewindBeforeResume()
        super.play()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) rewindBeforeResume()
        super.setPlayWhenReady(playWhenReady)
    }

    override fun seekBack() = skip(-seekBackIncrement)

    override fun seekForward() = skip(seekForwardIncrement)

    /** Media3 calls this when play is requested after the end. Its default would restart only the last file. */
    override fun seekToDefaultPosition() {
        if (exo.playbackState == Player.STATE_ENDED) seekToDefaultPosition(0) else super.seekToDefaultPosition()
    }

    /** A leftover periodic save would overwrite the position kept by the next service instance. */
    override fun release() {
        handler.removeCallbacks(periodicSave)
        super.release()
    }

    fun save() {
        if (exo.mediaItemCount == 0) return
        val tracks = List(exo.mediaItemCount) {
            val item = exo.getMediaItemAt(it)
            SavedTrack(item.mediaId, item.mediaMetadata.title.toString(), item.mediaMetadata.durationMs)
        }
        val now = if (exo.isPlaying) System.currentTimeMillis() else pausedAt
        val position = exo.trackPosition
        try {
            store.save(
                SavedState(
                    tracks, position.track, position.offsetMs, exo.playbackParameters.speed, interruptionMs, now,
                ),
            )
            storageProblem = null
        } catch (e: IOException) {
            Log.e("BookPlayer", "Position not saved", e)
            storageProblem = StorageProblem.NOT_SAVED
        }
    }

    private fun restore() {
        val state = try {
            store.load() ?: return
        } catch (e: IOException) {
            Log.e("BookPlayer", "Position not restored", e)
            storageProblem = StorageProblem.UNREADABLE
            return
        }
        interruptionMs = state.interruptionMs
        pausedAt = state.pausedAt
        exo.setMediaItems(state.tracks.map { it.toMediaItem() }, state.track, state.offsetMs)
        exo.setPlaybackSpeed(state.rate)
        exo.prepare()
    }

    /** The end of the book comes from the opened file, because the imported duration may be missing or inexact. */
    private val durationsMs: List<Long?>
        get() {
            val imported = exo.trackDurationsMs
            return if (exo.isInLastTrack && exo.duration != C.TIME_UNSET) imported.dropLast(1) + exo.duration else imported
        }

    private fun rewindBeforeResume() {
        if (exo.playWhenReady || exo.mediaItemCount == 0) return
        // The imported duration can be too short or too long. Wait for the last file to open.
        resumeOnceOpened = exo.isInLastTrack && exo.playbackState == Player.STATE_BUFFERING &&
            exo.duration == C.TIME_UNSET
        if (!resumeOnceOpened) resume()
    }

    private fun resume() {
        val durations = durationsMs
        val position = exo.trackPosition
        // ExoPlayer moves a seek to the very end back by a fraction of a millisecond.
        val atEnd = exo.isInLastTrack && exo.duration != C.TIME_UNSET && position.offsetMs >= exo.duration - 1
        if (atEnd || exo.playbackState == Player.STATE_ENDED) {
            exo.seekTo(0, 0)
            return
        }
        val pauseMs = maxOf(0, System.currentTimeMillis() - pausedAt)
        val resumed = resumeInBook(durations, position, interruptionMs, pauseMs) ?: return
        interruptionMs = resumed.interruptionMs
        if (resumed.positionMs != globalPosition(durations, position)) {
            val target = trackPosition(durations, resumed.positionMs) ?: return
            rewinding = true
            exo.seekTo(target.track, target.offsetMs)
        }
    }

    private fun skip(deltaMs: Long) {
        val durations = durationsMs
        skipTarget(durations, exo.trackPosition, deltaMs)?.let { seekToGlobal(durations, it) }
    }

    private fun seekToGlobal(durations: List<Long?>, globalMs: Long) {
        trackPosition(durations, globalMs)?.let { exo.seekTo(it.track, it.offsetMs) }
    }
}
