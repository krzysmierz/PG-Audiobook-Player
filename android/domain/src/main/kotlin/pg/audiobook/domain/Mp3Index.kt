package pg.audiobook.domain

import java.nio.ByteBuffer

private const val POINT_STEP = 32
private const val PREROLL_FRAMES = 10

/** Contiguous frames starting at [offset]. A file has more than one run only when it holds damaged or foreign bytes. */
data class FrameRun(val frame: Int, val offset: Int)

/**
 * Time reference for one MP3 file, the same on both platforms (D-13). Time is the number of preceding frames,
 * without trimming the encoder delay, so [declaredFrames] from a Xing or VBRI header never changes it.
 */
class Mp3Index(
    val sampleRate: Int,
    val samplesPerFrame: Int,
    val frames: Int,
    val declaredFrames: Long?,
    val runs: List<FrameRun>,
    private val pointOffsets: IntArray,
) {
    val durationMs: Long = (frames.toLong() * samplesPerFrame * 1000 + sampleRate / 2) / sampleRate

    fun frameTimeUs(frame: Int): Long = frame.toLong() * samplesPerFrame * 1_000_000 / sampleRate

    /**
     * Where to start reading to decode [timeUs] correctly. Frames can use data from the ones before them,
     * so the point lies at least [PREROLL_FRAMES] earlier. The decoded frames before the target must be dropped.
     */
    fun seekPoint(timeUs: Long): FrameRun {
        val target = (timeUs * sampleRate / (samplesPerFrame * 1_000_000L)).coerceIn(0, frames - 1L).toInt()
        return point(maxOf(0, target - PREROLL_FRAMES) / POINT_STEP)
    }

    /** The point returned by [seekPoint] for this offset, or the start of the file. */
    fun pointAt(offset: Long): FrameRun {
        val found = pointOffsets.binarySearch(offset.toInt())
        return point(maxOf(0, found))
    }

    private fun point(index: Int) = FrameRun(index * POINT_STEP, pointOffsets[index])
}

private class FrameHeader(val stream: Int, val sampleRate: Int, val samplesPerFrame: Int, val size: Int, val infoOffset: Int)

private val sampleRates = intArrayOf(44_100, 48_000, 32_000)
private val bitratesMpeg1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
private val bitratesMpeg2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

/** A first frame further into the file means some other format. */
private const val START_LIMIT = 64 * 1024

/**
 * Null when the data is not MPEG Layer III audio or changes its sample rate, so one frame number cannot mean one time.
 * Reads every frame header, never the declared length.
 */
fun indexMp3(data: ByteBuffer): Mp3Index? = Mp3Parser(data).parse()

private class Mp3Parser(private val data: ByteBuffer) {
    private val end = data.limit()

    fun parse(): Mp3Index? {
        // Sound inside WAV and MP4 can look like MP3 frames.
        if (matches(0, "RIFF") || matches(0, "RF64") || matches(4, "ftyp")) return null
        val afterTags = skipId3()
        var at = findFrame(afterTags, minOf(end.toLong(), afterTags.toLong() + START_LIMIT).toInt()) ?: return null
        val first = header(at)!!
        val info = infoFrame(at, first)
        if (info != null) at += first.size

        val runs = mutableListOf<FrameRun>()
        val points = IntList()
        var frames = 0
        var expected = -1
        while (true) {
            val header = header(at)?.takeIf { it.stream == first.stream }
            if (header == null) {
                at = findFrame(at, end) ?: break
                if (header(at)?.stream != first.stream) return null
                continue
            }
            if (header.size > end - at) break
            if (at != expected) runs += FrameRun(frames, at)
            if (frames % POINT_STEP == 0) points.add(at)
            frames++
            at += header.size
            expected = at
        }
        if (frames == 0) return null
        return Mp3Index(first.sampleRate, first.samplesPerFrame, frames, info?.frames, runs, points.toArray())
    }

    private fun skipId3(): Int {
        var at = 0
        while (end - at >= 10 && matches(at, "ID3")) {
            val size = (6..9).fold(0) { sum, i -> (sum shl 7) or (byte(at + i) and 0x7F) }
            val footer = if (byte(at + 5) and 0x10 != 0) 10 else 0
            at = minOf(end.toLong(), at + 10L + size + footer).toInt()
        }
        return at
    }

    /** Two matching headers in a row, because a single one also occurs in ordinary data. */
    private fun findFrame(from: Int, limit: Int): Int? = (from until limit).firstOrNull { at ->
        val found = header(at) ?: return@firstOrNull false
        found.size < end - at && header(at + found.size)?.stream == found.stream
    }

    private fun header(at: Int): FrameHeader? {
        if (at < 0 || end - at < 4 || byte(at) != 0xFF) return null
        val second = byte(at + 1)
        val third = byte(at + 2)
        val version = (second shr 3) and 3
        val rateIndex = (third shr 2) and 3
        val bitrateIndex = third shr 4
        // Layer III only. Index 0 is a free bitrate, whose frame size the header does not tell.
        if (second and 0xE0 != 0xE0 || version == 1 || (second shr 1) and 3 != 1) return null
        if (rateIndex == 3 || bitrateIndex == 0 || bitrateIndex == 15) return null
        val mpeg1 = version == 3
        val sampleRate = sampleRates[rateIndex] shr (if (mpeg1) 0 else if (version == 2) 1 else 2)
        val bitrate = (if (mpeg1) bitratesMpeg1 else bitratesMpeg2)[bitrateIndex] * 1000
        val samples = if (mpeg1) 1152 else 576
        val mono = byte(at + 3) shr 6 == 3
        val sideInfo = if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        return FrameHeader(
            stream = version shl 2 or rateIndex,
            sampleRate = sampleRate,
            samplesPerFrame = samples,
            size = samples / 8 * bitrate / sampleRate + ((third shr 1) and 1),
            infoOffset = 4 + sideInfo,
        )
    }

    private class Info(val frames: Long?)

    /**
     * The first frame can hold a Xing, Info or VBRI table instead of sound.
     * LAME writes it at the same offset with and without a checksum.
     */
    private fun infoFrame(at: Int, header: FrameHeader): Info? {
        val xing = at + header.infoOffset
        val vbri = at + 36
        return when {
            matches(xing, "Xing") || matches(xing, "Info") ->
                Info(if (int(xing + 4)?.and(1) == 1L) int(xing + 8) else null)
            matches(vbri, "VBRI") -> Info(int(vbri + 14))
            else -> null
        }
    }

    private fun matches(at: Int, text: String) =
        text.length <= end - at && text.indices.all { byte(at + it) == text[it].code }

    private fun int(at: Int): Long? =
        if (end - at < 4) null else (0..3).fold(0L) { sum, i -> (sum shl 8) or byte(at + i).toLong() }

    private fun byte(at: Int) = data.get(at).toInt() and 0xFF
}

private class IntList {
    private var values = IntArray(256)
    private var size = 0

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun toArray() = values.copyOf(size)
}
