package pg.audiobook.probe

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Fields can be filled from adb: `am start -n … --es host <IP> --es mac <MAC> [--ez connect true]`. */
class ProbeActivity : Activity() {
    private lateinit var host: EditText
    private lateinit var mac: EditText
    private lateinit var log: TextView
    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            log.text = ProbeLog.file(this@ProbeActivity).takeIf { it.exists() }?.readLines()?.takeLast(12)?.reversed()
                ?.joinToString("\n\n") { it.substringBefore(" |") }
            main.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProbeService.createChannels(this)
        watchIdle(applicationContext)
        host = field(R.string.host)
        mac = field(R.string.mac)
        log = TextView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(host)
            addView(mac)
            addView(button(R.string.connect) { connect() })
            addView(button(R.string.wake) { wake() })
            addView(button(R.string.stop) { stop() })
            addView(log)
        }
        setContentView(ScrollView(this).apply {
            addView(content)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left + 48, bars.top + 24, bars.right + 48, bars.bottom + 24)
                insets
            }
        })
        val missing = listOf(ACCESS_LOCAL_NETWORK, POST_NOTIFICATIONS).filter { checkSelfPermission(it) != PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 0)
        readExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readExtras(intent)
    }

    override fun onStart() {
        super.onStart()
        refresh.run()
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        super.onStop()
    }

    private fun readExtras(intent: Intent) {
        intent.getStringExtra("host")?.let(host::setText)
        intent.getStringExtra("mac")?.let(mac::setText)
        if (intent.getBooleanExtra("connect", false)) connect()
    }

    private fun connect() {
        val address = host.text.toString()
        if (BuildConfig.FLAVOR == "usluga") {
            ProbeService.holdLink(this, address)
        } else {
            ProbeLink.start(this, address)
            ProbeService.offerTap(this, "start")
        }
    }

    private fun wake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        main.postDelayed({ window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }, 4 * 60_000)
        ProbeLink.wake(this, host.text.toString(), mac.text.toString())
    }

    private fun stop() {
        ProbeLink.stop()
        stopService(Intent(this, ProbeService::class.java))
    }

    private fun field(label: Int) = EditText(this).apply {
        setHint(label)
        isSingleLine = true
    }

    private fun button(label: Int, action: () -> Unit) = Button(this).apply {
        setText(label)
        setOnClickListener { action() }
    }

    private companion object {
        var watching = false

        fun watchIdle(context: Context) {
            if (watching) return
            watching = true
            val filter = IntentFilter().apply {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            context.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) =
                    ProbeLog.add(context, intent.action.orEmpty().substringAfterLast('.'))
            }, filter)
        }
    }
}
