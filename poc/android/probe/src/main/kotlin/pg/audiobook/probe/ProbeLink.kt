package pg.audiobook.probe

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.security.keystore.KeyInfo
import pg.audiobook.link.LinkConnection
import pg.audiobook.link.PhoneIdentity
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyFactory
import java.util.concurrent.Executors
import kotlin.concurrent.thread

const val PORT = 47810
private const val TLS_PORT = 47830
private const val SLEEP_MS = 120_000L

/** Measurement only: plain text without authentication, so it must never carry user data (D-05). */
object ProbeLink {
    private lateinit var context: Context
    private val writer = Executors.newSingleThreadExecutor()

    @Volatile private var generation = 0
    @Volatile private var waking = false
    @Volatile private var socket: Socket? = null

    fun start(context: Context, host: String) {
        if (waking) return
        this.context = context.applicationContext
        val mine = ++generation
        socket?.close()
        thread(name = "link") {
            while (mine == generation) {
                try {
                    connect(host, 10_000).use { read(it) }
                    log("Mac zamknął połączenie")
                } catch (error: IOException) {
                    log("Brak połączenia: ${error.javaClass.simpleName} ${error.message}")
                }
                Thread.sleep(5_000)
            }
        }
    }

    fun stop() {
        generation++
        waking = false
        socket?.close()
    }

    fun send(message: String) {
        val target = socket
        writer.execute {
            try {
                (target ?: throw IOException("brak gniazda")).getOutputStream().write("$message\n".toByteArray())
            } catch (error: IOException) {
                log("Nie wysłano „$message”: ${error.message}")
            }
        }
    }

    fun play(id: String) = playSilence(context, { reply("$it id=$id") })

    fun reply(message: String) {
        log(message)
        if (socket != null) send(message)
    }

    private fun log(message: String) = ProbeLog.add(context, message)

    private fun connect(host: String, timeoutMs: Int, port: Int = PORT): Socket {
        val created = Socket()
        try {
            created.tcpNoDelay = true
            created.connect(InetSocketAddress(host, port), timeoutMs)
        } catch (error: IOException) {
            created.close()
            throw error
        }
        return created
    }

    private fun read(connected: Socket) {
        socket = connected
        try {
            reply("HELLO ${BuildConfig.FLAVOR}")
            connected.getInputStream().bufferedReader().forEachLine(::onCommand)
        } finally {
            if (socket === connected) socket = null
        }
    }

    private fun onCommand(line: String) {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanProbe:command").acquire(5_000)
        val (command, id) = line.split(" ", limit = 2).let { it[0] to it.getOrElse(1) { "-" } }
        when (command) {
            "PING" -> reply("PONG id=$id ${ProbeLog.state(context)}")
            "PLAY" -> {
                log("Odebrano PLAY id=$id")
                play(id)
            }
            "NOTIFY" -> {
                ProbeService.offerTap(context, id)
                reply("NOTIFIED id=$id")
            }
            "TLS" -> thread(name = "tls") { reply("TLS id=$id ${measureTls()}") }
            else -> log("Nieznane polecenie: $line")
        }
    }

    /** A new TLS connection to `PairProbe` with a Keystore key, to check whether it works with a locked screen. */
    private fun measureTls(): String {
        val began = SystemClock.elapsedRealtime()
        return try {
            val identity = PhoneIdentity.stored("probe")
            val info = KeyFactory.getInstance(identity.privateKey.algorithm, "AndroidKeyStore")
                .getKeySpec(identity.privateKey, KeyInfo::class.java)
            val host = (socket?.inetAddress ?: throw IOException("brak gniazda")).hostAddress.orEmpty()
            LinkConnection.open(host, TLS_PORT, identity) { true }.close()
            "OK po ${SystemClock.elapsedRealtime() - began} ms, poziom klucza ${info.securityLevel}"
        } catch (error: Exception) {
            "BŁĄD $error, ${error.cause}"
        }
    }

    /**
     * Waits so that the Mac can fall asleep untouched, tries a plain connection for 10 s, then up to 30 s
     * with magic packets, the limit from Q100. Further presses are ignored until the attempt ends.
     */
    fun wake(context: Context, host: String, mac: String) {
        if (waking) return
        waking = true
        this.context = context.applicationContext
        val mine = ++generation
        socket?.close()
        thread(name = "wake") {
            try {
                log("Uśpij Maca teraz i niczego nie dotykaj. Próba za ${SLEEP_MS / 1000} s")
                Thread.sleep(SLEEP_MS)
                if (mine == generation) attemptWake(mine, host, mac)
            } finally {
                if (mine == generation) waking = false
            }
        }
    }

    private fun attemptWake(mine: Int, host: String, mac: String) {
        log("Wybudzanie: zwykłe połączenie")
        var method = "zwykłe"
        val attempt = tryUntil(mine, host, 10_000) {} ?: run {
            log("Wybudzanie: pakiety magiczne")
            method = "pakiet"
            tryUntil(mine, host, 30_000) { sendMagicPacket(host, mac) }
        }
        if (attempt == null) return log("Wybudzanie nieudane")
        attempt.first.use {
            it.soTimeout = 15_000
            socket = it
            reply("WAKE method=$method after=${attempt.second}")
            try {
                log("Mac: ${it.getInputStream().bufferedReader().readLine()}")
                val other = try {
                    connect(host, 3_000, PORT + 1).close()
                    "działa"
                } catch (error: IOException) {
                    "nie działa, ${error.message}"
                }
                reply("NWListener po wybudzeniu: $other")
                Thread.sleep(1_000)
            } catch (error: IOException) {
                log("Mac: ${error.message}")
            } finally {
                if (socket === it) socket = null
            }
        }
        log("Próba zakończona")
    }

    private fun tryUntil(mine: Int, host: String, limitMs: Long, before: () -> Unit): Pair<Socket, Long>? {
        val began = SystemClock.elapsedRealtime()
        while (mine == generation && SystemClock.elapsedRealtime() - began < limitMs) {
            try {
                before()
                return connect(host, 2_000) to SystemClock.elapsedRealtime() - began
            } catch (_: IOException) {
                Thread.sleep(200)
            }
        }
        return null
    }

    private fun sendMagicPacket(host: String, mac: String) {
        val address = mac.split(":", "-").map { it.toInt(16).toByte() }.toByteArray()
        val payload = ByteArray(6) { -1 } + (1..16).flatMap { address.asList() }
        val broadcasts = NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }
        DatagramSocket().use { socket ->
            (broadcasts + InetAddress.getByName(host)).forEach { socket.send(DatagramPacket(payload, payload.size, it, 9)) }
        }
    }
}
