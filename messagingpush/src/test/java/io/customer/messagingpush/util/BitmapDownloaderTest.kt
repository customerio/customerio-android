package io.customer.messagingpush.util

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BitmapDownloaderTest : IntegrationTest() {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun download_whenCompressedImageHasLargeDimensions_thenDecodesToTargetSize() {
        val image = compressedImage()
        val file = temporaryFolder.newFile("large.png").apply { writeBytes(image) }

        val result = BitmapDownloader.download(file.toURI().toURL().toString(), 128, 128)

        assertEquals(128, result?.width)
        assertEquals(128, result?.height)
    }

    @Test
    fun decodeSampled_whenSourceIsSlightlyLarger_thenKeepsEnoughDetailToScaleDown() {
        val result = BitmapDownloader.decodeSampled(compressedImage(512, 512), 192, 192)

        assertEquals(192, result?.width)
        assertEquals(192, result?.height)
    }

    @Test
    fun decodeSampled_whenImageIsWide_thenPreservesAspectRatio() {
        val result = BitmapDownloader.decodeSampled(compressedImage(1200, 600), 1080, 1920)

        assertEquals(1080, result?.width)
        assertEquals(540, result?.height)
    }

    @Test
    fun decodeSampled_whenPanoramicLogoIsCenterCropped_thenKeepsSquareDetailWithinTarget() {
        // Robolectric's region decoder models output dimensions but does not decode pixels.
        val result = BitmapDownloader.decodeSampled(compressedImage(4096, 64), 64, 64, centerCrop = true)

        assertEquals(64, result?.width)
        assertEquals(64, result?.height)
    }

    @Test
    fun cropCenter_whenImageIsWiderThanSquareTarget_thenKeepsCenterPixelsAndSourceBitmap() {
        val source = Bitmap.createBitmap(256, 128, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.RED)
        Canvas(source).drawRect(64f, 0f, 192f, 128f, Paint().apply { color = Color.BLUE })

        val result = BitmapDownloader.cropCenter(source, 64, 64)

        assertEquals(64, result.width)
        assertEquals(64, result.height)
        assertEquals(Color.BLUE, result.getPixel(0, 0))
        assertEquals(Color.BLUE, result.getPixel(63, 63))
        org.junit.Assert.assertFalse(source.isRecycled)
    }

    @Test
    fun cropCenter_whenSmallImageIsTallerThanTarget_thenKeepsTheMiddleBandWithoutUpscaling() {
        val source = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.RED)
        Canvas(source).drawRect(0f, 100f, 400f, 300f, Paint().apply { color = Color.BLUE })

        val result = BitmapDownloader.cropCenter(source, 960, 480)

        assertEquals(400, result.width)
        assertEquals(200, result.height)
        assertEquals(Color.BLUE, result.getPixel(0, 0))
        assertEquals(Color.BLUE, result.getPixel(399, 199))
    }

    @Test
    fun decodeSampled_whenLogoIsTall_thenCenterCropsToSquare() {
        val result = BitmapDownloader.decodeSampled(compressedImage(128, 1024), 64, 64, centerCrop = true)

        assertEquals(64, result?.width)
        assertEquals(64, result?.height)
    }

    @Suppress("DEPRECATION")
    @Test
    fun decodeSampled_whenRegionDecoderRejectsFormat_thenKeepsShortSideDetailInFallback() {
        mockkStatic(BitmapRegionDecoder::class)
        try {
            every { BitmapRegionDecoder.newInstance(any<ByteArray>(), any(), any(), any()) } throws IOException("Unsupported format")

            val result = BitmapDownloader.decodeSampled(compressedImage(1024, 256), 192, 192, centerCrop = true)

            assertEquals(192, result?.width)
            assertEquals(192, result?.height)
            assertEquals(Color.BLUE, result?.getPixel(0, 0))
        } finally {
            unmockkStatic(BitmapRegionDecoder::class)
        }
    }

    @Test
    fun calculateCropSampleSize_whenImageHasExtremeAspectRatio_thenBoundsDecodedPixels() {
        val sample = BitmapDownloader.calculateCropSampleSize(50_000, 1000, 192, 192)
        val width = (50_000L + sample - 1) / sample
        val height = (1000L + sample - 1) / sample

        org.junit.Assert.assertTrue(width * height <= 1_048_576)
    }

    @Test
    fun downloadToFile_whenItStartsAfterTheDeadline_thenLeavesTheFileAsItIs() {
        val file = temporaryFolder.newFile("card-0").apply { writeText("a later download's image") }

        val downloaded = BitmapDownloader.downloadToFile("https://example.com/card.png", file, deadline = System.nanoTime() - 1)

        assertEquals(false, downloaded)
        assertEquals("a later download's image", file.readText())
    }

    @Test
    fun decodeFile_whenCachedImageIsFullSize_thenDecodesToTargetSize() {
        val file = temporaryFolder.newFile("cached.png").apply { writeBytes(compressedImage()) }

        val result = BitmapDownloader.decodeFile(file, 64, 64)

        assertEquals(64, result?.width)
        assertEquals(64, result?.height)
    }

    @Test
    fun decodeFile_whenSquareImageIsCenterCropped_thenFillsTheTwoByOneTarget() {
        val result = BitmapDownloader.decodeFile(imageFile(1080, 1080), 960, 480, centerCrop = true)

        assertEquals(960, result?.width)
        assertEquals(480, result?.height)
    }

    @Test
    fun decodeFile_whenPortraitImageIsCenterCropped_thenFillsTheTwoByOneTarget() {
        val result = BitmapDownloader.decodeFile(imageFile(1080, 1920), 960, 480, centerCrop = true)

        assertEquals(960, result?.width)
        assertEquals(480, result?.height)
    }

    @Test
    fun decodeFile_whenWideImageIsCenterCropped_thenFillsTheTwoByOneTarget() {
        val result = BitmapDownloader.decodeFile(imageFile(3000, 1000), 960, 480, centerCrop = true)

        assertEquals(960, result?.width)
        assertEquals(480, result?.height)
    }

    @Test
    fun decodeFile_whenTwoByOneImageIsCenterCropped_thenMatchesThePlainDecode() {
        val file = imageFile(1920, 960)

        val cropped = BitmapDownloader.decodeFile(file, 960, 480, centerCrop = true)
        val plain = BitmapDownloader.decodeFile(file, 960, 480)

        assertEquals(960, cropped?.width)
        assertEquals(480, cropped?.height)
        assertEquals(plain?.width, cropped?.width)
        assertEquals(plain?.height, cropped?.height)
    }

    @Test
    fun decodeFile_whenAnyShapeIsCenterCropped_thenNeverExceedsTheTarget() {
        val shapes = listOf(1 to 1, 959 to 481, 961 to 479, 1001 to 1000, 1919 to 961, 4096 to 64, 64 to 4096)

        shapes.forEach { (width, height) ->
            val result = BitmapDownloader.decodeFile(imageFile(width, height), 960, 480, centerCrop = true)

            org.junit.Assert.assertTrue(
                "$width x $height decoded to ${result?.width} x ${result?.height}",
                result != null && result.width <= 960 && result.height <= 480
            )
        }
    }

    @Test
    fun download_whenEncodedImageExceedsLimit_thenSkipsImage() {
        val file = temporaryFolder.newFile("oversized.png").apply {
            writeBytes(ByteArray(5 * 1024 * 1024 + 1))
        }

        val result = BitmapDownloader.download(file.toURI().toURL().toString(), 256, 256)

        assertNull(result)
    }

    @Test
    fun download_whenChunkedResponseExceedsLimit_thenSkipsImage() {
        val server = ServerSocket(0)
        val writer = thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                    val chunk = ByteArray(8 * 1024)
                    repeat(641) {
                        output.write("2000\r\n".toByteArray())
                        output.write(chunk)
                        output.write("\r\n".toByteArray())
                    }
                    output.write("0\r\n\r\n".toByteArray())
                }
            } catch (_: IOException) {
                // The client closes the connection after rejecting the oversized response.
            }
        }

        try {
            val result = BitmapDownloader.download(
                "http://127.0.0.1:${server.localPort}/image",
                256,
                256
            )

            assertNull(result)
        } finally {
            server.close()
            writer.join(1_000)
        }
    }

    private fun imageFile(width: Int, height: Int) =
        temporaryFolder.newFile().apply { writeBytes(compressedImage(width, height)) }

    private fun compressedImage(width: Int = 1024, height: Int = 1024): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        return output.toByteArray()
    }
}
