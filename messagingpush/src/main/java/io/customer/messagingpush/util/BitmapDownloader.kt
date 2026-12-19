package io.customer.messagingpush.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import io.customer.sdk.core.di.SDKComponent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal object BitmapDownloader {

    fun download(imageUrl: String, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false, deadline: Long = deadline()): Bitmap? = runBlocking {
        withContext(Dispatchers.IO) {
            try {
                val bytes = ByteArrayOutputStream()
                transfer(imageUrl, bytes, deadline)
                decodeSampled(bytes.toByteArray(), maxWidth, maxHeight, centerCrop)
            } catch (e: Exception) {
                SDKComponent.logger.error("Failed to download bitmap from '$imageUrl': ${e.message}")
                null
            }
        }
    }

    /** A deadline [MAX_TRANSFER_DURATION_MS] from now, in [System.nanoTime] terms. */
    fun deadline(): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_TRANSFER_DURATION_MS)

    /**
     * Streams the image at [imageUrl] into [file] by [deadline], holding no more than a read buffer in memory.
     * Returns false when the transfer fails or the file doesn't decode.
     */
    fun downloadToFile(imageUrl: String, file: File, deadline: Long): Boolean = try {
        // Checked before opening the file, which empties it: a download that only starts after the deadline leaves it alone.
        remainingMillis(deadline)
        file.outputStream().use { output -> transfer(imageUrl, output, deadline) }
        // Decoded in full at a small size: a header can read fine while the pixels don't, as with CMYK JPEGs.
        decodeFile(file, VALIDATION_SIZE_PX, VALIDATION_SIZE_PX)?.also { it.recycle() } != null
    } catch (e: Exception) {
        SDKComponent.logger.error("Failed to download image from '$imageUrl': ${e.message}")
        false
    }

    /** Decodes the image in [input], reading no more of it than a download may hold. */
    fun decodeStream(input: InputStream, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false): Bitmap? {
        val bytes = ByteArrayOutputStream()
        readBounded(input, bytes)
        return decodeSampled(bytes.toByteArray(), maxWidth, maxHeight, centerCrop)
    }

    private fun transfer(imageUrl: String, output: OutputStream, deadline: Long) {
        val connection = URL(imageUrl).openConnection().apply {
            connectTimeout = remainingMillis(deadline)
            readTimeout = remainingMillis(deadline)
        }
        if (connection.contentLength > MAX_DOWNLOAD_BYTES) {
            throw IOException("Image exceeds the download limit")
        }
        connection.getInputStream().use { input -> readBounded(input, output) { connection.readTimeout = remainingMillis(deadline) } }
        remainingMillis(deadline)
    }

    // The region decoder factories that replace these deprecated ones need API 31.
    @Suppress("DEPRECATION")
    fun decodeFile(file: File, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false): Bitmap? = decodeImage(
        maxWidth,
        maxHeight,
        centerCrop,
        decode = { options -> BitmapFactory.decodeFile(file.path, options) },
        regionDecoder = { BitmapRegionDecoder.newInstance(file.path, false) },
        open = { file.inputStream() }
    )

    @Suppress("DEPRECATION")
    internal fun decodeSampled(bytes: ByteArray, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false): Bitmap? = decodeImage(
        maxWidth,
        maxHeight,
        centerCrop,
        decode = { options -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) },
        regionDecoder = { BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) },
        open = { ByteArrayInputStream(bytes) }
    )

    /**
     * Decodes an image upright, as the EXIF orientation read from [open] says, and no larger than [maxWidth] x [maxHeight].
     * It fits the whole image inside, or with [centerCrop] crops the center to that shape so the image fills it, as
     * [cropCenter] does.
     */
    private fun decodeImage(
        maxWidth: Int,
        maxHeight: Int,
        centerCrop: Boolean,
        decode: (BitmapFactory.Options) -> Bitmap?,
        regionDecoder: () -> BitmapRegionDecoder,
        open: () -> InputStream?
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(bounds)
        if (!validDimensions(bounds)) return null
        val orientation = ImageOrientation.read(bounds.outMimeType, open)
        // The decode below works on the pixels as stored, so a photo stored on its side is sized and cropped against a
        // turned target. Turning keeps the center where it is, so the crop is the same region either way, give or take a
        // pixel of rounding.
        val sideways = ImageOrientation.swapsSides(orientation)
        val bitmap = decodeStored(
            bounds,
            maxWidth = if (sideways) maxHeight else maxWidth,
            maxHeight = if (sideways) maxWidth else maxHeight,
            centerCrop = centerCrop,
            decode = decode,
            regionDecoder = regionDecoder
        ) ?: return null
        val oriented = ImageOrientation.apply(bitmap, orientation)
        if (oriented.width > maxWidth || oriented.height > maxHeight) {
            // A sideways photo whose turn couldn't allocate: no image, rather than one outside the requested size.
            oriented.recycle()
            return null
        }
        return oriented
    }

    private fun decodeStored(
        bounds: BitmapFactory.Options,
        maxWidth: Int,
        maxHeight: Int,
        centerCrop: Boolean,
        decode: (BitmapFactory.Options) -> Bitmap?,
        regionDecoder: () -> BitmapRegionDecoder
    ): Bitmap? {
        if (centerCrop) {
            decodeCenterRegion(regionDecoder, bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)?.let { return it }
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = if (centerCrop) {
                calculateCropSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
            } else {
                calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
            }
        }
        return decode(options)
            ?.let { bitmap ->
                if (!centerCrop) return@let scaleToFit(bitmap, maxWidth, maxHeight)
                val cropped = cropCenter(bitmap, maxWidth, maxHeight)
                if (cropped !== bitmap) bitmap.recycle()
                cropped
            }
    }

    /**
     * Crops the center to the [maxWidth]:[maxHeight] shape before scaling, so a wide logo fills the square large-icon
     * slot and a square or tall image fills a carousel card's 2:1 image.
     */
    fun cropCenter(bitmap: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        val crop = centerRect(bitmap.width, bitmap.height, maxWidth, maxHeight)
        val target = targetRect(crop, maxWidth, maxHeight)
        if (bitmap.width == target.width() && bitmap.height == target.height()) return bitmap
        return Bitmap.createBitmap(target.width(), target.height(), Bitmap.Config.ARGB_8888).also { cropped ->
            Canvas(cropped).drawBitmap(bitmap, crop, target, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private fun decodeCenterRegion(
        regionDecoder: () -> BitmapRegionDecoder,
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int
    ): Bitmap? {
        // Decode only the cropped region, avoiding a large intermediate bitmap for panoramic or tall images.
        // Formats unsupported by the region decoder retain the bounded full-image fallback.
        val decoder = runCatching { regionDecoder() }.getOrNull() ?: return null
        return try {
            val crop = centerRect(width, height, maxWidth, maxHeight)
            val target = targetRect(crop, maxWidth, maxHeight)
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(crop.width(), crop.height(), maxWidth, maxHeight)
            }
            decoder.decodeRegion(crop, options)?.let { region ->
                val scaled = Bitmap.createScaledBitmap(region, target.width(), target.height(), true)
                if (scaled !== region) region.recycle()
                scaled
            }
        } finally {
            decoder.recycle()
        }
    }

    /** The largest rectangle of the [maxWidth]:[maxHeight] shape centered in a [width] x [height] image. */
    private fun centerRect(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Rect {
        require(maxWidth > 0 && maxHeight > 0)
        val wider = width.toLong() * maxHeight > height.toLong() * maxWidth
        val cropWidth = if (wider) (height.toLong() * maxWidth / maxHeight).toInt().coerceIn(1, width) else width
        val cropHeight = if (wider) height else (width.toLong() * maxHeight / maxWidth).toInt().coerceIn(1, height)
        val left = (width - cropWidth) / 2
        val top = (height - cropHeight) / 2
        return Rect(left, top, left + cropWidth, top + cropHeight)
    }

    /**
     * Where [crop] is drawn: the whole target when the crop covers it, since they share a shape, or else the crop's own
     * size, so a small image isn't scaled up.
     */
    private fun targetRect(crop: Rect, maxWidth: Int, maxHeight: Int): Rect =
        Rect(0, 0, minOf(crop.width(), maxWidth), minOf(crop.height(), maxHeight))

    internal fun calculateInSampleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
        require(maxWidth > 0 && maxHeight > 0)
        var sampleSize = 1
        while (
            width.toLong() >= 2L * sampleSize * maxWidth ||
            height.toLong() >= 2L * sampleSize * maxHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    internal fun calculateCropSampleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
        val crop = centerRect(width, height, maxWidth, maxHeight)
        var sampleSize = calculateInSampleSize(crop.width(), crop.height(), maxWidth, maxHeight)
        // Formats without region decoding still retain the crop's detail, with a 4 MiB bitmap budget.
        while (
            ((width.toLong() + sampleSize - 1) / sampleSize) *
            ((height.toLong() + sampleSize - 1) / sampleSize) > MAX_CROP_DECODE_PIXELS
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun scaleToFit(bitmap: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        val scale = minOf(
            maxWidth.toFloat() / bitmap.width,
            maxHeight.toFloat() / bitmap.height,
            1f
        )
        if (scale >= 1f) return bitmap
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1),
            true
        )
        bitmap.recycle()
        return scaled
    }

    private fun validDimensions(bounds: BitmapFactory.Options): Boolean =
        bounds.outWidth in 1..MAX_SOURCE_DIMENSION_PX &&
            bounds.outHeight in 1..MAX_SOURCE_DIMENSION_PX &&
            bounds.outWidth.toLong() * bounds.outHeight <= MAX_SOURCE_PIXELS

    /** Copies [input] to [output], failing past the download limit. [beforeRead] runs before each read. */
    private fun readBounded(input: InputStream, output: OutputStream, beforeRead: () -> Unit = {}) {
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            beforeRead()
            val count = input.read(chunk)
            if (count == -1) break
            total += count
            if (total > MAX_DOWNLOAD_BYTES) {
                throw IOException("Image exceeds the download limit")
            }
            output.write(chunk, 0, count)
        }
    }

    private fun remainingMillis(deadline: Long): Int {
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remaining <= 0) throw SocketTimeoutException("Image download exceeded its time limit")
        return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private const val MAX_TRANSFER_DURATION_MS = 8_000L
    private const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
    private const val MAX_SOURCE_DIMENSION_PX = 65_536
    private const val MAX_SOURCE_PIXELS = 50_000_000L
    private const val MAX_CROP_DECODE_PIXELS = 1_048_576L
    private const val VALIDATION_SIZE_PX = 64
}
