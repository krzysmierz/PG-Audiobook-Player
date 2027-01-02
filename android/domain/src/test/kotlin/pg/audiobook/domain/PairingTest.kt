package pg.audiobook.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Serializable
data class CodeCase(val name: String, val input: String, val expected: String?)

@Serializable
data class ProofCase(
    val name: String, val code: String, val macKey: String, val phoneKey: String, val phone: String, val mac: String,
)

@Serializable
data class ExpectedOffer(
    val version: Int,
    val code: String? = null,
    val macKeyHash: String? = null,
    val addresses: List<String>? = null,
    val port: Int? = null,
)

@Serializable
data class OfferCase(val name: String, val text: String, val expected: ExpectedOffer?)

@Serializable
data class PairingCases(val codes: List<CodeCase>, val proofs: List<ProofCase>, val offers: List<OfferCase>)

@OptIn(ExperimentalStdlibApi::class)
class PairingTest {
    @Test
    fun pairingMatchesSharedCases() {
        val cases = Json.decodeFromString<PairingCases>(File(System.getProperty("sharedCases"), "pairing.json").readText())
        assertTrue(cases.codes.isNotEmpty() && cases.proofs.isNotEmpty() && cases.offers.isNotEmpty())
        cases.codes.forEach { assertEquals(it.expected, PairingCode.parse(it.input)?.characters, it.name) }
        cases.proofs.forEach {
            val code = assertNotNull(PairingCode.parse(it.code))
            val keys = it.macKey.hexToByteArray() to it.phoneKey.hexToByteArray()
            assertContentEquals(it.phone.hexToByteArray(), code.proof(PairingRole.PHONE, keys.first, keys.second), it.name)
            assertContentEquals(it.mac.hexToByteArray(), code.proof(PairingRole.MAC, keys.first, keys.second), it.name)
        }
        cases.offers.forEach {
            val found = when (val link = parsePairingLink(it.text)) {
                is PairingLink.Offer -> ExpectedOffer(
                    PROTOCOL_VERSION, link.code.characters, link.macKeyHash.toHexString(), link.addresses, link.port,
                )
                is PairingLink.OtherVersion -> ExpectedOffer(link.version)
                null -> null
            }
            assertEquals(it.expected, found, it.name)
        }
    }
}
