package app.proofcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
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
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.effects.OverlayEffect
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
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
import java.text.SimpleDateFormat
import java.util.concurrent.ExecutorService
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var tracker: LocationTracker
    private lateinit var cameraExecutor: ExecutorService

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

    private enum class Mode { PHOTO, VIDEO }
    private var mode = Mode.PHOTO
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var torchOn = false
    private var overlayEffect: OverlayEffect? = null
    private val effectThread by lazy { HandlerThread("stamp-overlay").apply { start() } }

    private val audioPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) Toast.makeText(this, R.string.no_audio, Toast.LENGTH_LONG).show()
    }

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
        StampRenderer.init(this)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        tracker = LocationTracker(this) { runOnUiThread { refreshUi() } }

        b.btnShutter.setOnClickListener { onShutter() }
        b.modePhoto.setOnClickListener { setMode(Mode.PHOTO) }
        b.modeVideo.setOnClickListener { setMode(Mode.VIDEO) }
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
        recording?.stop()
        tracker.stop()
        orientationListener.disable()
        b.root.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        super.onDestroy()
        tracker.shutdown()
        cameraExecutor.shutdown()
        overlayEffect?.close()
        effectThread.quitSafely()
    }

    /** Volume keys work as a shutter, like the stock camera. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun setDeviceRotation(deg: Int) {
        // The video's orientation is fixed when recording starts.
        if (deg == deviceRotation || recording != null) return
        deviceRotation = deg
        imageCapture?.targetRotation = surfaceRotation(deg)
        b.stampOverlay.deviceRotation = deg
        // Turn the on-screen controls so they read upright, like the stock camera.
        val target = when (deg) { 90 -> -90f; 180 -> 180f; 270 -> 90f; else -> 0f }
        // Zoom chips turn individually; turning the whole row would push it off-screen.
        val chips = (0 until b.zoomRow.childCount).map { b.zoomRow.getChildAt(it) }
        (listOf<View>(b.btnFlash, b.btnSwitch, b.thumb) + chips).forEach {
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
            val group = UseCaseGroup.Builder().addUseCase(preview)
            var capture: ImageCapture? = null
            var video: VideoCapture<Recorder>? = null
            if (mode == Mode.VIDEO) {
                // 4:3 like the viewfinder (1440x1080 at Full HD), so what you frame is what is recorded.
                val recorder = Recorder.Builder()
                    .setAspectRatio(AspectRatio.RATIO_4_3)
                    .setQualitySelector(
                        QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
                    )
                    .build()
                video = VideoCapture.withOutput(recorder).also {
                    it.targetRotation = surfaceRotation(deviceRotation)
                    group.addUseCase(it)
                }
                // Burn the stamp into every recorded frame.
                group.addEffect(overlayEffect ?: createOverlayEffect().also { overlayEffect = it })
            } else {
                capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(captureSelector)
                    .setFlashMode(flashMode)
                    .build()
                    .also {
                        it.targetRotation = surfaceRotation(deviceRotation)
                        group.addUseCase(it)
                    }
            }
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
                camera = provider.bindToLifecycle(this, cameraSelector, group.build())
                imageCapture = capture
                videoCapture = video
                torchOn = false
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
            updateFlashIcon()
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
                rotation = when (deviceRotation) { 90 -> -90f; 180 -> 180f; 270 -> 90f; else -> 0f }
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
        if (mode == Mode.VIDEO) {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            updateFlashIcon()
            return
        }
        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = flashMode
        updateFlashIcon()
    }

    private fun updateFlashIcon() {
        b.btnFlash.setImageResource(
            if (mode == Mode.VIDEO) {
                if (torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off
            } else when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> R.drawable.ic_flash_auto
                ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash_on
                else -> R.drawable.ic_flash_off
            }
        )
    }

    // ---------- photo / video mode ----------

    private fun onShutter() = if (mode == Mode.VIDEO) toggleRecording() else takePhoto()

    private fun setMode(m: Mode) {
        if (recording != null || m == mode) return
        mode = m
        if (m == Mode.VIDEO && !granted(Manifest.permission.RECORD_AUDIO)) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        val on = ContextCompat.getColor(this, android.R.color.white)
        val off = 0x80FFFFFF.toInt()
        b.modePhoto.setTextColor(if (m == Mode.PHOTO) on else off)
        b.modeVideo.setTextColor(if (m == Mode.VIDEO) on else off)
        b.btnShutter.setBackgroundResource(if (m == Mode.VIDEO) R.drawable.shutter_video else R.drawable.shutter)
        b.modeRow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        refreshUi()
        startCamera()
    }

    private fun createOverlayEffect(): OverlayEffect {
        val effect = OverlayEffect(
            CameraEffect.VIDEO_CAPTURE, 0, Handler(effectThread.looper)
        ) { t -> Log.w("ProofCam", "overlay effect", t) }
        effect.setOnDrawListener { frame ->
            val canvas = frame.overlayCanvas
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val (m, size) = StampRenderer.bufferMatrix(frame.cropRect, frame.rotationDegrees, frame.isMirroring)
            canvas.save()
            canvas.concat(m)
            StampRenderer.draw(canvas, size.width, size.height, currentStamp().copy(showSeconds = true))
            canvas.restore()
            true
        }
        return effect
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked right before enabling audio.
    private fun toggleRecording() {
        recording?.let { it.stop(); return }
        val vc = videoCapture ?: return
        val now = System.currentTimeMillis()
        val name = "ProofCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, PhotoSaver.RELATIVE_PATH)
        }
        val opts = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .apply { if (tracker.isFresh()) tracker.location?.let { setLocation(it) } }
            .build()
        vc.targetRotation = surfaceRotation(deviceRotation)
        var pending = vc.output.prepareRecording(this, opts)
        if (granted(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        b.btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        recording = pending.start(ContextCompat.getMainExecutor(this)) { onRecordEvent(it) }
        setRecordingUi(true)
    }

    private fun onRecordEvent(ev: VideoRecordEvent) {
        when (ev) {
            is VideoRecordEvent.Status -> {
                val sec = ev.recordingStats.recordedDurationNanos / 1_000_000_000
                b.recTimer.text = String.format(Locale.US, "● %02d:%02d", sec / 60, sec % 60)
            }
            is VideoRecordEvent.Finalize -> {
                recording = null
                setRecordingUi(false)
                val uri = ev.outputResults.outputUri
                if (uri != Uri.EMPTY) showThumb(uri)
                if (ev.hasError() && uri == Uri.EMPTY) {
                    Toast.makeText(this, getString(R.string.video_failed) + " (${ev.error})", Toast.LENGTH_LONG).show()
                }
            }
            else -> {}
        }
    }

    private fun setRecordingUi(on: Boolean) {
        b.btnShutter.setBackgroundResource(if (on) R.drawable.shutter_recording else R.drawable.shutter_video)
        b.recTimer.text = "● 00:00"
        b.recTimer.visibility = if (on) View.VISIBLE else View.GONE
        listOf<View>(b.modeRow, b.btnSwitch, b.thumb).forEach {
            it.isEnabled = !on
            it.animate().alpha(if (on) 0f else 1f).setDuration(150).start()
        }
        b.modePhoto.isEnabled = !on
        b.modeVideo.isEnabled = !on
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
        cameraExecutor.execute {
            val uri = PhotoStore.list(this, limit = 1).firstOrNull()?.uri
            runOnUiThread {
                if (uri != null) showThumb(uri)
                else { lastUri = null; b.thumb.setImageDrawable(null) }
            }
        }
    }

    private fun openLastPhoto() {
        startActivity(Intent(this, GalleryActivity::class.java))
    }

    // ---------- status ----------

    private fun refreshUi() {
        b.stampOverlay.data = currentStamp(live = true).copy(showSeconds = mode == Mode.VIDEO)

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
