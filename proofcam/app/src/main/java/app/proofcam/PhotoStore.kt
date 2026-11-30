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

    data class Photo(val uri: Uri, val takenAt: Long, val isVideo: Boolean = false)

    val readPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    /**
     * Without the read permission Android only shows photos this install saved;
     * with it, also those from before a reinstall.
     */
    fun canSeeAll(ctx: Context) = readPermissions.all {
        ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
    }

    /** Photos and videos in DCIM/ProofCam, newest first. */
    fun list(ctx: Context, limit: Int = Int.MAX_VALUE): List<Photo> {
        val out = ArrayList<Photo>()
        out += query(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, limit)
        out += query(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, limit)
        out.sortByDescending { it.takenAt }
        return if (out.size > limit) out.subList(0, limit) else out
    }

    private fun query(ctx: Context, base: Uri, video: Boolean, limit: Int): List<Photo> {
        val out = ArrayList<Photo>()
        try {
            ctx.contentResolver.query(
                base,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("${PhotoSaver.RELATIVE_PATH}%"),
                "${MediaStore.MediaColumns.DATE_TAKEN} DESC, ${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                    out += Photo(ContentUris.withAppendedId(base, c.getLong(0)), taken, video)
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /** Decodes [uri] upright, downsampled so its longer side is about [maxSide] px. */
    fun load(ctx: Context, uri: Uri, maxSide: Int, isVideo: Boolean = false): Bitmap? =
        if (isVideo) try {
            ctx.contentResolver.loadThumbnail(uri, android.util.Size(maxSide, maxSide), null)
        } catch (_: Exception) { null }
        else loadImage(ctx, uri, maxSide)

    private fun loadImage(ctx: Context, uri: Uri, maxSide: Int): Bitmap? = try {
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
