package com.smartcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.smartcam.engine.Look
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Bakes the look into a captured JPEG and adds it to the gallery. */
class PhotoSaver(private val context: Context) {

    fun save(jpeg: File, look: Look): Uri {
        if (!look.isNeutral()) grade(jpeg, look)
        val resolver = context.contentResolver
        val name = "SmartCam_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SmartCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("The gallery refused the photo")
        try {
            resolver.openOutputStream(uri)!!.use { out -> jpeg.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun grade(jpeg: File, look: Look) {
        val tags = ExifInterface(jpeg).let { exif -> KEPT_TAGS.mapNotNull { t -> exif.getAttribute(t)?.let { t to it } } }
        val source = BitmapFactory.decodeFile(jpeg.path) ?: throw IOException("Could not read the photo back")
        val graded = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(look.matrix())) }
        Canvas(graded).drawBitmap(source, 0f, 0f, paint)
        source.recycle()
        jpeg.outputStream().use { graded.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        graded.recycle()
        // Compressing writes no EXIF. Orientation matters most: the pixels are still in sensor order.
        ExifInterface(jpeg).apply { tags.forEach { (t, v) -> setAttribute(t, v) }; saveAttributes() }
    }

    private companion object {
        val KEPT_TAGS = listOf(
            ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        )
    }
}
