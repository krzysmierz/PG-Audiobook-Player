package pg.audiobook.poc

import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.io.IOException
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.resumeAfterPause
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

/** Applies the shared book rules for every caller: app UI, lock screen and media keys. */
@OptIn(UnstableApi::class)
class BookPlayer(private val exo: ExoPlayer, private val store: StateStore) : ForwardingPlayer(exo) {
    private val handler = Handler(exo.applicationLooper)
    private var interruptionMs: Long? = null
    private var pausedAt = System.currentTimeMillis()
    private var rewinding = false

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

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && !rewinding) onPositionChosen()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) onPositionChosen()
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
        } catch (e: IOException) {
            Log.e("BookPlayer", "Position not saved", e)
        }
    }

    private fun restore() {
        val state = store.load() ?: return
        interruptionMs = state.interruptionMs
        pausedAt = state.pausedAt
        exo.setMediaItems(state.tracks.map { it.toMediaItem() }, state.track, state.offsetMs)
        exo.setPlaybackSpeed(state.rate)
        exo.prepare()
    }

    private fun rewindBeforeResume() {
        if (exo.playWhenReady || exo.mediaItemCount == 0) return
        val durations = exo.trackDurationsMs
        val global = globalPosition(durations, exo.trackPosition) ?: return
        // PoC files have no chapters yet, so the file start is the rewind boundary.
        val anchor = interruptionMs?.let { trackPosition(durations, it)?.track } ?: exo.currentMediaItemIndex
        val boundary = globalPosition(durations, TrackPosition(anchor, 0)) ?: 0
        val pauseMs = maxOf(0, System.currentTimeMillis() - pausedAt)
        val resumed = resumeAfterPause(global, interruptionMs, pauseMs, boundary)
        interruptionMs = resumed.interruptionMs
        if (resumed.positionMs != global) {
            rewinding = true
            seekToGlobal(durations, resumed.positionMs)
            rewinding = false
        }
    }

    private fun skip(deltaMs: Long) {
        val durations = exo.trackDurationsMs
        val global = globalPosition(durations, exo.trackPosition) ?: return
        seekToGlobal(durations, maxOf(0, global + deltaMs))
    }

    private fun seekToGlobal(durations: List<Long?>, globalMs: Long) {
        trackPosition(durations, globalMs)?.let { exo.seekTo(it.track, it.offsetMs) }
    }
}
