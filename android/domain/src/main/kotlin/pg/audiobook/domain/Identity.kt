package pg.audiobook.domain

import java.security.MessageDigest

/** Identity of a local copy: SHA-256 of its file hashes in order. Null until every file has been hashed. */
fun copyFingerprint(hashes: List<String?>): String? = digest(hashes)

/** Identity of an edition: the same for the same files in any order. */
fun editionUid(hashes: List<String?>): String? = if (null in hashes) null else digest(hashes.filterNotNull().sorted())

@OptIn(ExperimentalStdlibApi::class)
private fun digest(hashes: List<String?>): String? {
    if (hashes.isEmpty() || null in hashes) return null
    return MessageDigest.getInstance("SHA-256").digest(hashes.joinToString("\n").encodeToByteArray()).toHexString()
}
