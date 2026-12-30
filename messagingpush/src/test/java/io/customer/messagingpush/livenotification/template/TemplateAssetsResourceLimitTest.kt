package io.customer.messagingpush.livenotification.template

import android.net.Uri
import io.customer.messagingpush.livenotification.LiveNotificationAsset
import io.customer.messagingpush.testutils.core.IntegrationTest
import java.io.InputStream
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/**
 * A `Resource` logo comes from an app-supplied Uri, so [TemplateAssets.toBitmap] must not buffer a stream of any size.
 * The remote path stops at 5 MiB; the limit here is only required to be finite, so the exact value is the author's call.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TemplateAssetsResourceLimitTest : IntegrationTest() {

    @Test
    fun toBitmap_givenResourceStreamFarLargerThanAnyImage_expectBoundedReadAndNoOutOfMemoryError() {
        val uri = Uri.parse("content://io.customer.test/endless-photo.jpg")
        val stream = CountingStream(totalBytes = 256L * MIB)
        shadowOf(contextMock.contentResolver).registerInputStreamSupplier(uri) { stream }

        var thrown: Throwable? = null
        val result = try {
            TemplateAssets.toBitmap(contextMock, LiveNotificationAsset.Resource(uri))
        } catch (error: Throwable) {
            thrown = error
            null
        }

        assertNull("toBitmap must not let ${thrown?.javaClass?.simpleName} escape", thrown)
        assertNull(result)
        assertTrue("read ${stream.bytesRead / MIB} MiB of the stream", stream.bytesRead <= MAX_READ_MIB * MIB)
    }

    /** Zeros of a given length that allocate nothing themselves and count what was read. */
    private class CountingStream(private val totalBytes: Long) : InputStream() {
        var bytesRead = 0L
            private set

        override fun read(): Int {
            if (bytesRead >= totalBytes) return -1
            bytesRead++
            return 0
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (bytesRead >= totalBytes) return -1
            val count = minOf(length.toLong(), totalBytes - bytesRead).toInt()
            bytesRead += count
            return count
        }
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val MAX_READ_MIB = 32L
    }
}
