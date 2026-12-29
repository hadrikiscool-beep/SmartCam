package com.smartcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.smartcam.engine.Darkroom
import com.smartcam.engine.Film
import com.smartcam.engine.Frame
import com.smartcam.engine.Lut
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** How a photo is to be developed. The print is what the viewfinder showed on top, upright. */
class Recipe(val film: Film, val lut: Lut?, val print: Bitmap?, val seed: Int)

/** Develops a captured JPEG and adds it to the gallery. */
class PhotoSaver(private val context: Context) {

    fun save(jpeg: File, recipe: Recipe): Uri {
        if (recipe.lut != null || recipe.print != null) develop(jpeg, recipe)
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

    private fun develop(jpeg: File, recipe: Recipe) {
        val exif = ExifInterface(jpeg)
        val tags = KEPT_TAGS.mapNotNull { t -> exif.getAttribute(t)?.let { t to it } }
        val source = BitmapFactory.decodeFile(jpeg.path) ?: throw IOException("Could not read the photo back")
        val done = if (recipe.lut != null) develop(source, recipe.film, recipe.lut, recipe.seed).also { source.recycle() }
        else source.copy(Bitmap.Config.ARGB_8888, true).also { source.recycle() }
        recipe.print?.let { lay(it, done, exif.rotationDegrees, exif.isFlipped) }
        jpeg.outputStream().use { done.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        done.recycle()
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

/** Runs [Darkroom] over a whole photo, a strip per core at a time to keep memory down. */
fun develop(source: Bitmap, film: Film, lut: Lut, seed: Int): Bitmap {
    val w = source.width; val h = source.height
    val glow = if (film.glow > 0) {
        val k = 512f / maxOf(w, h)
        val small = Bitmap.createScaledBitmap(source, maxOf(1, (w * k).toInt()), maxOf(1, (h * k).toInt()), true)
        val px = IntArray(small.width * small.height)
        small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
        Darkroom.glowMap(Frame(small.width, small.height, px))
    } else null
    val room = Darkroom(film, lut, w, h, glow, seed)
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val strip = 128
    val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 6)
    val pool = Executors.newFixedThreadPool(workers)
    try {
        (0 until h step strip).map { y0 ->
            pool.submit {
                val y1 = minOf(h, y0 + strip)
                val from = maxOf(0, y0 - room.margin); val to = minOf(h, y1 + room.margin)
                val src = IntArray(w * (to - from)); val dst = IntArray(w * (y1 - y0))
                source.getPixels(src, 0, w, 0, from, w, to - from)
                room.develop(src, from, dst, y0, y1)
                // Strips never overlap, and pixels are plain memory.
                out.setPixels(dst, 0, w, 0, y0, w, y1 - y0)
            }
        }.forEach { it.get() }
    } finally {
        pool.shutdown()
    }
    return out
}

/** Draws the upright [print] over [photo], whose pixels still need turning [degrees] clockwise to be upright. */
fun lay(print: Bitmap, photo: Bitmap, degrees: Int, flipped: Boolean) {
    val sideways = degrees % 180 != 0
    val w = (if (sideways) photo.height else photo.width).toFloat(); val h = (if (sideways) photo.width else photo.height).toFloat()
    val m = Matrix().apply {
        setScale(w / print.width, h / print.height)
        postTranslate(-w / 2, -h / 2)
        postRotate(-degrees.toFloat())
        if (flipped) postScale(-1f, 1f) // EXIF means "mirror, then turn", so undoing it goes the other way
        postTranslate(photo.width / 2f, photo.height / 2f)
    }
    Canvas(photo).drawBitmap(print, m, Paint(Paint.FILTER_BITMAP_FLAG))
}
