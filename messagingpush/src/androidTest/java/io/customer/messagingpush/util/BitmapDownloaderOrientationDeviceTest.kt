package io.customer.messagingpush.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Center crops through the device's region decoder, which Robolectric doesn't decode pixels for. */
@RunWith(AndroidJUnit4::class)
class BitmapDownloaderOrientationDeviceTest {

    @Test
    fun decodeSampled_givenSidewaysPhotoAndCenterCrop_expectUprightSquareFromRegionDecoder() {
        // The region decoder returns the stored 256 px center square at the 160 px target. The full-image fallback would
        // give 128 px, since its pixel budget halves an 8192 px wide image.
        val result = BitmapDownloader.decodeSampled(sidewaysPhoto(), 160, 160, centerCrop = true)

        assertEquals(160, result?.width)
        assertEquals(160, result?.height)
        result!!
        // Orientation 6 turns the stored red, green / blue, white quadrants to blue, red / white, green.
        assertEquals(
            listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN),
            listOf(40 to 40, 120 to 40, 40 to 120, 120 to 120).map { (x, y) -> colorAt(result, x, y) }
        )
        // The black bands either side of the square are cropped away.
        listOf(2 to 80, 157 to 80, 80 to 2, 80 to 157).forEach { (x, y) ->
            assertNotEquals("at $x, $y", Color.BLACK, colorAt(result, x, y))
        }
    }

    @Test
    fun decodeFile_givenSidewaysPhotoAndCarouselCardCrop_expectUprightTwoByOneFromRegionDecoder() {
        // A carousel card is a 2:1 crop of a downloaded file. The region decoder cuts the middle 128 x 256 of the stored
        // square and scales it to 80 x 160 before the turn. The full-image fallback would give 128 x 64.
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("sideways", ".jpg", cacheDir).apply { writeBytes(sidewaysPhoto()) }
        try {
            val result = BitmapDownloader.decodeFile(file, 160, 80, centerCrop = true)

            assertEquals(160, result?.width)
            assertEquals(80, result?.height)
            result!!
            assertEquals(
                listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN),
                listOf(40 to 20, 120 to 20, 40 to 60, 120 to 60).map { (x, y) -> colorAt(result, x, y) }
            )
            // The crop lies inside the square, so no black band shows.
            listOf(2 to 40, 157 to 40, 80 to 2, 80 to 77).forEach { (x, y) ->
                assertNotEquals("at $x, $y", Color.BLACK, colorAt(result, x, y))
            }
        } finally {
            file.delete()
        }
    }

    /**
     * An 8192 x 256 JPEG, black but for a 256 px center square of red, green, blue and white quadrants, tagged with EXIF
     * orientation 6.
     */
    private fun sidewaysPhoto(): ByteArray {
        val bitmap = Bitmap.createBitmap(8192, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        val canvas = Canvas(bitmap)
        listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE).forEachIndexed { index, color ->
            val left = 3968f + (index % 2) * 128
            val top = (index / 2) * 128f
            canvas.drawRect(left, top, left + 128, top + 128, Paint().apply { this.color = color })
        }
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output)
        bitmap.recycle()
        val jpeg = output.toByteArray()
        // An APP1 segment after the start-of-image marker: the Exif header, then a big-endian TIFF header and one
        // directory holding only the orientation tag.
        val exif = "Exif".toByteArray() + byteArrayOf(0, 0) + ByteBuffer.allocate(26)
            .put("MM".toByteArray()).putShort(42).putInt(8)
            .putShort(1)
            .putShort(0x0112).putShort(3).putInt(1).putShort(6).putShort(0)
            .putInt(0)
            .array()
        val segment = byteArrayOf(0xFF.toByte(), 0xE1.toByte()) + ByteBuffer.allocate(2).putShort((exif.size + 2).toShort()).array() + exif
        return jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)
    }

    /** The fixture color nearest to the pixel, since JPEG doesn't keep exact colors. */
    private fun colorAt(bitmap: Bitmap, x: Int, y: Int): Int {
        val pixel = bitmap.getPixel(x, y)
        return listOf(Color.BLACK, Color.RED, Color.GREEN, Color.BLUE, Color.WHITE).minBy { color ->
            val red = Color.red(pixel) - Color.red(color)
            val green = Color.green(pixel) - Color.green(color)
            val blue = Color.blue(pixel) - Color.blue(color)
            red * red + green * green + blue * blue
        }
    }
}
