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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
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
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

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

    /** Physical rotation of the phone, clockwise: 0, 90 (left side up), 180, 270. */
    private var deviceRotation = 0

    /** Camera id of a separate ultra-wide back camera, if the phone exposes one to apps. */
    private var ultraWideId: String? = null
    private var ultraWideRatio = 0.5f
    private var onUltraWide = false

    private data class ZoomPreset(val label: String, val ratio: Float, val ultraWide: Boolean = false)
    private var presets: List<ZoomPreset> = emptyList()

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
                // Hysteresis: only switch once clearly past the 45° boundary.
                var diff = abs(o - deviceRotation) % 360
                if (diff > 180) diff = 360 - diff
                if (diff < 60) return
                setDeviceRotation(((o + 45) / 90 * 90) % 360)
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
            onUltraWide = false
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

    private fun setDeviceRotation(deg: Int) {
        if (deg == deviceRotation) return
        deviceRotation = deg
        imageCapture?.targetRotation = surfaceRotation(deg)
        b.stampOverlay.deviceRotation = deg
        // Turn the on-screen controls so they read upright, like the stock camera.
        val target = when (deg) { 90 -> -90f; 180 -> 180f; 270 -> 90f; else -> 0f }
        listOf<View>(b.btnFlash, b.btnSwitch, b.thumb, b.zoomRow).forEach {
            it.animate().rotation(target).setDuration(250).start()
        }
    }

    private fun surfaceRotation(deg: Int) = when (deg) {
        90 -> Surface.ROTATION_270
        180 -> Surface.ROTATION_180
        270 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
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

            capture.targetRotation = surfaceRotation(deviceRotation)
            ultraWideId = findUltraWide(provider)
            val uwId = ultraWideId
            val cameraSelector = if (onUltraWide && uwId != null && lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.Builder().addCameraFilter { list -> list.filter { cameraId(it) == uwId } }.build()
            } else {
                onUltraWide = false
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, cameraSelector, preview, capture)
                imageCapture = capture
            } catch (e: Exception) {
                if (onUltraWide) {
                    onUltraWide = false
                    ultraWideId = null
                    startCamera()
                    return@addListener
                }
                if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    lensFacing = CameraSelector.LENS_FACING_BACK
                    startCamera()
                }
                return@addListener
            }
            setupZoomPresets()
            b.btnFlash.visibility =
                if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.INVISIBLE
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------- zoom presets ----------

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun cameraId(info: CameraInfo): String? =
        try { Camera2CameraInfo.from(info).cameraId } catch (_: Exception) { null }

    /** A back camera whose field of view is wider than the main one (intrinsic zoom < 1). */
    private fun findUltraWide(provider: ProcessCameraProvider): String? = try {
        provider.availableCameraInfos
            .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            .filter { it.intrinsicZoomRatio != CameraInfo.INTRINSIC_ZOOM_RATIO_UNKNOWN && it.intrinsicZoomRatio < 0.95f }
            .minByOrNull { it.intrinsicZoomRatio }
            ?.let { ultraWideRatio = it.intrinsicZoomRatio; cameraId(it) }
    } catch (_: Exception) { null }

    private fun setupZoomPresets() {
        val cam = camera ?: return
        val zs = cam.cameraInfo.zoomState.value
        val min = zs?.minZoomRatio ?: 1f
        val max = zs?.maxZoomRatio ?: 1f
        val list = mutableListOf<ZoomPreset>()
        if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            when {
                onUltraWide -> list += ZoomPreset(fmt(ultraWideRatio), 1f, ultraWide = true)
                min < 0.95f -> list += ZoomPreset(fmt(min), min)
                ultraWideId != null -> list += ZoomPreset(fmt(ultraWideRatio), 1f, ultraWide = true)
            }
            if (!onUltraWide) {
                list += ZoomPreset("1x", 1f)
                if (max >= 2f) list += ZoomPreset("2x", 2f)
                if (max >= 5f) list += ZoomPreset("5x", 5f) else if (max >= 4f) list += ZoomPreset("4x", 4f)
            } else {
                list += ZoomPreset("1x", 1f)
                list += ZoomPreset("2x", 2f)
            }
        }
        presets = list
        b.zoomRow.removeAllViews()
        b.zoomRow.visibility = if (list.size > 1) View.VISIBLE else View.INVISIBLE
        val size = (32 * resources.displayMetrics.density).toInt()
        for (p in list) {
            val tv = TextView(this).apply {
                text = p.label
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                layoutParams = android.widget.LinearLayout.LayoutParams(size + size / 4, size).apply {
                    marginStart = 2; marginEnd = 2
                }
                setOnClickListener { selectPreset(p) }
            }
            b.zoomRow.addView(tv)
        }
        cam.cameraInfo.zoomState.removeObservers(this)
        cam.cameraInfo.zoomState.observe(this) { highlightZoom(it.zoomRatio) }
        highlightZoom(zs?.zoomRatio ?: 1f)
    }

    private fun selectPreset(p: ZoomPreset) {
        b.zoomRow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        when {
            p.ultraWide && !onUltraWide -> { onUltraWide = true; startCamera() }
            !p.ultraWide && onUltraWide -> {
                onUltraWide = false
                pendingZoom = p.ratio
                startCamera()
            }
            else -> camera?.cameraControl?.setZoomRatio(p.ratio)
        }
    }

    private var pendingZoom: Float? = null

    /** Lights up the preset closest below the current ratio and shows the live value on it. */
    private fun highlightZoom(ratio: Float) {
        pendingZoom?.let { z -> pendingZoom = null; camera?.cameraControl?.setZoomRatio(z); return }
        val idx = presets.indices.lastOrNull { i ->
            val p = presets[i]
            if (onUltraWide) p.ultraWide else !p.ultraWide && ratio >= p.ratio - 0.05f
        } ?: 0
        for (i in presets.indices) {
            val tv = b.zoomRow.getChildAt(i) as? TextView ?: continue
            val sel = i == idx
            tv.background = if (sel) ContextCompat.getDrawable(this, R.drawable.bg_chip_selected) else null
            tv.setTextColor(if (sel) ContextCompat.getColor(this, R.color.accent) else android.graphics.Color.WHITE)
            tv.text = if (sel && !presets[i].ultraWide) fmt(ratio) + "x" else presets[i].label
        }
    }

    private fun fmt(r: Float): String {
        val v = Math.round(r * 10) / 10f
        return if (v == v.toInt().toFloat()) v.toInt().toString() else String.format(Locale.US, "%.1f", v)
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
