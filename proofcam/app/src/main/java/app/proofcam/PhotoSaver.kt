package app.proofcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Stamps a captured frame and saves it to DCIM/ProofCam, with GPS and time in EXIF. */
object PhotoSaver {

    const val FOLDER = "ProofCam"
    const val RELATIVE_PATH = "DCIM/$FOLDER"

    /** Rotates [src] upright (recycling it) and returns a mutable bitmap ready to draw on. */
    fun upright(src: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0 && src.isMutable) return src
        val swap = rotationDegrees == 90 || rotationDegrees == 270
        val w = if (swap) src.height else src.width
        val h = if (swap) src.width else src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val m = Matrix().apply {
            postTranslate(-src.width / 2f, -src.height / 2f)
            postRotate(rotationDegrees.toFloat())
            postTranslate(w / 2f, h / 2f)
        }
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
        src.recycle()
        return out
    }

    fun save(context: Context, photo: Bitmap, data: StampData): Uri {
        StampRenderer.draw(Canvas(photo), photo.width, photo.height, data)

        val name = "ProofCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(data.timeMillis)
        val tmp = File(context.cacheDir, "$name.jpg")
        try {
            tmp.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            writeExif(tmp, data)

            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.DATE_TAKEN, data.timeMillis)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri
        } finally {
            tmp.delete()
            photo.recycle()
        }
    }

    private fun writeExif(file: File, d: StampData) {
        val exif = ExifInterface(file)
        val local = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(d.timeMillis)
        exif.setAttribute(ExifInterface.TAG_DATETIME, local)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, local)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, local)
        val offsetMin = TimeZone.getDefault().getOffset(d.timeMillis) / 60_000
        val offset = String.format(
            Locale.US, "%s%02d:%02d", if (offsetMin >= 0) "+" else "-",
            Math.abs(offsetMin) / 60, Math.abs(offsetMin) % 60
        )
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "ProofCam")
        if (d.lat != null && d.lng != null) exif.setLatLong(d.lat, d.lng)
        exif.saveAttributes()
    }
}
