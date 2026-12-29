package pg.audiobook.poc

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackServiceTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `session on the Mac keeps its notification and the foreground after listening here`() {
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        val service = controller.get()
        // Connects the session with the notifications, as the first controller does.
        service.onBind(Intent("android.media.browse.MediaBrowserService"))
        val player = assertNotNull(PlaybackService.player.value)
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(folder.newFile("silence.wav"))))
        player.prepare()
        player.play()
        shadowOf(Looper.getMainLooper()).idle()
        val shadow = shadowOf(service)
        val local = assertNotNull(shadow.lastForegroundNotification)
        assertFalse(isMacSession(local))

        player.pause()
        service.showMacSession(plays = true, isMacSession = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11))
        assertTrue(isMacSession(shadow.lastForegroundNotification))
        assertFalse(shadow.isForegroundStopped)

        service.showMacSession(plays = false, isMacSession = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadow.isForegroundStopped)
        controller.destroy()
    }

    private fun isMacSession(notification: android.app.Notification) =
        notification.extras.getString(android.app.Notification.EXTRA_TITLE) == "Gra na Macu"
}
