package pg.audiobook.domain

import java.nio.ByteBuffer

/**
 * An unfinished copy of an M4B says its full length. Every part of the file starts with its size, so a cut in the part
 * with the sound shows without reading the sound. `false` for other formats. [read] gives up to this many bytes.
 */
fun isCutMp4(size: Long, read: (offset: Long, count: Int) -> ByteArray): Boolean {
    var at = 0L
    while (size - at >= 8) {
        val header = read(at, minOf(16, size - at).toInt())
        if (header.size < 8) return false
        val type = header.decodeToString(4, 8)
        if (at == 0L && type != "ftyp") return false
        val numbers = ByteBuffer.wrap(header)
        val short = numbers.getInt(0).toUInt().toLong()
        // The size that does not fit in the first number follows the type.
        val part = if (short != 1L) short else if (header.size < 16) return type == "mdat" else numbers.getLong(8)
        // The last part can go on to the end of the file without saying its size.
        if (part < 8) return false
        if (part > size - at) return type == "mdat"
        at += part
    }
    return false
}
