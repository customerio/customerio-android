package io.customer.messagingpush.testutils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * A 2:1 image as a camera would store it: black bands on the left and right quarters, and a center square of four
 * colored quadrants (red top left, green top right, blue bottom left, white bottom right), which no turn or mirror maps
 * onto itself. [orientation] adds an EXIF orientation tag, and [declaredThumbnailLength] a thumbnail entry of that length.
 */
internal fun orientedImage(
    width: Int,
    orientation: Int? = null,
    format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
    declaredThumbnailLength: Int? = null
): ByteArray {
    val height = width / 2
    val quadrant = height / 2
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.BLACK)
    val canvas = Canvas(bitmap)
    listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE).forEachIndexed { index, color ->
        val left = quadrant + (index % 2) * quadrant
        val top = (index / 2) * quadrant
        canvas.drawRect(
            left.toFloat(),
            top.toFloat(),
            (left + quadrant).toFloat(),
            (top + quadrant).toFloat(),
            Paint().apply { this.color = color }
        )
    }
    val output = ByteArrayOutputStream()
    bitmap.compress(format, 100, output)
    bitmap.recycle()
    val image = output.toByteArray()
    if (orientation == null) return image
    val tiff = exifTiff(orientation, declaredThumbnailLength)
    return when (format) {
        Bitmap.CompressFormat.JPEG -> {
            // An APP1 segment right after the start-of-image marker.
            val segment = byteArrayOf(0xFF.toByte(), 0xE1.toByte()) +
                ByteBuffer.allocate(2).putShort((EXIF_HEADER.size + 2 + tiff.size).toShort()).array() +
                EXIF_HEADER + tiff
            image.copyOfRange(0, 2) + segment + image.copyOfRange(2, image.size)
        }
        Bitmap.CompressFormat.PNG -> {
            // An eXIf chunk right after the 8-byte signature and the 25-byte IHDR chunk.
            val typeAndData = "eXIf".toByteArray() + tiff
            val crc = CRC32().apply { update(typeAndData) }.value.toInt()
            val chunk = ByteBuffer.allocate(4).putInt(tiff.size).array() + typeAndData +
                ByteBuffer.allocate(4).putInt(crc).array()
            image.copyOfRange(0, 33) + chunk + image.copyOfRange(33, image.size)
        }
        Bitmap.CompressFormat.WEBP_LOSSLESS -> {
            // The encoder writes the extended layout, so its VP8X header gets the EXIF flag and an EXIF chunk goes last.
            val body = image.copyOfRange(12, image.size)
            check(String(body, 0, 4) == "VP8X") { "Expected the extended WebP layout" }
            body[8] = (body[8].toInt() or 0x08).toByte()
            val exif = littleEndian(8).put("EXIF".toByteArray()).putInt(tiff.size).array() + tiff +
                ByteArray(tiff.size % 2)
            val chunks = body + exif
            littleEndian(12).put("RIFF".toByteArray()).putInt(4 + chunks.size).put("WEBP".toByteArray()).array() + chunks
        }
        else -> error("Unsupported fixture format $format")
    }
}

/** The colors at the centers of the four quadrants of the image's center square: top left, top right, bottom left, bottom right. */
internal fun Bitmap.centerQuadrants(): List<Int> {
    val side = minOf(width, height)
    val left = (width - side) / 2
    val top = (height - side) / 2
    val near = side / 4
    val far = side * 3 / 4
    return listOf(
        fixtureColorAt(left + near, top + near),
        fixtureColorAt(left + far, top + near),
        fixtureColorAt(left + near, top + far),
        fixtureColorAt(left + far, top + far)
    )
}

/** The fixture color nearest to the pixel at [x], [y], since JPEG doesn't keep exact colors. */
internal fun Bitmap.fixtureColorAt(x: Int, y: Int): Int {
    val pixel = getPixel(x, y)
    return listOf(Color.BLACK, Color.RED, Color.GREEN, Color.BLUE, Color.WHITE).minBy { color ->
        val red = Color.red(pixel) - Color.red(color)
        val green = Color.green(pixel) - Color.green(color)
        val blue = Color.blue(pixel) - Color.blue(color)
        red * red + green * green + blue * blue
    }
}

private val EXIF_HEADER = "Exif".toByteArray() + byteArrayOf(0, 0)

/**
 * A big-endian TIFF header and a directory holding only the orientation tag, followed by a thumbnail directory when
 * [thumbnailLength] is set.
 */
private fun exifTiff(orientation: Int, thumbnailLength: Int?): ByteArray {
    val tiff = ByteBuffer.allocate(if (thumbnailLength == null) 26 else 56)
        .put("MM".toByteArray()).putShort(42).putInt(8)
        .putShort(1)
        .putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
        .putInt(if (thumbnailLength == null) 0 else 26)
    if (thumbnailLength != null) {
        tiff.putShort(2)
            .putShort(0x0201).putShort(4).putInt(1).putInt(8)
            .putShort(0x0202).putShort(4).putInt(1).putInt(thumbnailLength)
            .putInt(0)
    }
    return tiff.array()
}

private fun littleEndian(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
