package app.proofcam

import android.app.RecoverableSecurityException
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import app.proofcam.databinding.ActivityGalleryBinding
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors

/** Swipe through every photo in DCIM/ProofCam, newest first. */
class GalleryActivity : AppCompatActivity() {

    private lateinit var b: ActivityGalleryBinding
    private val io = Executors.newFixedThreadPool(2)
    private var photos: List<PhotoStore.Photo> = emptyList()
    private var barsVisible = true
    private var pendingDelete: PhotoStore.Photo? = null
    private var askedPermission = false

    private val maxSide by lazy {
        maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    }
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        reload()
        if (!it.values.all { ok -> ok }) Toast.makeText(this, R.string.gallery_partial, Toast.LENGTH_LONG).show()
    }

    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            // Android 10 asks for consent first; the delete itself still has to run.
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) pendingDelete?.let { deleteNow(it) }
            reload()
        }
        pendingDelete = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.topBar.updatePadding(top = bars.top)
            b.bottomBar.updatePadding(bottom = bars.bottom + (8 * resources.displayMetrics.density).toInt())
            insets
        }

        b.btnBack.setOnClickListener { finish() }
        b.btnShare.setOnClickListener { current()?.let { share(it) } }
        b.btnOpen.setOnClickListener { current()?.let { openExternal(it) } }
        b.btnDelete.setOnClickListener { current()?.let { confirmDelete(it) } }

        b.pager.adapter = Adapter()
        b.pager.offscreenPageLimit = 1
        b.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = updateTitle()
        })

        askedPermission = savedInstanceState?.getBoolean("asked") ?: false
        if (!PhotoStore.canSeeAll(this) && !askedPermission) {
            askedPermission = true
            permLauncher.launch(PhotoStore.readPermissions)
        }
        reload(savedInstanceState?.getInt("pos") ?: 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("pos", b.pager.currentItem)
        outState.putBoolean("asked", askedPermission)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
        cache.evictAll()
    }

    private fun current() = photos.getOrNull(b.pager.currentItem)

    private fun reload(keepPos: Int = b.pager.currentItem) {
        io.execute {
            val list = PhotoStore.list(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                photos = list
                @Suppress("NotifyDataSetChanged")
                b.pager.adapter?.notifyDataSetChanged()
                if (list.isNotEmpty()) b.pager.setCurrentItem(keepPos.coerceIn(0, list.size - 1), false)
                b.empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                b.bottomBar.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
                updateTitle()
            }
        }
    }

    private fun updateTitle() {
        val p = current()
        if (p == null) { b.title.text = ""; b.subtitle.text = ""; return }
        b.title.text = "${b.pager.currentItem + 1} / ${photos.size}"
        b.subtitle.text = (if (p.isVideo) "Video · " else "") + StampRenderer.weekday(p.takenAt) + ", " +
            SimpleDateFormat("dd/MM/yyyy  HH:mm", Locale.US).format(p.takenAt)
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        val a = if (barsVisible) 1f else 0f
        listOf(b.topBar, b.bottomBar).forEach { v ->
            v.animate().alpha(a).setDuration(160).withStartAction { v.visibility = View.VISIBLE }
                .withEndAction { if (!barsVisible) v.visibility = View.INVISIBLE }.start()
        }
    }

    // ---------- actions ----------

    private fun share(p: PhotoStore.Photo) {
        val send = Intent(Intent.ACTION_SEND).setType(mime(p))
            .putExtra(Intent.EXTRA_STREAM, p.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private fun openExternal(p: PhotoStore.Photo) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(p.uri, mime(p))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: Exception) { }
    }

    private fun mime(p: PhotoStore.Photo) = if (p.isVideo) "video/mp4" else "image/jpeg"

    private fun confirmDelete(p: PhotoStore.Photo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // System dialog; moves to trash so it can be restored for 30 days.
            pendingDelete = p
            val pi = MediaStore.createTrashRequest(contentResolver, listOf(p.uri), true)
            deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            return
        }
        AlertDialog.Builder(this)
            .setMessage(R.string.delete_confirm)
            .setPositiveButton(R.string.delete) { _, _ -> deleteNow(p) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteNow(p: PhotoStore.Photo) {
        try {
            contentResolver.delete(p.uri, null, null)
            reload()
        } catch (e: RecoverableSecurityException) {
            pendingDelete = p
            deleteLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
        } catch (_: Exception) { }
    }

    // ---------- pages ----------

    private inner class Holder(val image: ZoomImageView, val play: View) : RecyclerView.ViewHolder(image.parent as View) {
        var key: String? = null
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = photos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false)
            val img = v.findViewById<ZoomImageView>(R.id.image)
            val play = v.findViewById<View>(R.id.play)
            img.onSingleTap = { toggleBars() }
            play.setOnClickListener { current()?.let { openExternal(it) } }
            return Holder(img, play)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val p = photos[position]
            val key = p.uri.toString()
            h.key = key
            h.play.visibility = if (p.isVideo) View.VISIBLE else View.GONE
            val cached = cache.get(key)
            if (cached != null) { h.image.setImageBitmap(cached); return }
            h.image.setImageDrawable(null)
            io.execute {
                val bmp = PhotoStore.load(this@GalleryActivity, p.uri, maxSide, p.isVideo) ?: return@execute
                cache.put(key, bmp)
                runOnUiThread { if (h.key == key) h.image.setImageBitmap(bmp) }
            }
        }
    }
}
