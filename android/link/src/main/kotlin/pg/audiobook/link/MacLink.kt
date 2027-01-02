package pg.audiobook.link

import kotlinx.serialization.Serializable
import pg.audiobook.domain.PROTOCOL_VERSION
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.PairingRole
import java.security.MessageDigest

@Serializable
data class MacAddress(val host: String, val port: Int)

/** [key] is the Mac's public key in hex. [hardwareAddress] is needed to wake it. */
@Serializable
data class PairedMac(val key: String, val address: MacAddress, val name: String? = null, val hardwareAddress: String? = null)

/** What a device says about itself in `HELLO`. */
class Greeting(val name: String, val installation: String, val received: Map<String, Long>)

class LinkedMac(val connection: LinkConnection, val mac: PairedMac, val greeting: Greeting)

/** The phone side of pairing. Blocking, so call it outside the main thread. */
@OptIn(ExperimentalStdlibApi::class)
class MacLink(private val phone: PhoneIdentity, private val clockMs: () -> Long) {
    /**
     * Without [macKeyHash] any app on the network may answer, so a refusal moves on to the next address.
     * [save] runs as soon as the Mac proves it knows the code, before the Mac gets the confirmation. A later failure
     * keeps the saved pair, because the next [connect] finishes pairing.
     */
    fun pair(
        addresses: List<MacAddress>, code: PairingCode, macKeyHash: ByteArray?, me: Greeting, save: (PairedMac) -> Unit,
    ): LinkedMac {
        val (connection, mac) = firstOf(addresses) { address ->
            val connection = requestPairing(address, code) { macKeyHash == null || sha256(it).contentEquals(macKeyHash) }
            connection to PairedMac(connection.macKey.toHexString(), address)
        }
        try {
            save(mac)
            connection.send(message("PAIR_DONE"))
            return greet(connection, mac, me)
        } catch (error: Exception) {
            connection.close()
            throw error
        }
    }

    /** The Mac repeats its answer to the same phone, so a connection lost before it is tried again until the deadline. */
    private fun requestPairing(address: MacAddress, code: PairingCode, trusts: (ByteArray) -> Boolean): LinkConnection {
        var connection = LinkConnection.open(address.host, address.port, phone, trusts)
        val deadline = clockMs() + ANSWER_MS
        while (true) {
            try {
                val request = message("PAIR_REQUEST", LinkBody(proof = proof(code, PairingRole.PHONE, connection).toHexString()))
                connection.send(request)
                val given = connection.answer(request, deadline - clockMs(), "PAIR_ACCEPT").body.proof?.let(::hexOrNull)
                if (given == null || !MessageDigest.isEqual(given, proof(code, PairingRole.MAC, connection))) {
                    throw LinkException(LinkFailure.WRONG_MAC)
                }
                return connection
            } catch (error: Exception) {
                connection.close()
                if ((error as? LinkException)?.failure != LinkFailure.UNREACHABLE) throw error
            }
            connection = reopen(address, trusts, deadline)
        }
    }

    private fun reopen(address: MacAddress, trusts: (ByteArray) -> Boolean, deadline: Long): LinkConnection {
        while (true) {
            Thread.sleep(RETRY_MS)
            if (clockMs() >= deadline) throw LinkException(LinkFailure.UNREACHABLE)
            try {
                val connection = LinkConnection.open(address.host, address.port, phone, trusts)
                if (clockMs() < deadline) return connection
                connection.close()
            } catch (error: LinkException) {
                if (error.failure != LinkFailure.UNREACHABLE) throw error
            }
        }
    }

    fun connect(mac: PairedMac, addresses: List<MacAddress>, me: Greeting): LinkedMac {
        val key = mac.key.hexToByteArray()
        val (connection, address) = firstOf(addresses) { address ->
            LinkConnection.open(address.host, address.port, phone) { it.contentEquals(key) } to address
        }
        return try {
            greet(connection, mac.copy(address = address), me)
        } catch (error: Exception) {
            connection.close()
            throw error
        }
    }

    /** Connects [sync], which works on the main thread, until the connection ends. Returns `true` when the Mac unpaired this phone. */
    fun serve(linked: LinkedMac, sync: PhoneSync, onMain: (() -> Unit) -> Unit): Boolean {
        val connection = linked.connection
        var receive: (LinkMessage) -> Unit = {}
        onMain { receive = sync.connected(linked.greeting, connection::send, connection::close) }
        while (true) {
            val message = try {
                connection.receive(null)
            } catch (_: LinkException) {
                return false
            }
            when {
                message.type == "UNPAIR" && message.v == PROTOCOL_VERSION -> {
                    connection.close()
                    return true
                }
                message.type == "ERROR" -> Unit
                message.type in PhoneSync.TYPES -> onMain { receive(message) }
                else -> connection.send(message("ERROR", LinkBody(reason = "UNKNOWN_TYPE"), message.id))
            }
        }
    }

    fun unpair(connection: LinkConnection) {
        connection.send(message("UNPAIR"))
        connection.close()
    }

    private fun greet(connection: LinkConnection, mac: PairedMac, me: Greeting): LinkedMac {
        val hello = message("HELLO", LinkBody(name = me.name, installation = me.installation, received = me.received))
        connection.send(hello)
        val body = connection.answer(hello, ANSWER_MS, "HELLO").body
        val installation = body.installation?.takeIf { it.length in 1..64 } ?: throw LinkException(LinkFailure.UNREACHABLE)
        return LinkedMac(
            connection, mac.copy(name = body.name, hardwareAddress = body.hardwareAddress ?: mac.hardwareAddress),
            Greeting(body.name.orEmpty(), installation, body.received.orEmpty()),
        )
    }

    private fun LinkConnection.answer(to: LinkMessage, timeoutMs: Long, expected: String): LinkMessage {
        val deadline = clockMs() + timeoutMs
        while (true) {
            val message = receive((deadline - clockMs()).coerceAtLeast(1))
            // The queue does not count sleep, so an answer can still be waiting long after the deadline.
            if (clockMs() >= deadline) throw LinkException(LinkFailure.UNREACHABLE)
            if (message.type == "UNPAIR") throw LinkException(LinkFailure.REFUSED)
            if (message.re != to.id) continue
            throw LinkException(
                when {
                    message.v > PROTOCOL_VERSION -> LinkFailure.PHONE_OUTDATED
                    message.v < PROTOCOL_VERSION -> LinkFailure.MAC_OUTDATED
                    message.type == expected -> return message
                    message.body.reason == "STORAGE" -> LinkFailure.MAC_STORAGE
                    else -> LinkFailure.REFUSED
                },
            )
        }
    }

    private fun <T> firstOf(addresses: List<MacAddress>, attempt: (MacAddress) -> T): T {
        var failure = LinkException(LinkFailure.UNREACHABLE)
        for (address in addresses.distinct()) {
            try {
                return attempt(address)
            } catch (error: LinkException) {
                if (error.failure > failure.failure) failure = error
            }
        }
        throw failure
    }

    private fun proof(code: PairingCode, role: PairingRole, connection: LinkConnection) =
        code.proof(role, connection.macKey, phone.publicKey)

    private fun hexOrNull(text: String) = try {
        text.hexToByteArray()
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val ANSWER_MS = 10_000L
        const val RETRY_MS = 200L

        fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    }
}
