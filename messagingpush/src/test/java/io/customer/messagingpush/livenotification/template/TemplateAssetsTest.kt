package io.customer.messagingpush.livenotification.template

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.net.Uri
import io.customer.messagingpush.livenotification.LiveNotificationAsset
import io.customer.messagingpush.testutils.centerQuadrants
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.messagingpush.testutils.orientedImage
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import org.amshove.kluent.shouldNotBeNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/**
 * Tests for [TemplateAssets.toBitmap].
 *
 * Branding hands the SDK a strongly-typed [LiveNotificationAsset] for the color
 * large-icon slot; these tests exercise resolution and the remote image cache.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TemplateAssetsTest : IntegrationTest() {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun toBitmap_drawableAsset_rendersBitmap() {
        val asset = LiveNotificationAsset.Drawable(android.R.drawable.ic_dialog_info)

        val result = TemplateAssets.toBitmap(contextMock, asset)

        result.shouldNotBeNull()
    }

    @Test
    fun toBitmap_bytesAsset_decodesBitmap() {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)
        bitmap.recycle()
        val asset = LiveNotificationAsset.Bytes(encoded.toByteArray())

        val result = TemplateAssets.toBitmap(contextMock, asset)

        result.shouldNotBeNull()
    }

    @Test
    fun toBitmap_whenBytesAssetIsSidewaysPhoto_thenCropsUprightSquareIcon() {
        val asset = LiveNotificationAsset.Bytes(orientedImage(480, orientation = 6))
        val iconSize = (64 * contextMock.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        val result = withFullDecodeCrop { TemplateAssets.toBitmap(contextMock, asset) }

        // Cropped like a remote logo: the platform shows the large icon center-cropped, so a fitted one would be upscaled.
        result.shouldNotBeNull()
        assertEquals(iconSize, result.width)
        assertEquals(iconSize, result.height)
        assertEquals(listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN), result.centerQuadrants())
    }

    @Test
    fun toBitmap_whenResourceAssetOpensOnlyOnce_thenCropsUprightSquareIcon() {
        val photo = orientedImage(480, orientation = 6)
        val iconSize = (64 * contextMock.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val uri = Uri.parse("content://io.customer.test/one-time-photo.jpg")
        var opens = 0
        shadowOf(contextMock.contentResolver).registerInputStreamSupplier(uri) {
            opens++
            if (opens > 1) throw FileNotFoundException("Already read")
            ByteArrayInputStream(photo)
        }

        val result = withFullDecodeCrop { TemplateAssets.toBitmap(contextMock, LiveNotificationAsset.Resource(uri)) }

        result.shouldNotBeNull()
        assertEquals(1, opens)
        assertEquals(iconSize, result.width)
        assertEquals(iconSize, result.height)
        assertEquals(listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN), result.centerQuadrants())
    }

    @Test
    fun toBitmap_remoteAsset_cachesScaledBitmap() {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        val imageFile = temporaryFolder.newFile("logo.png").apply { writeBytes(output.toByteArray()) }
        val asset = LiveNotificationAsset.RemoteUrl(imageFile.toURI().toURL().toString())

        val first = TemplateAssets.toBitmap(contextMock, asset)
        first.shouldNotBeNull()
        val maxSize = (64 * contextMock.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        assertTrue(first.width <= maxSize && first.height <= maxSize)

        imageFile.delete()
        val cached = TemplateAssets.toBitmap(contextMock, asset)
        cached.shouldNotBeNull()
        assertTrue(cached.width <= maxSize && cached.height <= maxSize)
    }

    @Test
    fun toBitmap_whenRemoteLogoIsWide_thenCachesSquareIconWithoutShrinkingShortSide() {
        val bitmap = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        val imageFile = temporaryFolder.newFile("wide-logo.png").apply { writeBytes(output.toByteArray()) }
        val asset = LiveNotificationAsset.RemoteUrl(imageFile.toURI().toURL().toString())
        val targetSize = (64 * contextMock.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        val first = TemplateAssets.toBitmap(contextMock, asset)
        first.shouldNotBeNull()
        assertEquals(targetSize, first.width)
        assertEquals(targetSize, first.height)

        imageFile.delete()
        val cached = TemplateAssets.toBitmap(contextMock, asset)
        cached.shouldNotBeNull()
        assertEquals(targetSize, cached.width)
        assertEquals(targetSize, cached.height)
    }

    @Test
    fun toBitmap_whenOldCacheEntriesExist_thenDecodesAgainAndRemovesThem() {
        val source = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream()
        source.compress(Bitmap.CompressFormat.PNG, 100, encoded)
        source.recycle()
        val imageFile = temporaryFolder.newFile("new-logo.png").apply { writeBytes(encoded.toByteArray()) }
        val url = imageFile.toURI().toURL().toString()
        val size = (64 * contextMock.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val cacheDir = File(contextMock.cacheDir, "cio_live_notification_assets").apply { mkdirs() }
        // v2 entries were fitted rather than cropped. v3 entries are square but ignored the photo's EXIF orientation.
        val oldCaches = mapOf("v2" to size / 2, "v3" to size).map { (version, height) ->
            val key = MessageDigest.getInstance("SHA-256").digest("$version:$size:$url".toByteArray())
                .joinToString("") { "%02x".format(it) }
            File(cacheDir, key).also { oldCache ->
                val stale = Bitmap.createBitmap(size, height, Bitmap.Config.ARGB_8888)
                oldCache.outputStream().use { stale.compress(Bitmap.CompressFormat.PNG, 100, it) }
                stale.recycle()
            }
        }

        val result = TemplateAssets.toBitmap(contextMock, LiveNotificationAsset.RemoteUrl(url))

        result.shouldNotBeNull()
        assertEquals(size, result.width)
        assertEquals(size, result.height)
        oldCaches.forEach { oldCache -> org.junit.Assert.assertFalse(oldCache.name, oldCache.exists()) }
    }

    /** Robolectric's region decoder returns blank pixels, so pixel checks of a crop go through the full-decode fallback. */
    @Suppress("DEPRECATION")
    private fun <T> withFullDecodeCrop(block: () -> T): T {
        mockkStatic(BitmapRegionDecoder::class)
        return try {
            every { BitmapRegionDecoder.newInstance(any<ByteArray>(), any(), any(), any()) } throws IOException("Unsupported format")
            block()
        } finally {
            unmockkStatic(BitmapRegionDecoder::class)
        }
    }
}
