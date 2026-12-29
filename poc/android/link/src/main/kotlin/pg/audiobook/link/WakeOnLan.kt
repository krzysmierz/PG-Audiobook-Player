package pg.audiobook.link

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/** Asks a sleeping Mac to wake. Nobody confirms such a packet, so only a connection tells whether it worked. Blocking. */
fun sendMagicPacket(host: String, hardwareAddress: String) {
    try {
        val payload = magicPacket(hardwareAddress) ?: return
        val broadcasts = NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.toList()
        DatagramSocket().use { socket ->
            for (address in broadcasts + InetAddress.getByName(host)) {
                try {
                    socket.send(DatagramPacket(payload, payload.size, address, 9))
                } catch (_: IOException) {
                    // One of the networks may be down, and the others can still reach the Mac.
                }
            }
        }
    } catch (_: IOException) {
    }
}

internal fun magicPacket(hardwareAddress: String): ByteArray? {
    val address = hardwareAddress.split(":", "-").map { it.toIntOrNull(16)?.takeIf { byte -> byte in 0..255 }?.toByte() ?: return null }
    if (address.size != 6) return null
    return ByteArray(6) { -1 } + List(16) { address }.flatten()
}
