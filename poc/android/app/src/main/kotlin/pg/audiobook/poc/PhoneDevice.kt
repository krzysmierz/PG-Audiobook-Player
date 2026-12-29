package pg.audiobook.poc

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.PowerManager
import pg.audiobook.domain.SyncRefusal

/** What the phone itself says about playing sound now. */
class PhoneDevice(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PgAudiobook:transfer").apply { setReferenceCounted(false) }
    private var stop = {}

    val refusal get() = SyncRefusal.AUDIO_BUSY.takeIf { audio.mode != AudioManager.MODE_NORMAL }

    /** Any app playing music or a video. */
    val hasSound get() = audio.isMusicActive

    /** Without a visible screen or a foreground service Android lets sound start only after a touch. */
    val needsTap: Boolean
        get() {
            val state = RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
            return state.importance > RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
        }

    /** The messages of a transfer come a moment apart, and a sleeping phone would answer each with a delay. */
    fun stayAwake() = wakeLock.acquire(15_000)

    fun observe(handler: Handler, disturbed: () -> Unit) {
        val devices = object : AudioDeviceCallback() {
            private var isFirst = true

            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
                // Registering reports the devices already connected.
                if (!isFirst && added.any { it.isSink }) disturbed()
                isFirst = false
            }

            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                if (removed.any { it.isSink }) disturbed()
            }
        }
        val calls = AudioManager.OnModeChangedListener { if (it != AudioManager.MODE_NORMAL) disturbed() }
        audio.registerAudioDeviceCallback(devices, handler)
        audio.addOnModeChangedListener(handler::post, calls)
        stop = {
            audio.unregisterAudioDeviceCallback(devices)
            audio.removeOnModeChangedListener(calls)
        }
    }

    fun release() {
        stop()
        if (wakeLock.isHeld) wakeLock.release()
    }
}
