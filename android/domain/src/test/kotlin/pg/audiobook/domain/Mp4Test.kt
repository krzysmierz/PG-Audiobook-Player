package pg.audiobook.domain

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class Mp4Test {
    private val start = part("ftyp", 8)

    private fun part(type: String, content: Int, declared: Int = content + 8) =
        ByteBuffer.allocate(content + 8).putInt(declared).put(type.toByteArray()).array()

    private fun longPart(type: String, content: Int) =
        ByteBuffer.allocate(content + 16).putInt(1).put(type.toByteArray()).putLong(content + 16L).array()

    private fun isCut(data: ByteArray) = isCutMp4(data.size.toLong()) { offset, count ->
        data.copyOfRange(offset.toInt(), minOf(data.size, offset.toInt() + count))
    }

    @Test
    fun `only missing sound makes a file cut`() {
        val whole = start + part("moov", 20) + part("mdat", 100)
        assertEquals(false, isCut(whole))
        assertEquals(true, isCut(whole.copyOf(whole.size - 1)))
        assertEquals(true, isCut(start + longPart("mdat", 100).copyOf(60)))
        assertEquals(true, isCut(start + longPart("mdat", 100).copyOf(12)))
        assertEquals(false, isCut(start + longPart("mdat", 100)))
        assertEquals(false, isCut(start + part("mdat", 100, declared = 0)))
        // Foreign bytes after the sound, such as an old tag.
        assertEquals(false, isCut(whole + "TAGtytuł i autor nagrania".toByteArray()))
        assertEquals(false, isCut("RIFF".toByteArray() + ByteArray(100) { 127 }))
    }
}
