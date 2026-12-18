package io.customer.messagingpush.util

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import io.customer.sdk.core.di.SDKComponent
import java.io.InputStream

/** Turns decoded images upright as the EXIF orientation in their encoded bytes says. */
internal object ImageOrientation {

    /**
     * The EXIF orientation, read from [open], of an image BitmapFactory reports as JPEG or PNG, the formats iOS and
     * browsers turn too. Other formats (WebP, which iOS doesn't attach to a notification and Chrome doesn't turn; HEIF,
     * AVIF, GIF, BMP, camera raw), images without the tag and tags that can't be read give
     * [ExifInterface.ORIENTATION_NORMAL], so the image shows as stored.
     */
    fun read(mimeType: String?, open: () -> InputStream?): Int {
        if (mimeType !in ORIENTED_MIME_TYPES) return ExifInterface.ORIENTATION_NORMAL
        return try {
            open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            asStored(e)
        } catch (e: OutOfMemoryError) {
            // ExifInterface sizes some buffers from lengths the file declares, which a malformed file can set too large.
            asStored(e)
        }
    }

    /** Whether [orientation] turns or mirrors the image. */
    fun turns(orientation: Int): Boolean =
        orientation in ExifInterface.ORIENTATION_FLIP_HORIZONTAL..ExifInterface.ORIENTATION_ROTATE_270

    /** Whether [orientation] swaps the image's width and height. */
    fun swapsSides(orientation: Int): Boolean =
        orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270

    /**
     * Turns or mirrors [bitmap] as [orientation] says, recycling it when a new bitmap replaces it. Without room for the
     * turned copy, [bitmap] comes back as it is.
     */
    fun apply(bitmap: Bitmap, orientation: Int): Bitmap {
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
        val oriented = try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (e: OutOfMemoryError) {
            SDKComponent.logger.debug("Not enough memory to turn the image upright: ${e.message}")
            return bitmap
        }
        if (oriented !== bitmap) bitmap.recycle()
        return oriented
    }

    private fun asStored(error: Throwable): Int {
        SDKComponent.logger.debug("Failed to read the image's EXIF orientation: ${error.message}")
        return ExifInterface.ORIENTATION_NORMAL
    }

    private val ORIENTED_MIME_TYPES = setOf("image/jpeg", "image/png")
}
