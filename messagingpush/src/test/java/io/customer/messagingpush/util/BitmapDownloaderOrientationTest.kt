package io.customer.messagingpush.util

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Color.BLACK
import android.graphics.Color.BLUE
import android.graphics.Color.GREEN
import android.graphics.Color.RED
import android.graphics.Color.WHITE
import io.customer.messagingpush.testutils.centerQuadrants
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.messagingpush.testutils.fixtureColorAt
import io.customer.messagingpush.testutils.orientedImage
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BitmapDownloaderOrientationTest : IntegrationTest() {

    @Test
    fun decodeSampled_givenEachExifOrientation_expectUprightImageFittedToTarget() {
        for ((orientation, upright) in UPRIGHT_QUADRANTS) {
            val result = BitmapDownloader.decodeSampled(orientedImage(960, orientation), 200, 400)
            val case = "orientation $orientation"

            // Sized on the upright image: a portrait one keeps 200 x 400 instead of a 4x-sampled 120 x 240.
            val tall = orientation in 5..8
            assertEquals(case, 200, result?.width)
            assertEquals(case, if (tall) 400 else 100, result?.height)
            result!!
            assertEquals(case, upright, result.centerQuadrants())
            val bands = if (tall) {
                listOf(result.fixtureColorAt(100, 25), result.fixtureColorAt(100, 375))
            } else {
                listOf(result.fixtureColorAt(25, 50), result.fixtureColorAt(175, 50))
            }
            assertEquals(case, listOf(BLACK, BLACK), bands)

            // The large icon is cut from the upright picture.
            val icon = BitmapDownloader.cropCenter(result, 64, 64)
            assertEquals(case, upright, icon.centerQuadrants())
            assertNoBandsAtEdges(case, icon)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun decodeSampled_givenEachExifOrientationAndCenterCrop_expectUprightSquare() {
        // Robolectric's region decoder returns blank pixels, so this checks the pixels of the full-decode fallback.
        mockkStatic(BitmapRegionDecoder::class)
        try {
            every { BitmapRegionDecoder.newInstance(any<ByteArray>(), any(), any(), any()) } throws IOException("Unsupported format")
            for ((orientation, upright) in UPRIGHT_QUADRANTS) {
                val result = BitmapDownloader.decodeSampled(orientedImage(480, orientation), 64, 64, centerCrop = true)
                val case = "orientation $orientation"

                assertEquals(case, 64, result?.width)
                assertEquals(case, 64, result?.height)
                result!!
                assertEquals(case, upright, result.centerQuadrants())
                assertNoBandsAtEdges(case, result)
            }
        } finally {
            unmockkStatic(BitmapRegionDecoder::class)
        }
    }

    @Test
    fun decodeSampled_givenPngWithExifOrientation_expectUprightImage() {
        for ((orientation, upright) in UPRIGHT_QUADRANTS.filter { (orientation, _) -> orientation == 6 || orientation == 7 }) {
            val result = BitmapDownloader.decodeSampled(orientedImage(960, orientation, Bitmap.CompressFormat.PNG), 200, 400)
            val case = "orientation $orientation"

            assertEquals(case, 200, result?.width)
            assertEquals(case, 400, result?.height)
            assertEquals(case, upright, result?.centerQuadrants())
        }
    }

    @Test
    fun decodeSampled_givenWebpWithExifOrientation_expectImageAsStored() {
        // As on iOS, which doesn't attach WebP to a notification, and Chrome, which doesn't turn it.
        val webp = orientedImage(960, orientation = 6, format = Bitmap.CompressFormat.WEBP_LOSSLESS)

        val result = BitmapDownloader.decodeSampled(webp, 200, 400)

        assertEquals(200, result?.width)
        assertEquals(100, result?.height)
        assertEquals(listOf(RED, GREEN, BLUE, WHITE), result?.centerQuadrants())
    }

    @Test
    fun decodeSampled_givenExifDeclaringAThumbnailTooLargeToAllocate_expectImageStillShows() {
        val jpeg = orientedImage(960, orientation = 6, declaredThumbnailLength = Int.MAX_VALUE)

        val result = BitmapDownloader.decodeSampled(jpeg, 200, 400)

        // Upright if the tag could still be read, as stored otherwise.
        assertEquals(200, result?.width)
        assertTrue(result?.height in setOf(100, 400))
    }

    @Test
    fun decodeSampled_givenTurnRunsOutOfMemoryAndStoredImageFits_expectImageAsStored() {
        // The stub is `apply`'s out-of-memory result: the input bitmap, unturned.
        mockkObject(ImageOrientation)
        try {
            every { ImageOrientation.apply(any(), any()) } answers { firstArg<Bitmap>() }

            // Mirrors and a half turn keep the stored size, so the stored image still fits, as before the turn existed.
            for (orientation in listOf(2, 3, 4)) {
                val result = BitmapDownloader.decodeSampled(orientedImage(960, orientation), 200, 400)
                val case = "orientation $orientation"
                assertEquals(case, 200, result?.width)
                assertEquals(case, 100, result?.height)
                assertEquals(case, listOf(RED, GREEN, BLUE, WHITE), result?.centerQuadrants())
            }
            // So does a square crop, whichever way the photo is stored.
            val square = BitmapDownloader.decodeSampled(orientedImage(960, orientation = 6), 160, 160, centerCrop = true)
            assertEquals(160, square?.width)
            assertEquals(160, square?.height)
        } finally {
            unmockkObject(ImageOrientation)
        }
    }

    private fun assertNoBandsAtEdges(case: String, square: Bitmap) {
        val middle = square.width / 2
        val last = square.width - 3
        listOf(2 to middle, last to middle, middle to 2, middle to last).forEach { (x, y) ->
            assertNotEquals("$case at $x, $y", BLACK, square.fixtureColorAt(x, y))
        }
    }

    private companion object {
        /**
         * Where each stored quadrant shows once upright (top left, top right, bottom left, bottom right), from the EXIF
         * definition of each orientation as the sides the stored first row and first column end up on.
         */
        val UPRIGHT_QUADRANTS: List<Pair<Int?, List<Int>>> = listOf(
            null to listOf(RED, GREEN, BLUE, WHITE), // no EXIF
            1 to listOf(RED, GREEN, BLUE, WHITE), // row 0 top, column 0 left
            2 to listOf(GREEN, RED, WHITE, BLUE), // row 0 top, column 0 right
            3 to listOf(WHITE, BLUE, GREEN, RED), // row 0 bottom, column 0 right
            4 to listOf(BLUE, WHITE, RED, GREEN), // row 0 bottom, column 0 left
            5 to listOf(RED, BLUE, GREEN, WHITE), // row 0 left, column 0 top
            6 to listOf(BLUE, RED, WHITE, GREEN), // row 0 right, column 0 top
            7 to listOf(WHITE, GREEN, BLUE, RED), // row 0 right, column 0 bottom
            8 to listOf(GREEN, WHITE, RED, BLUE) // row 0 left, column 0 bottom
        )
    }
}
