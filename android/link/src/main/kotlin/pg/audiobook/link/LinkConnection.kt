package pg.audiobook.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.utf8Size
import pg.audiobook.domain.BookState
import pg.audiobook.domain.PROTOCOL_VERSION
import pg.audiobook.domain.Revision
import pg.audiobook.domain.SharedPart
import pg.audiobook.domain.Side
import java.io.IOException
import java.net.Socket
import java.security.Principal
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** From the least to the most telling, which decides what the user sees when several addresses fail. */
enum class LinkFailure {
    /** No answer, a broken connection or no Mac on the network. */
    UNREACHABLE,

    /** The other side does not have the expected key or does not know the code. */
    WRONG_MAC,

    /** The Mac does not accept this phone's key or code. */
    REFUSED,
    PHONE_OUTDATED,
    MAC_OUTDATED,

    /** The Mac could not save the pair. */
    MAC_STORAGE,
}

class LinkException(val failure: LinkFailure, cause: Throwable? = null) : IOException(failure.name, cause)

/** Fields of all messages. Those missing from a message stay out of its JSON. */
@Serializable
internal data class LinkBody(
    val name: String? = null,
    val address: String? = null,
    val hardwareAddress: String? = null,
    val proof: String? = null,
    val reason: String? = null,
    /** In `HELLO`, which counters are the sender's own. */
    val installation: String? = null,
    /** In `HELLO`, the last number received from each installation of the other device. */
    val received: Map<String, Long>? = null,
    val state: BookState? = null,
    /** In `CONFLICT`, beside the Mac's own [state]. */
    val phoneState: BookState? = null,
    /** The receiver's revision that the sender based its message on. */
    val basis: Revision? = null,
    val grant: String? = null,
    val conflict: String? = null,
    /** In `STATE_ACK`, beside the acknowledged revision in [basis]. */
    val uid: String? = null,
    val choice: Side? = null,
    val shared: SharedPart? = null,
    /** The hash of a picture in `COVER_GET` and `COVER`. */
    val cover: String? = null,
    /** In Base64. Missing when the sender no longer has the picture. */
    val jpeg: String? = null,
)

@Serializable
internal data class LinkMessage(
    val type: String, val body: LinkBody, val re: String? = null, val v: Int, val id: String,
)

internal fun message(type: String, body: LinkBody = LinkBody(), re: String? = null, id: String = UUID.randomUUID().toString()) =
    LinkMessage(type, body, re, PROTOCOL_VERSION, id)

/** The Mac expects every field that has a value, also a default one. */
private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** One TLS 1.3 connection. Blocking, so call it outside the main thread. */
class LinkConnection private constructor(private val phone: PhoneIdentity, private val trusts: (ByteArray) -> Boolean) {
    private class Incoming(val message: Result<LinkMessage>, val bytes: Long = 0)

    private val incoming = LinkedBlockingQueue<Incoming>()
    private val waitingBytes = AtomicLong()
    private lateinit var socket: WebSocket

    /** The Mac's key from this connection, as SubjectPublicKeyInfo in DER. */
    lateinit var macKey: ByteArray
        private set

    internal fun send(message: LinkMessage) {
        socket.send(json.encodeToString(message))
    }

    /** Waits without a limit when [timeoutMs] is `null`. */
    internal fun receive(timeoutMs: Long?): LinkMessage {
        val next = if (timeoutMs == null) incoming.take() else incoming.poll(timeoutMs, TimeUnit.MILLISECONDS)
        waitingBytes.addAndGet(-(next?.bytes ?: 0))
        return (next?.message ?: throw LinkException(LinkFailure.UNREACHABLE)).onFailure(::end).getOrThrow()
    }

    /** Sends the messages already queued first. */
    fun close() {
        socket.close(1000, null)
        end(LinkException(LinkFailure.UNREACHABLE))
    }

    private fun end(error: Throwable) {
        incoming.add(Incoming(Result.failure(error)))
    }

    private fun open(address: String, port: Int): LinkConnection {
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(PhoneKey(phone)), arrayOf(MacKeyCheck()), null) }
        val client = base.newBuilder().sslSocketFactory(context.socketFactory, MacKeyCheck()).build()
        val opened = LinkedBlockingQueue<Result<Unit>>()
        val url = try {
            HttpUrl.Builder().scheme("https").host(address).port(port).build()
        } catch (error: IllegalArgumentException) {
            throw LinkException(LinkFailure.UNREACHABLE, error)
        }
        socket = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.add(Result.success(Unit))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val bytes = text.utf8Size()
                    if (bytes > MAX_BYTES || waitingBytes.addAndGet(bytes) > MAX_WAITING_BYTES) return webSocket.cancel()
                    try {
                        incoming.add(Incoming(Result.success(json.decodeFromString<LinkMessage>(text)), bytes))
                    } catch (_: SerializationException) {
                        webSocket.cancel()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = webSocket.cancel()

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    fail(LinkException(LinkFailure.UNREACHABLE))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(LinkException(failure(t), t))

                private fun fail(error: LinkException) {
                    opened.add(Result.failure(error))
                    end(error)
                }
            },
        )
        try {
            opened.take().getOrThrow()
        } catch (error: InterruptedException) {
            socket.cancel()
            throw error
        }
        return this
    }

    private fun failure(error: Throwable) = when {
        generateSequence(error) { it.cause }.any { it is WrongMacException } -> LinkFailure.WRONG_MAC
        // In TLS 1.3 the Mac checks this phone's key last, so its refusal arrives only after its own key.
        error is SSLException && ::macKey.isInitialized -> LinkFailure.REFUSED
        else -> LinkFailure.UNREACHABLE
    }

    private class WrongMacException : CertificateException()

    /** Replaces certificate authorities: the only question is whose key it is. TLS still proves its possession. */
    private inner class MacKeyCheck : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val key = chain[0].publicKey.encoded
            if (!trusts(key)) throw WrongMacException()
            macKey = key
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    private class PhoneKey(private val phone: PhoneIdentity) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<String>, issuers: Array<Principal>?, socket: Socket?) = ALIAS
        override fun getClientAliases(type: String, issuers: Array<Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String) = arrayOf(phone.certificate)
        override fun getPrivateKey(alias: String) = phone.privateKey
        override fun getServerAliases(type: String, issuers: Array<Principal>?) = null
        override fun chooseServerAlias(type: String, issuers: Array<Principal>?, socket: Socket?) = null
    }

    companion object {
        private const val ALIAS = "phone"
        private const val MAX_BYTES = 1L shl 20

        /** After connecting, the Mac sends one short message per known book. */
        private const val MAX_WAITING_BYTES = 8L * MAX_BYTES
        private val base = OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3).build()))
            .protocols(listOf(Protocol.HTTP_1_1))
            .hostnameVerifier { _, _ -> true } // The key identifies the Mac, its address changes.
            // The first connection to a newly built Mac app was held for up to 7.4 s, most likely by a network filter.
            // macOS accepts it at once, so the wait falls on TLS, which the read timeout limits.
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        fun open(address: String, port: Int, phone: PhoneIdentity, trusts: (ByteArray) -> Boolean): LinkConnection =
            LinkConnection(phone, trusts).open(address, port)
    }
}
