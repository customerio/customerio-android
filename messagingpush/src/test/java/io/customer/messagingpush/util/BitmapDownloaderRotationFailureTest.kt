package io.customer.messagingpush.util

import android.graphics.Bitmap
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.messagingpush.testutils.orientedImage
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * [BitmapDownloader.decodeSampled] sizes a sideways photo against the swapped target before turning it. When the turn
 * cannot allocate, [ImageOrientation.apply] returns the bitmap as stored, which is then outside the requested bounds.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BitmapDownloaderRotationFailureTest : IntegrationTest() {

    @Test
    fun decodeSampled_givenSidewaysPhotoAndRotationRunsOutOfMemory_expectNoImageOrOneWithinRequestedBounds() {
        // The stub is `apply`'s out-of-memory result: the input bitmap, unturned.
        mockkObject(ImageOrientation)
        try {
            every { ImageOrientation.apply(any(), any()) } answers { firstArg<Bitmap>() }

            val result = BitmapDownloader.decodeSampled(orientedImage(960, orientation = 6), 200, 400)

            assertTrue(
                "got ${result?.width}x${result?.height} for a 200x400 bound",
                result == null || (result.width <= 200 && result.height <= 400)
            )
        } finally {
            unmockkObject(ImageOrientation)
        }
    }
}
