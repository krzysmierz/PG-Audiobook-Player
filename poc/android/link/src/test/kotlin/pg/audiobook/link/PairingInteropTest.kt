package pg.audiobook.link

import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingLink
import pg.audiobook.domain.PairingRole
import pg.audiobook.domain.parsePairingLink
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Runs this phone code against the real Mac server. `POC_PAIR_PROBE` is the path of the built `PairProbe`. */
class PairingInteropTest {
    private val macPort = ServerSocket(0).use { it.localPort }
    private val saved = File.createTempFile("pair", ".json").apply { delete() }
    private val local = listOf(MacAddress("127.0.0.1", macPort))
    private lateinit var mac: Process
    private lateinit var output: BufferedReader
    private var pair: PairedMac? = null
    private val link = MacLink(phone, "Pixel", System::currentTimeMillis)
    private val otherLink = MacLink(stranger, "Obcy", System::currentTimeMillis)

    @Before
    fun startMac() {
        assumeTrue("Set POC_PAIR_PROBE", probe != null)
        launch()
    }

    @After
    fun stopMac() {
        if (::mac.isInitialized) mac.destroyForcibly().waitFor()
        saved.delete()
    }

    private fun launch(vararg options: String) {
        mac = ProcessBuilder(probe, "$macPort", saved.path, *options).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        output = mac.inputStream.bufferedReader()
        assertEquals("READY $macPort", output.readLine())
    }

    private fun tell(command: String): String {
        mac.outputStream.apply { write("$command\n".toByteArray()) }.flush()
        return output.readLine()
    }

    private fun offer() = assertIs<PairingLink.Offer>(parsePairingLink(tell("offer").substringAfter("LINK ")))

    private fun pair(offer: PairingLink.Offer = offer(), link: MacLink = this.link, hash: ByteArray? = offer.macKeyHash) =
        link.pair(local, offer.code, hash) { pair = it }

    private fun assertFails(expected: LinkFailure, action: () -> Unit) =
        assertEquals(expected, assertFailsWith<LinkException> { action() }.failure)

    /** The Mac may need a moment to notice a closed connection. */
    private fun assertState(expected: String) {
        repeat(20) {
            if (tell("state") == "STATE $expected") return
            Thread.sleep(50)
        }
        assertEquals("STATE $expected", tell("state"))
    }

    @Test
    fun pairsAndReconnectsAfterBothSidesRestart() {
        val (first, mac) = pair()
        assertEquals("PairProbe", mac.name)
        assertState("paired Pixel connected")
        first.close()
        assertState("paired Pixel offline")
        tell("restart")
        val (second, again) = MacLink(phone, "Pixel", System::currentTimeMillis).connect(assertNotNull(pair), local)
        assertEquals(mac, again)
        assertState("paired Pixel connected")
        assertEquals("REFUSED", tell("offer"))
        second.close()
    }

    @Test
    fun manualCodeWorksWithoutTheKeyHash() {
        val typed = assertNotNull(PairingCode.parse(tell("offer").removePrefix("CODE ").substringBefore(" ").lowercase()))
        link.pair(local, typed, null) { pair = it }.first.close()
        assertState("paired Pixel offline")
    }

    @Test
    fun expiredCodeIsRefusedAlsoOnAConnectionOpenedInTime() {
        val offer = offer()
        val open = LinkConnection.open("127.0.0.1", macPort, phone) { true }
        tell("advance 120")
        assertFails(LinkFailure.REFUSED) { pair(offer) }
        val request = LinkMessage("PAIR_REQUEST", mapOf("proof" to proof(offer, open)))
        open.send(request)
        assertEquals("PAIR_REJECTED", open.receive(2_000).body["reason"])
        assertState("none offline")
    }

    @Test
    fun usedCodeIsRefusedForAnotherPhone() {
        val offer = offer()
        val waiting = LinkConnection.open("127.0.0.1", macPort, stranger) { true }
        pair(offer).first.close()
        assertFails(LinkFailure.REFUSED) { pair(offer, otherLink) }
        waiting.send(LinkMessage("PAIR_REQUEST", mapOf("proof" to proof(offer, waiting, stranger))))
        assertEquals("PAIR_REJECTED", waiting.receive(2_000).body["reason"])
        assertState("paired Pixel offline")
    }

    @Test
    fun wrongCodeDoesNotBlockTheRightOne() {
        val offer = offer()
        val wrong = assertNotNull(PairingCode.parse("0000-0000-0000"))
        assertFails(LinkFailure.REFUSED) { otherLink.pair(local, wrong, offer.macKeyHash) {} }
        pair(offer).first.close()
        assertState("paired Pixel offline")
    }

    @Test
    fun phoneThatSavedThePairFinishesPairingAfterADrop() {
        val offer = offer()
        tell("advance 119")
        assertFailsWith<IOException> {
            link.pair(local, offer.code, offer.macKeyHash) {
                pair = it
                throw IOException("dropped before PAIR_DONE")
            }
        }
        tell("advance 60")
        assertState("none offline")
        tell("restart")
        link.connect(assertNotNull(pair), local).first.close()
        assertState("paired Pixel offline")
    }

    @Test
    fun lostAcceptIsRepeatedToTheSamePhone() {
        val offer = offer()
        val answers = List(2) { attempt ->
            if (attempt == 1) tell("restart")
            val connection = LinkConnection.open("127.0.0.1", macPort, phone) { true }
            connection.send(LinkMessage("PAIR_REQUEST", mapOf("proof" to proof(offer, connection))))
            connection.receive(2_000).also { connection.close() }
        }
        assertEquals(listOf("PAIR_ACCEPT", "PAIR_ACCEPT"), answers.map { it.type })
        assertEquals(answers[0].body, answers[1].body)
        pair(offer).first.close()
        assertState("paired Pixel offline")
    }

    @Test
    fun unconfirmedPairIsForgottenAfterTwoMinutes() {
        val offer = offer()
        assertFailsWith<IOException> { link.pair(local, offer.code, null) { pair = it; throw IOException() } }
        tell("advance 120")
        assertFails(LinkFailure.REFUSED) { link.connect(assertNotNull(pair), local) }
        tell("restart")
        assertFails(LinkFailure.REFUSED) { link.connect(assertNotNull(pair), local) }
        assertTrue(tell("offer").startsWith("CODE"))
    }

    @Test
    fun qrCodeOfAnotherMacIsRefusedBeforeAnyMessage() {
        val offer = offer()
        assertFails(LinkFailure.WRONG_MAC) { pair(offer, hash = ByteArray(32)) }
        pair(offer).first.close()
    }

    @Test
    fun manInTheMiddleCannotPair() {
        val offer = offer()
        relay { fromPhone, toMac -> toMac.send(fromPhone) }.use { relay ->
            val middle = listOf(MacAddress("127.0.0.1", relay.port))
            assertFails(LinkFailure.REFUSED) { link.pair(middle, offer.code, null) { pair = it } }
            assertFails(LinkFailure.WRONG_MAC) { link.pair(middle, offer.code, offer.macKeyHash) { pair = it } }
        }
        relay { fromPhone, _ -> LinkMessage("PAIR_ACCEPT", fromPhone.body, fromPhone.id) }.use { relay ->
            assertFails(LinkFailure.WRONG_MAC) {
                link.pair(listOf(MacAddress("127.0.0.1", relay.port)), offer.code, null) { pair = it }
            }
        }
        assertEquals(null, pair)
        assertState("none offline")
    }

    @Test
    fun manualCodeSkipsAnotherAppThatAnswersFirst() {
        val offer = offer()
        relay { fromPhone, _ -> LinkMessage("ERROR", mapOf("reason" to "PAIR_REJECTED"), fromPhone.id) }.use { relay ->
            val addresses = listOf(MacAddress("127.0.0.1", relay.port), MacAddress(":::", macPort)) + local
            link.pair(addresses, offer.code, null) { pair = it }.first.close()
        }
        assertState("paired Pixel offline")
    }

    @Test
    fun strangerCannotDoAnythingButAskForPairing() {
        assertFails(LinkFailure.REFUSED) { LinkConnection.open("127.0.0.1", macPort, stranger) { true } }
        offer()
        listOf("HELLO", "PAIR_DONE", "UNPAIR", "STATE").forEach { type ->
            val connection = LinkConnection.open("127.0.0.1", macPort, stranger) { true }
            connection.send(LinkMessage(type))
            assertEquals("NOT_PAIRED", connection.receive(2_000).body["reason"], type)
            assertFails(LinkFailure.UNREACHABLE) { connection.receive(2_000) }
        }
        assertState("none offline")
    }

    @Test
    fun strangerCannotDisturbAPairedPhone() {
        val (connection, _) = pair()
        assertFails(LinkFailure.REFUSED) { LinkConnection.open("127.0.0.1", macPort, stranger) { true } }
        assertState("paired Pixel connected")
        connection.close()
    }

    /** TLS proves only the first key of the chain, and any app that a phone connects to can copy its certificate. */
    @Test
    fun copiedCertificateOfThePairedPhoneIsNotEnough() {
        pair().first.close()
        val key = imposter.getKey("key", PASSWORD) as PrivateKey
        val chain = arrayOf(imposter.getCertificate("key") as X509Certificate, phone.certificate)
        val keys = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(types: Array<String>, issuers: Array<Principal>?, socket: Socket?) = "key"
            override fun getClientAliases(type: String, issuers: Array<Principal>?) = arrayOf("key")
            override fun getCertificateChain(alias: String) = chain
            override fun getPrivateKey(alias: String) = key
            override fun getServerAliases(type: String, issuers: Array<Principal>?) = null
            override fun chooseServerAlias(type: String, issuers: Array<Principal>?, socket: Socket?) = null
        }
        val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(anyone), null) }
        (tls.socketFactory.createSocket("127.0.0.1", macPort) as SSLSocket).use {
            it.soTimeout = 2_000
            it.startHandshake()
            // In TLS 1.3 the refusal arrives after the handshake. An admitted client would wait here until the timeout.
            assertFailsWith<SSLException> { it.inputStream.read() }
        }
    }

    @Test
    fun oversizedAndUnknownMessages() {
        val (connection, _) = pair()
        val unknown = LinkMessage("TELEPORT")
        connection.send(unknown)
        val answer = connection.receive(2_000)
        assertEquals(listOf("ERROR", unknown.id, "UNKNOWN_TYPE"), listOf(answer.type, answer.re, answer.body["reason"]))
        connection.send(LinkMessage("STATE", mapOf("x" to "a".repeat(1 shl 20))))
        assertFails(LinkFailure.UNREACHABLE) { connection.receive(3_000) }
        assertState("paired Pixel offline")
        link.connect(assertNotNull(pair), local).first.close()
    }

    @Test
    fun otherProtocolVersionStopsTheLinkButKeepsThePair() {
        pair().first.close()
        val connection = LinkConnection.open("127.0.0.1", macPort, phone) { true }
        connection.send(LinkMessage("HELLO", v = 2))
        assertEquals(1, connection.receive(2_000).v)
        assertFails(LinkFailure.UNREACHABLE) { connection.receive(2_000) }
        link.connect(assertNotNull(pair), local).first.close()
    }

    @Test
    fun unpairingOnTheMacClosesTheOpenConnection() {
        val (connection, mac) = pair()
        tell("unpair")
        assertTrue(link.awaitUnpair(connection))
        assertState("none offline")
        assertFails(LinkFailure.REFUSED) { link.connect(mac, local) }
        val offer = offer()
        assertFails(LinkFailure.REFUSED) { link.connect(mac, local) }
        pair(offer).first.close()
    }

    @Test
    fun phoneUnpairedWhileOfflineIsRefusedLater() {
        val (connection, mac) = pair()
        connection.close()
        assertState("paired Pixel offline")
        tell("unpair")
        tell("restart")
        assertFails(LinkFailure.REFUSED) { link.connect(mac, local) }
    }

    @Test
    fun unpairingOnThePhoneReachesTheMac() {
        link.unpair(pair().first)
        assertState("none offline")
    }

    @Test
    fun newerConnectionReplacesTheOldOne() {
        val (old, mac) = pair()
        val (new, _) = link.connect(mac, local)
        assertFails(LinkFailure.UNREACHABLE) { old.receive(2_000) }
        assertState("paired Pixel connected")
        new.close()
    }

    @Test
    fun connectionFromOutsideTheSubnetIsClosedBeforeTls() {
        stopMac()
        launch("lan")
        offer()
        assertFails(LinkFailure.UNREACHABLE) { LinkConnection.open("127.0.0.1", macPort, phone) { true } }
    }

    @Test
    fun missingMacIsReportedAsUnreachable() {
        pair().first.close()
        mac.destroyForcibly().waitFor()
        assertFails(LinkFailure.UNREACHABLE) { link.connect(assertNotNull(pair), local) }
    }

    private fun proof(offer: PairingLink.Offer, connection: LinkConnection, phone: PhoneIdentity = PairingInteropTest.phone) =
        offer.code.proof(PairingRole.PHONE, connection.macKey, phone.publicKey).toHex()

    /** A TLS server with its own certificate between the phone and the Mac. */
    private fun relay(answer: (LinkMessage, Relay) -> LinkMessage?): MockWebServer = MockWebServer().apply {
        val keys = KeyManagerFactory.getInstance("PKIX").apply { init(strangerStore, PASSWORD) }
        useHttps(SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(anyone), null) }.socketFactory)
        requestClientAuth()
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                private val toMac by lazy { Relay(LinkConnection.open("127.0.0.1", macPort, stranger) { true }) }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    thread {
                        answer(decode(text), toMac)?.let { webSocket.send(encode(it)) }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }).build()
        }
        start()
    }

    private class Relay(private val connection: LinkConnection) {
        fun send(message: LinkMessage): LinkMessage {
            connection.send(message)
            return connection.receive(2_000)
        }
    }

    companion object {
        private val PASSWORD = "test-only".toCharArray()
        private val probe = System.getenv("POC_PAIR_PROBE")
        private lateinit var phone: PhoneIdentity
        private lateinit var stranger: PhoneIdentity
        private lateinit var strangerStore: KeyStore

        /** A P-384 key, which the Mac cannot read as an identity. */
        private lateinit var imposter: KeyStore
        private val anyone = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }

        private fun decode(text: String) = Json.decodeFromString<LinkMessage>(text)
        private fun encode(message: LinkMessage) = Json.encodeToString(message)
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        @BeforeClass
        @JvmStatic
        fun makeKeys() {
            phone = identity(makeStore())
            strangerStore = makeStore()
            stranger = identity(strangerStore)
            imposter = makeStore("secp384r1")
        }

        private fun identity(store: KeyStore) =
            PhoneIdentity(store.getKey("key", PASSWORD) as PrivateKey, store.getCertificate("key") as X509Certificate)

        private fun makeStore(curve: String = "secp256r1"): KeyStore {
            val file = File.createTempFile("key", ".p12").apply { delete() }
            val made = ProcessBuilder(
                "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "key", "-keyalg", "EC",
                "-groupname", curve, "-dname", "CN=PG Audiobook", "-storetype", "PKCS12", "-keystore", file.path,
                "-storepass", String(PASSWORD),
            ).inheritIO().start()
            check(made.waitFor(20, TimeUnit.SECONDS) && made.exitValue() == 0)
            return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD) } }.also { file.delete() }
        }
    }
}
