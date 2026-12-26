package pg.audiobook.probe

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource

private const val PLAY_MS = 10_000L

/**
 * Plays 10 s of silence and reports whether the position really advanced. Android can mute background audio
 * without an error, so also check `AudioHardening` entries in `dumpsys audio`.
 */
@OptIn(UnstableApi::class)
fun playSilence(context: Context, report: (String) -> Unit, onDone: () -> Unit = {}) {
    val main = Handler(Looper.getMainLooper())
    main.post {
        val began = SystemClock.elapsedRealtime()
        val speech = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(speech, true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        var finished = false
        fun finish(result: String) {
            if (finished) return
            finished = true
            report(result)
            player.release()
            onDone()
        }
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val after = SystemClock.elapsedRealtime() - began
                if (isPlaying) report("STARTED after=$after")
                else if (!finished) report("PAUSED after=$after state=${player.playbackState} suppressed=${player.playbackSuppressionReason}")
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) return
                val focus = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                main.post { finish("REFUSED audioFocus=$focus position=${player.currentPosition}") }
            }

            override fun onPlayerError(error: PlaybackException) = finish("ERROR ${error.errorCodeName}")
        })
        player.setMediaSource(SilenceMediaSource(2 * PLAY_MS * 1000))
        player.prepare()
        player.play()
        main.postDelayed({ if (!finished) finish("PLAYED position=${player.currentPosition}") }, PLAY_MS)
    }
}
