package pg.audiobook.domain

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val PROTOCOL_VERSION = 1

enum class PairingRole(val id: String) { PHONE("phone"), MAC("mac") }

/** One-time secret of 60 bits, written as 12 characters without the easily confused I, L, O and U. */
@JvmInline
value class PairingCode private constructor(val characters: String) {
    /** Both keys come from the TLS connection in use, so a man in the middle cannot reuse a proof. */
    fun proof(role: PairingRole, macKey: ByteArray, phoneKey: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(characters.toByteArray(), algorithm))
        update("pg-pair-1|${role.id}|".toByteArray())
        update(macKey)
        doFinal(phoneKey)
    }

    companion object {
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        fun parse(input: String): PairingCode? = input.uppercase().filterNot { it == '-' || it == ' ' }
            .map { if (it == 'O') '0' else if (it == 'I' || it == 'L') '1' else it }.joinToString("")
            .takeIf { it.length == 12 && it.all(ALPHABET::contains) }?.let(::PairingCode)
    }
}

sealed interface PairingLink {
    /** [macKeyHash] is the SHA-256 of the Mac's public key. */
    class Offer(val code: PairingCode, val macKeyHash: ByteArray, val addresses: List<String>, val port: Int) : PairingLink

    data class OtherVersion(val version: Int) : PairingLink
}

/** Reads the text of a QR code. `null` means a code of another app or a damaged one. */
fun parsePairingLink(text: String): PairingLink? {
    val fields = text.takeIf { it.startsWith(LINK_PREFIX) }?.removePrefix(LINK_PREFIX)?.split("&")
        ?.associate { it.substringBefore("=") to it.substringAfter("=", "") } ?: return null
    val version = fields["v"]?.toIntOrNull() ?: return null
    if (version != PROTOCOL_VERSION) return PairingLink.OtherVersion(version)
    val hash = try {
        Base64.getUrlDecoder().decode(fields["k"].orEmpty())
    } catch (_: IllegalArgumentException) {
        return null
    }
    val addresses = fields["a"].orEmpty().split(",")
    return PairingLink.Offer(
        code = fields["s"]?.let(PairingCode::parse) ?: return null,
        macKeyHash = hash.takeIf { it.size == 32 } ?: return null,
        addresses = addresses.takeIf { it.all(::isIpv4Address) } ?: return null,
        port = fields["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null,
    )
}

/** Accepts only a literal address, so opening it never asks a name server. The Mac shows only IPv4. */
fun isIpv4Address(text: String): Boolean = text.split(".").let { parts ->
    parts.size == 4 && parts.all { part -> part.toIntOrNull()?.takeIf { it in 0..255 }?.toString() == part }
}

private const val LINK_PREFIX = "pgaudiobook:pair?"
