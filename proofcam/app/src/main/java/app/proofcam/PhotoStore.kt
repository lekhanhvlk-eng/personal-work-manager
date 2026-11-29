package app.proofcam

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface

/** Lists and loads the photos in DCIM/ProofCam. */
object PhotoStore {

    data class Photo(val uri: Uri, val takenAt: Long)

    val readPermission: String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    /**
     * Without the read permission Android only shows photos this install saved;
     * with it, also those from before a reinstall.
     */
    fun canSeeAll(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, readPermission) == PackageManager.PERMISSION_GRANTED

    fun list(ctx: Context, limit: Int = Int.MAX_VALUE): List<Photo> {
        val out = ArrayList<Photo>()
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        try {
            ctx.contentResolver.query(
                base,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_ADDED),
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("${PhotoSaver.RELATIVE_PATH}%"),
                "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                    out += Photo(ContentUris.withAppendedId(base, c.getLong(0)), taken)
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /** Decodes [uri] upright, downsampled so its longer side is about [maxSide] px. */
    fun load(ctx: Context, uri: Uri, maxSide: Int): Bitmap? = try {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bmp = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        val deg = cr.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        if (bmp != null && deg != 0) {
            val m = android.graphics.Matrix().apply { postRotate(deg.toFloat()) }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { if (it != bmp) bmp.recycle() }
        } else bmp
    } catch (_: Exception) { null }
}
