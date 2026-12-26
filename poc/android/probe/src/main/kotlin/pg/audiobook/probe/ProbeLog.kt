package pg.audiobook.probe

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.LocalTime
import java.time.temporal.ChronoUnit

object ProbeLog {
    fun file(context: Context): File = context.filesDir.resolve("probe.log")

    @Synchronized
    fun add(context: Context, message: String) {
        val line = "${LocalTime.now().truncatedTo(ChronoUnit.MILLIS)} $message | ${state(context)}"
        Log.i("LanProbe", line)
        file(context).appendText(line + "\n")
    }

    /** `elapsed` minus `uptime` grows only while the CPU is suspended. */
    fun state(context: Context): String {
        val power = context.getSystemService(PowerManager::class.java)
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        return "elapsed=${SystemClock.elapsedRealtime()} uptime=${SystemClock.uptimeMillis()} " +
            "deep=${power.isDeviceIdleMode} light=${power.isDeviceLightIdleMode} " +
            "screen=${power.isInteractive} locked=$locked"
    }
}
