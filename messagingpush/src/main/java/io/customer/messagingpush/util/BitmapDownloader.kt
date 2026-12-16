// The platform ExifInterface: androidx's would add a dependency to read one tag.
@file:SuppressLint("ExifInterface")

package io.customer.messagingpush.util

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import io.customer.sdk.core.di.SDKComponent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal object BitmapDownloader {

    fun download(imageUrl: String, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false): Bitmap? = runBlocking {
        withContext(Dispatchers.IO) {
            try {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_TRANSFER_DURATION_MS)
                val connection = URL(imageUrl).openConnection().apply {
                    connectTimeout = MAX_TRANSFER_DURATION_MS.toInt()
                    readTimeout = MAX_TRANSFER_DURATION_MS.toInt()
                }
                if (connection.contentLength > MAX_DOWNLOAD_BYTES) {
                    throw IOException("Image exceeds the download limit")
                }
                val bytes = connection.getInputStream().use { input ->
                    readBounded(input, connection, deadline)
                }
                remainingMillis(deadline)
                decodeSampled(bytes, maxWidth, maxHeight, centerCrop)
            } catch (e: Exception) {
                SDKComponent.logger.error("Failed to download bitmap from '$imageUrl': ${e.message}")
                null
            }
        }
    }

    fun decodeFile(file: File, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (!validDimensions(bounds)) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
        }
        return BitmapFactory.decodeFile(file.path, options)?.let { scaleToFit(it, maxWidth, maxHeight) }
    }

    internal fun decodeSampled(bytes: ByteArray, maxWidth: Int, maxHeight: Int, centerCrop: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!validDimensions(bounds)) return null
        val orientation = if (bounds.outMimeType == JPEG_MIME_TYPE) exifOrientation(bytes) else ExifInterface.ORIENTATION_NORMAL
        // The decode below works on the pixels as stored, so a photo stored on its side is sized against a turned target.
        // A square crop needs no change: the center square holds the same pixels either way, give or take a pixel of rounding.
        val sideways = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
        val bitmap = decodeStored(
            bytes,
            bounds,
            maxWidth = if (sideways) maxHeight else maxWidth,
            maxHeight = if (sideways) maxWidth else maxHeight,
            centerCrop = centerCrop
        ) ?: return null
        return orient(bitmap, orientation)
    }

    private fun decodeStored(bytes: ByteArray, bounds: BitmapFactory.Options, maxWidth: Int, maxHeight: Int, centerCrop: Boolean): Bitmap? {
        if (centerCrop) {
            require(maxWidth == maxHeight && maxWidth > 0)
            decodeSquareRegion(bytes, bounds.outWidth, bounds.outHeight, maxWidth)?.let { return it }
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = if (centerCrop) {
                calculateSquareSampleSize(bounds.outWidth, bounds.outHeight, maxWidth)
            } else {
                calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?.let { bitmap ->
                if (!centerCrop) return@let scaleToFit(bitmap, maxWidth, maxHeight)
                val cropped = squareIcon(bitmap, maxWidth)
                if (cropped !== bitmap) bitmap.recycle()
                cropped
            }
    }

    /** Crops the center before scaling so a wide image fills the square large-icon slot. */
    fun squareIcon(bitmap: Bitmap, maxSize: Int): Bitmap {
        require(maxSize > 0)
        val side = minOf(bitmap.width, bitmap.height)
        val size = minOf(side, maxSize)
        if (bitmap.width == size && bitmap.height == size) return bitmap
        val left = (bitmap.width - side) / 2
        val top = (bitmap.height - side) / 2
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { icon ->
            Canvas(icon).drawBitmap(
                bitmap,
                Rect(left, top, left + side, top + side),
                Rect(0, 0, size, size),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
        }
    }

    private fun exifOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        // An unreadable tag leaves the photo as stored instead of losing the image.
        SDKComponent.logger.debug("Failed to read the image's EXIF orientation: ${e.message}")
        ExifInterface.ORIENTATION_NORMAL
    }

    /** Turns or mirrors [bitmap] as its EXIF [orientation] says, so it shows upright as on iOS. */
    private fun orient(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (oriented !== bitmap) bitmap.recycle()
        return oriented
    }

    @Suppress("DEPRECATION")
    private fun decodeSquareRegion(bytes: ByteArray, width: Int, height: Int, maxSize: Int): Bitmap? {
        // Decode only the square region, avoiding a large intermediate bitmap for panoramic logos.
        // Formats unsupported by the region decoder retain the bounded full-image fallback.
        val decoder = runCatching { BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) }.getOrNull()
            ?: return null
        return try {
            val side = minOf(width, height)
            val left = (width - side) / 2
            val top = (height - side) / 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(side, side, maxSize, maxSize)
            }
            decoder.decodeRegion(Rect(left, top, left + side, top + side), options)
                ?.let { scaleToFit(it, maxSize, maxSize) }
        } finally {
            decoder.recycle()
        }
    }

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

    internal fun calculateSquareSampleSize(width: Int, height: Int, maxSize: Int): Int {
        val side = minOf(width, height)
        var sampleSize = calculateInSampleSize(side, side, maxSize, maxSize)
        // Formats without region decoding still retain short-side detail, with a 4 MiB bitmap budget.
        while (
            ((width.toLong() + sampleSize - 1) / sampleSize) *
            ((height.toLong() + sampleSize - 1) / sampleSize) > MAX_ICON_DECODE_PIXELS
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

    private fun readBounded(input: InputStream, connection: URLConnection, deadline: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            connection.readTimeout = remainingMillis(deadline)
            val count = input.read(chunk)
            if (count == -1) break
            if (output.size() + count > MAX_DOWNLOAD_BYTES) {
                throw IOException("Image exceeds the download limit")
            }
            output.write(chunk, 0, count)
        }
        return output.toByteArray()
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
    private const val MAX_ICON_DECODE_PIXELS = 1_048_576L
    private const val JPEG_MIME_TYPE = "image/jpeg"
}
