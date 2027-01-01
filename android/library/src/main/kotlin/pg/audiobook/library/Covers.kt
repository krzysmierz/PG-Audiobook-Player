package pg.audiobook.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import pg.audiobook.domain.fileTitle
import pg.audiobook.domain.fold
import pg.audiobook.domain.folderOf

private const val MAX_BYTES = 500_000
private const val MAX_SIDE = 1_000

internal class Cover(val hash: String, val jpeg: ByteArray)

/** Small enough for the other device. Null when the picture cannot be read. */
@OptIn(ExperimentalStdlibApi::class)
internal fun shrinkCover(picture: ByteArray): Cover? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(picture, 0, picture.size, bounds)
    val side = maxOf(bounds.outWidth, bounds.outHeight)
    if (side <= 0) return null
    val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(maxOf(1, side / MAX_SIDE)) }
    val decoded = BitmapFactory.decodeByteArray(picture, 0, picture.size, options) ?: return null
    val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(decoded.width, decoded.height))
    val scaled = Bitmap.createScaledBitmap(
        decoded, maxOf(1, (decoded.width * scale).toInt()), maxOf(1, (decoded.height * scale).toInt()), true,
    )
    val jpeg = listOf(85, 70, 50, 30).firstNotNullOfOrNull { quality ->
        ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray().takeIf { it.size <= MAX_BYTES }
    } ?: return null
    return Cover(MessageDigest.getInstance("SHA-256").digest(jpeg).toHexString(), jpeg)
}

/** A picture beside the files or in the main folder of the book: cover, folder, front, then the name of the book. */
internal fun coverFile(images: List<SourceFile>, bookPath: String, files: List<String>, title: String): SourceFile? {
    val folders = files.map(::folderOf).distinct() + bookPath
    val names = listOf("cover", "folder", "front", fold(title))
    return images.filter { folderOf(it.path) in folders }.mapNotNull { image ->
        names.indexOf(fold(fileTitle(image.path))).takeIf { it >= 0 }?.let { it to image }
    }.minByOrNull { it.first }?.second
}
