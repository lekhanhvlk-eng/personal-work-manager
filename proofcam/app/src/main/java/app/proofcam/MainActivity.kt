package app.proofcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.proofcam.databinding.ActivityMainBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var tracker: LocationTracker
    private lateinit var cameraExecutor: ExecutorService
    private val sound = MediaActionSound()

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var lastUri: Uri? = null

    private val ticker = object : Runnable {
        override fun run() {
            refreshUi()
            b.root.postDelayed(this, 1_000)
        }
    }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = r
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { onPermissionsResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        tracker = LocationTracker(this) { runOnUiThread { refreshUi() } }
        sound.load(MediaActionSound.SHUTTER_CLICK)

        b.btnShutter.setOnClickListener { takePhoto() }
        b.btnFlash.setOnClickListener { cycleFlash() }
        b.btnSwitch.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            startCamera()
        }
        b.thumb.setOnClickListener { openLastPhoto() }
        b.locPill.setOnClickListener {
            if (!hasLocationPerm()) openAppSettings()
            else if (!isLocationOn()) startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
        setupGestures()

        val needed = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (needed.all { granted(it) }) onPermissionsResult() else permLauncher.launch(needed)
    }

    override fun onStart() {
        super.onStart()
        if (hasLocationPerm()) tracker.start()
        orientationListener.enable()
        b.root.post(ticker)
        loadLastThumb()
    }

    override fun onStop() {
        super.onStop()
        tracker.stop()
        orientationListener.disable()
        b.root.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        super.onDestroy()
        tracker.shutdown()
        cameraExecutor.shutdown()
        sound.release()
    }

    /** Volume keys work as a shutter, like the stock camera. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) takePhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- permissions ----------

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPerm() =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun isLocationOn() =
        LocationManagerCompat.isLocationEnabled(getSystemService(LOCATION_SERVICE) as LocationManager)

    private fun onPermissionsResult() {
        if (!granted(Manifest.permission.CAMERA)) {
            AlertDialog.Builder(this)
                .setMessage(R.string.need_camera)
                .setPositiveButton(R.string.open_settings) { _, _ -> openAppSettings() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setCancelable(false)
                .show()
            return
        }
        startCamera()
        if (hasLocationPerm()) tracker.start()
        else Toast.makeText(this, R.string.need_location, Toast.LENGTH_LONG).show()
        refreshUi()
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
    }

    // ---------- camera ----------

    private fun startCamera() {
        if (!granted(Manifest.permission.CAMERA)) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val selector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = Preview.Builder()
                .setResolutionSelector(selector)
                .build()
                .also { it.surfaceProvider = b.previewView.surfaceProvider }

            // Cap at ~12 MP: plenty for evidence photos and safe for phone memory.
            val captureSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(4000, 3000),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(captureSelector)
                .setFlashMode(flashMode)
                .build()

            val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, cameraSelector, preview, capture)
                imageCapture = capture
            } catch (e: Exception) {
                if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    lensFacing = CameraSelector.LENS_FACING_BACK
                    startCamera()
                }
            }
            b.btnFlash.visibility =
                if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.INVISIBLE
        }, ContextCompat.getMainExecutor(this))
    }

    private fun cycleFlash() {
        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = flashMode
        b.btnFlash.setImageResource(
            when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> R.drawable.ic_flash_auto
                ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash_on
                else -> R.drawable.ic_flash_off
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val z = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                cam.cameraControl.setZoomRatio(z * d.scaleFactor)
                return true
            }
        })
        b.stampOverlay.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP && !scale.isInProgress && ev.pointerCount == 1) {
                val point = b.previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
            }
            true
        }
    }

    // ---------- capture ----------

    private fun currentStamp(now: Long = System.currentTimeMillis(), live: Boolean = false): StampData {
        val loc = if (tracker.isFresh(now)) tracker.location else null
        return StampData(
            timeMillis = now,
            address = if (loc != null) tracker.address else null,
            lat = loc?.latitude,
            lng = loc?.longitude,
            accuracyM = loc?.accuracy,
            noLocationText = if (live) getString(R.string.loc_waiting) else "Không có định vị",
        )
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        // Freeze time and place at the moment of the press.
        val stamp = currentStamp()
        b.btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        sound.play(MediaActionSound.SHUTTER_CLICK)
        b.flashCurtain.animate().cancel()
        b.flashCurtain.alpha = 0.85f
        b.flashCurtain.animate().alpha(0f).setDuration(220).start()

        capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val uri = try {
                    val rotation = image.imageInfo.rotationDegrees
                    val raw: Bitmap = image.use { it.toBitmap() }
                    PhotoSaver.save(this@MainActivity, PhotoSaver.upright(raw, rotation), stamp)
                } catch (t: Throwable) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, getString(R.string.save_failed) + ": " + t.message, Toast.LENGTH_LONG).show()
                    }
                    return
                }
                runOnUiThread { showThumb(uri) }
            }

            override fun onError(e: ImageCaptureException) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, getString(R.string.save_failed) + ": " + e.message, Toast.LENGTH_LONG).show()
                }
            }
        })
    }

    // ---------- gallery thumbnail ----------

    private fun showThumb(uri: Uri) {
        lastUri = uri
        cameraExecutor.execute {
            val bmp = try {
                contentResolver.loadThumbnail(uri, Size(240, 240), null)
            } catch (_: Exception) { null }
            runOnUiThread {
                if (bmp != null) {
                    b.thumb.setImageBitmap(bmp)
                    b.thumb.scaleX = 0.7f; b.thumb.scaleY = 0.7f
                    b.thumb.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
                }
            }
        }
    }

    private fun loadLastThumb() {
        if (lastUri != null) return
        cameraExecutor.execute {
            val uri = try {
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Images.Media._ID),
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("${PhotoSaver.RELATIVE_PATH}%"),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    if (c.moveToFirst())
                        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                    else null
                }
            } catch (_: Exception) { null }
            if (uri != null) runOnUiThread { if (lastUri == null) showThumb(uri) }
        }
    }

    private fun openLastPhoto() {
        val uri = lastUri ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: Exception) { }
    }

    // ---------- status ----------

    private fun refreshUi() {
        b.stampOverlay.data = currentStamp(live = true)

        val (text, color) = when {
            !hasLocationPerm() -> getString(R.string.loc_denied) to R.color.bad
            !isLocationOn() -> getString(R.string.loc_off) to R.color.bad
            !tracker.isFresh() -> getString(R.string.loc_waiting) to R.color.warn
            else -> {
                val acc = tracker.location?.accuracy?.toInt() ?: 0
                val label = if (tracker.address != null) "Đã định vị  ·  ±$acc m" else "Có tọa độ  ·  ±$acc m"
                label to (if (acc <= 30) R.color.ok else R.color.warn)
            }
        }
        b.locPill.text = text
        val dot = ContextCompat.getDrawable(this, R.drawable.ic_pin)!!.mutate()
        dot.setTint(ContextCompat.getColor(this, color))
        val px = (14 * resources.displayMetrics.density).toInt()
        dot.setBounds(0, 0, px, px)
        b.locPill.setCompoundDrawablesRelative(dot, null, null, null)

        val autoTime = Settings.Global.getInt(contentResolver, Settings.Global.AUTO_TIME, 1) == 1
        b.timePill.visibility = if (autoTime) View.GONE else View.VISIBLE
    }
}
