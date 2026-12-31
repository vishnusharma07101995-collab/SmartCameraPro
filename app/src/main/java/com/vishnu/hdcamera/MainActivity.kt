package com.vishnu.hdcamera

import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity(), SensorEventListener {

    private enum class Mode(val title: String) {
        PHOTO("फ़ोटो"), PORTRAIT("पोर्ट्रेट"), NIGHT("नाइट"), HDR("HDR"), PRO("प्रो"), VIDEO("वीडियो")
    }

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var thumb: ImageView
    private lateinit var shutter: View
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var status: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var proPanel: LinearLayout

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var countdown: CountDownTimer? = null

    private var mode = Mode.PHOTO
    private var lens = CameraSelector.LENS_FACING_BACK
    private var softwarePortrait = false
    private var lastUri: Uri? = null
    private var lastMime = "image/jpeg"
    private var rotation = Surface.ROTATION_0
    private val worker = Executors.newSingleThreadExecutor()
    private val sound = MediaActionSound()
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    // Pro mode values: null = automatic
    private var iso: Int? = null
    private var exposureNs: Long? = null
    private var focusDistance: Float? = null
    private var whiteBalance = CameraMetadata.CONTROL_AWB_MODE_AUTO

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                rotation = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rotation
                videoCapture?.targetRotation = rotation
            }
        }
    }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (granted(Manifest.permission.CAMERA)) startCamera()
        else toast("कैमरा की अनुमति ज़रूरी है")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        loadLastPhoto()
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { granted(it) }) startCamera() else permissions.launch(needed)
    }

    override fun onResume() {
        super.onResume()
        orientation.enable()
        val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        orientation.disable()
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        cancelCountdown()
        recording?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        sound.release()
    }

    override fun onSensorChanged(e: SensorEvent) {
        var a = Math.toDegrees(kotlin.math.atan2(e.values[0].toDouble(), e.values[1].toDouble())).toFloat()
        // measure tilt from the nearest right angle so landscape works too
        a -= Math.round(a / 90f) * 90f
        overlay.roll = a
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val volume = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (volume && prefs.getBoolean("volumeKey", true)) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------- UI ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun circle(fill: Int, stroke: Int = 0, strokeColor: Int = Color.WHITE) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

    private fun label(text: String, size: Float = 14f, click: (() -> Unit)? = null) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
        if (click != null) setOnClickListener { click() }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this)
        overlay = OverlayView(this).apply {
            grid = prefs.getInt("grid", 1)
            showLevel = prefs.getBoolean("level", true)
        }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        // Top bar
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER; setBackgroundColor(0x55000000) }
        flashBtn = label("⚡ बंद") { cycleFlash() }
        timerBtn = label("⏱ बंद") { cycleTimer() }
        ratioBtn = label(ratioName()) { cycleRatio() }
        val gridBtn = label("▦ ग्रिड") {
            overlay.grid = (overlay.grid + 1) % 4
            prefs.edit().putInt("grid", overlay.grid).apply()
            toast(listOf("ग्रिड बंद", "3×3 ग्रिड", "4×4 ग्रिड", "गोल्डन रेशियो")[overlay.grid])
        }
        val settingsBtn = label("⚙", 22f) { showSettings() }
        for (v in listOf(flashBtn, timerBtn, ratioBtn, gridBtn, settingsBtn)) {
            top.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        status = label("", 18f)
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(90) })

        // Bottom area
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x55000000)
        }
        proPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        zoomRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        modeRow = LinearLayout(this)
        val modeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(modeRow)
        }
        modeRow.gravity = Gravity.CENTER
        for (m in Mode.values()) modeRow.addView(label(m.title, 15f) { setMode(m) })

        val controls = FrameLayout(this).apply { setPadding(dp(28), dp(8), dp(28), dp(16)) }
        thumb = ImageView(this).apply {
            background = circle(0xFF333333.toInt(), 2)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            setOnClickListener { openGallery() }
        }
        shutter = View(this).apply { setOnClickListener { onShutter() } }
        val switchBtn = label("⟲", 28f) { switchCamera() }.apply {
            background = circle(0x66000000, 1)
            setPadding(0, 0, 0, dp(4))
        }
        controls.addView(thumb, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.START or Gravity.CENTER_VERTICAL))
        controls.addView(shutter, FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER))
        controls.addView(switchBtn, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.END or Gravity.CENTER_VERTICAL))

        bottom.addView(proPanel)
        bottom.addView(zoomRow)
        bottom.addView(modeScroll)
        bottom.addView(controls)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            top.setPadding(0, safe.top, 0, 0)
            bottom.setPadding(0, 0, 0, safe.bottom)
            insets
        }
        setContentView(root)
        setupGestures()
        refreshShutter()
        highlightMode()
    }

    private fun setupGestures() {
        var pinched = false
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val z = cam.cameraInfo.zoomState.value ?: return true
                cam.cameraControl.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                return true
            }
        })
        previewView.setOnTouchListener { v, e ->
            pinch.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) pinched = false
            if (e.pointerCount > 1) pinched = true
            if (e.actionMasked == MotionEvent.ACTION_UP && !pinched) {
                val lock = e.eventTime - e.downTime > 600
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                val action = FocusMeteringAction.Builder(point)
                if (lock) action.disableAutoCancel()
                camera?.cameraControl?.startFocusAndMetering(action.build())
                overlay.showFocus(e.x, e.y)
                if (lock) toast("फ़ोकस लॉक")
                v.performClick()
            }
            true
        }
    }

    private fun refreshShutter() {
        shutter.background = when {
            recording != null -> GradientDrawable().apply {
                setColor(Color.RED); cornerRadius = dp(20).toFloat(); setStroke(dp(6), Color.WHITE)
            }
            mode == Mode.VIDEO -> circle(Color.RED, 5)
            else -> circle(Color.WHITE, 5, 0xFF888888.toInt())
        }
    }

    private fun highlightMode() {
        for ((i, m) in Mode.values().withIndex()) {
            (modeRow.getChildAt(i) as TextView).setTextColor(if (m == mode) Color.YELLOW else Color.WHITE)
        }
    }

    // ---------------- Camera ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            val ext = ExtensionsManager.getInstanceAsync(this, p)
            ext.addListener({
                extensions = runCatching { ext.get() }.getOrNull()
                bind()
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun ratioSetting() = prefs.getInt("ratio", 0) // 0 = 4:3, 1 = 16:9, 2 = full
    private fun ratioName() = listOf("4:3", "16:9", "फ़ुल")[ratioSetting()]

    private fun resolutionSelector(highest: Boolean): ResolutionSelector {
        val aspect = if (ratioSetting() == 0) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
        val b = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(aspect, AspectRatioStrategy.FALLBACK_RULE_AUTO))
        if (highest) {
            b.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            b.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
        }
        return b.build()
    }

    private fun bind() {
        val p = provider ?: return
        recording?.stop()
        p.unbindAll()
        imageCapture = null
        videoCapture = null
        softwarePortrait = false

        var selector = CameraSelector.Builder().requireLensFacing(lens).build()
        if (!p.hasCamera(selector)) {
            lens = CameraSelector.LENS_FACING_BACK
            selector = CameraSelector.DEFAULT_BACK_CAMERA
        }
        val wanted = when (mode) {
            Mode.PORTRAIT -> ExtensionMode.BOKEH
            Mode.NIGHT -> ExtensionMode.NIGHT
            Mode.HDR -> ExtensionMode.HDR
            // Photo mode: use the phone maker's own multi-frame processing when offered
            Mode.PHOTO -> if (prefs.getBoolean("smart", true)) bestPhotoExtension(selector) else ExtensionMode.NONE
            else -> ExtensionMode.NONE
        }
        var usingExtension = false
        val ext = extensions
        if (wanted != ExtensionMode.NONE) {
            if (ext != null && ext.isExtensionAvailable(selector, wanted)) {
                selector = ext.getExtensionEnabledCameraSelector(selector, wanted)
                usingExtension = true
            } else if (mode == Mode.PORTRAIT) {
                softwarePortrait = true
                toast("पोर्ट्रेट: व्यक्ति पर फ़ोकस, पीछे ब्लर")
            } else if (mode != Mode.PHOTO) {
                toast("इस फ़ोन में ${mode.title} मोड का सपोर्ट नहीं है")
            }
        }

        previewView.scaleType =
            if (ratioSetting() == 2) PreviewView.ScaleType.FILL_CENTER else PreviewView.ScaleType.FIT_CENTER
        overlay.ratio = listOf(4f / 3f, 16f / 9f, 0f)[ratioSetting()]

        val preview = Preview.Builder()
            .setResolutionSelector(resolutionSelector(false))
            .build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val group = UseCaseGroup.Builder().addUseCase(preview)

        if (mode == Mode.VIDEO) {
            val quality = if (prefs.getBoolean("uhd", true)) Quality.UHD else Quality.FHD
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))
                )
                .setAspectRatio(if (ratioSetting() == 0) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9)
                .build()
            videoCapture = VideoCapture.withOutput(recorder).also {
                it.targetRotation = rotation
                group.addUseCase(it)
            }
        } else {
            val b = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(prefs.getInt("jpeg", 100))
                .setTargetRotation(rotation)
            if (!usingExtension) {
                b.setResolutionSelector(resolutionSelector(true))
                highQualityProcessing(b, p, selector)
            }
            imageCapture = b.build().also { group.addUseCase(it) }
        }
        if (ratioSetting() == 2) previewView.viewPort?.let { group.setViewPort(it) }

        try {
            camera = p.bindToLifecycle(this, selector, group.build())
        } catch (e: Exception) {
            toast("कैमरा शुरू नहीं हुआ: ${e.message}")
            return
        }
        applyFlash()
        buildZoomRow()
        iso = null; exposureNs = null; focusDistance = null
        whiteBalance = CameraMetadata.CONTROL_AWB_MODE_AUTO
        buildProPanel()
    }

    private fun bestPhotoExtension(selector: CameraSelector): Int {
        val ext = extensions ?: return ExtensionMode.NONE
        return listOf(ExtensionMode.AUTO, ExtensionMode.HDR)
            .firstOrNull { ext.isExtensionAvailable(selector, it) } ?: ExtensionMode.NONE
    }

    /** Ask the camera for its best noise reduction, sharpening and lens correction. */
    private fun highQualityProcessing(b: ImageCapture.Builder, p: ProcessCameraProvider, selector: CameraSelector) {
        val cameraInfo = selector.filter(p.availableCameraInfos).firstOrNull() ?: return
        val info = Camera2CameraInfo.from(cameraInfo)
        val extender = Camera2Interop.Extender(b)
        fun set(key: CaptureRequest.Key<Int>, available: CameraCharacteristics.Key<IntArray>, value: Int) {
            if (info.getCameraCharacteristic(available)?.contains(value) == true) {
                extender.setCaptureRequestOption(key, value)
            }
        }
        set(CaptureRequest.NOISE_REDUCTION_MODE,
            CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        set(CaptureRequest.EDGE_MODE,
            CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
            CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
            CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    }

    /** What this phone really lets third-party apps capture. */
    private fun showCameraInfo() {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        fun mp(s: android.util.Size) = "%d×%d (%.1f MP)".format(s.width, s.height, s.width * s.height / 1e6)
        val text = StringBuilder("फ़ोन: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            val front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = map.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
                map.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty()
            val best = sizes.maxByOrNull { it.width.toLong() * it.height } ?: continue
            text.append("\nकैमरा $id (${if (front) "आगे" else "पीछे"}): ${mp(best)}")
            if (Build.VERSION.SDK_INT >= 31) {
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    ?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height }
                    ?.let { text.append("\n   सेंसर का फ़ुल मोड: ${mp(it)}") }
            }
        }
        AlertDialog.Builder(this).setTitle("कैमरा जानकारी").setMessage(text)
            .setPositiveButton("ठीक है", null).show()
    }

    /** Show the real resolution and size of the saved photo. */
    private fun reportPhoto(uri: Uri) {
        runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, o)
                toast("%d×%d · %.1f MP · %.1f MB".format(
                    o.outWidth, o.outHeight, o.outWidth * o.outHeight / 1e6, it.statSize / 1048576.0))
            }
        }
    }

    private fun setMode(m: Mode) {
        if (recording != null || m == mode) return
        cancelCountdown()
        mode = m
        highlightMode()
        refreshShutter()
        bind()
    }

    private fun switchCamera() {
        if (recording != null) return
        cancelCountdown()
        lens = if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
        else CameraSelector.LENS_FACING_BACK
        bind()
    }

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        val cam = camera ?: return
        val z = cam.cameraInfo.zoomState.value ?: return
        for (r in floatArrayOf(0.6f, 1f, 2f, 5f, 10f)) {
            if (r < z.minZoomRatio - 0.05f || r > z.maxZoomRatio) continue
            val name = if (r < 1f) "0.6×" else "${r.toInt()}×"
            zoomRow.addView(label(name) { cam.cameraControl.setZoomRatio(r.coerceAtLeast(z.minZoomRatio)) })
        }
    }

    // ---------------- Pro controls ----------------

    private fun slider(title: String, max: Int, start: Int, text: (Int) -> String, change: (Int) -> Unit) {
        val name = label("$title: ${text(start)}", 12f).apply { setPadding(0, 0, 0, 0) }
        val bar = SeekBar(this).apply {
            this.max = max
            progress = start
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) {
                    if (!user) return
                    name.text = "$title: ${text(v)}"
                    change(v)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        proPanel.addView(name)
        proPanel.addView(bar)
    }

    private fun buildProPanel() {
        proPanel.removeAllViews()
        proPanel.visibility = if (mode == Mode.PRO) View.VISIBLE else View.GONE
        val cam = camera ?: return
        if (mode != Mode.PRO) return
        val info = Camera2CameraInfo.from(cam.cameraInfo)

        val ev = cam.cameraInfo.exposureState
        if (ev.isExposureCompensationSupported) {
            val low = ev.exposureCompensationRange.lower
            val step = ev.exposureCompensationStep.toFloat()
            slider("EV", ev.exposureCompensationRange.upper - low, -low,
                { "%+.1f".format((it + low) * step) }) { cam.cameraControl.setExposureCompensationIndex(it + low) }
        }
        val isoRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val timeRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val manual = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        if (manual && isoRange != null && timeRange != null) {
            val isos = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400).filter { isoRange.contains(it) }
            slider("ISO", isos.size, 0, { if (it == 0) "Auto" else "${isos[it - 1]}" }) {
                iso = if (it == 0) null else isos[it - 1]
                applyManual()
            }
            val speeds = listOf(4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2, 1)
                .filter { timeRange.contains(1_000_000_000L / it) }
            slider("शटर", speeds.size, 0, { if (it == 0) "Auto" else "1/${speeds[it - 1]}s" }) {
                exposureNs = if (it == 0) null else 1_000_000_000L / speeds[it - 1]
                applyManual()
            }
        }
        val near = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (near > 0f) {
            slider("फ़ोकस", 100, 0, { if (it == 0) "Auto" else "मैनुअल $it%" }) {
                focusDistance = if (it == 0) null else near * it / 100f
                applyManual()
            }
        }
        val wb = listOf(
            "Auto" to CameraMetadata.CONTROL_AWB_MODE_AUTO,
            "धूप" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            "बादल" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            "बल्ब" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
            "ट्यूबलाइट" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
        )
        slider("व्हाइट बैलेंस", wb.size - 1, 0, { wb[it].first }) {
            whiteBalance = wb[it].second
            applyManual()
        }
    }

    private fun applyManual() {
        val cam = camera ?: return
        val o = CaptureRequestOptions.Builder()
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        if (iso != null || exposureNs != null) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso ?: 200)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs ?: (1_000_000_000L / 60))
        }
        focusDistance?.let {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(o.build())
    }

    // ---------------- Flash, timer, ratio, settings ----------------

    private var flash = 0 // off, auto, on, torch

    private fun cycleFlash() {
        flash = (flash + 1) % 4
        applyFlash()
    }

    private fun applyFlash() {
        flashBtn.text = "⚡ " + listOf("बंद", "ऑटो", "चालू", "टॉर्च")[flash]
        imageCapture?.flashMode = when (flash) {
            1 -> ImageCapture.FLASH_MODE_AUTO
            2 -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        val cam = camera ?: return
        if (cam.cameraInfo.hasFlashUnit()) {
            cam.cameraControl.enableTorch(flash == 3 || (mode == Mode.VIDEO && flash == 2))
        }
    }

    private var timer = 0

    private fun cycleTimer() {
        timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 }
        timerBtn.text = if (timer == 0) "⏱ बंद" else "⏱ ${timer}s"
    }

    private fun cycleRatio() {
        if (recording != null) return
        prefs.edit().putInt("ratio", (ratioSetting() + 1) % 3).apply()
        ratioBtn.text = ratioName()
        bind()
    }

    private fun showSettings() {
        val keys = arrayOf("sound", "mirror", "volumeKey", "level", "uhd", "smart")
        val names = arrayOf(
            "शटर की आवाज़", "सेल्फ़ी मिरर सेव करें", "वॉल्यूम बटन से फ़ोटो", "लेवल लाइन", "4K वीडियो (बंद = Full HD)", "स्मार्ट प्रोसेसिंग (बंद = पूरा रेज़ोल्यूशन)"
        )
        val defaults = booleanArrayOf(true, true, true, true, true, true)
        val checked = BooleanArray(keys.size) { prefs.getBoolean(keys[it], defaults[it]) }
        AlertDialog.Builder(this)
            .setTitle("सेटिंग्स")
            .setMultiChoiceItems(names, checked) { _, i, on -> prefs.edit().putBoolean(keys[i], on).apply() }
            .setNeutralButton("फ़ोटो क्वालिटी") { _, _ -> showQuality() }
            .setNegativeButton("कैमरा जानकारी") { _, _ -> showCameraInfo() }
            .setPositiveButton("ठीक है", null)
            .setOnDismissListener {
                overlay.showLevel = prefs.getBoolean("level", true)
                if (mode == Mode.VIDEO || mode == Mode.PHOTO) bind()
            }
            .show()
    }

    private fun showQuality() {
        val values = intArrayOf(100, 95, 85)
        val names = arrayOf("अधिकतम (100)", "बहुत अच्छी (95)", "छोटी फ़ाइल (85)")
        AlertDialog.Builder(this)
            .setTitle("फ़ोटो क्वालिटी")
            .setSingleChoiceItems(names, values.indexOf(prefs.getInt("jpeg", 100))) { d, i ->
                prefs.edit().putInt("jpeg", values[i]).apply()
                d.dismiss()
                bind()
            }
            .show()
    }

    // ---------------- Capture ----------------

    private fun cancelCountdown() {
        countdown?.cancel()
        countdown = null
        status.text = ""
    }

    private fun onShutter() {
        if (recording != null) { recording?.stop(); return }
        if (countdown != null) { cancelCountdown(); return }
        val go = { if (mode == Mode.VIDEO) startVideo() else takePhoto() }
        if (timer == 0) { go(); return }
        countdown = object : CountDownTimer(timer * 1000L, 1000L) {
            override fun onTick(left: Long) { status.text = "${(left + 999) / 1000}" }
            override fun onFinish() { countdown = null; status.text = ""; go() }
        }.start()
    }

    private fun fileName() = "HD_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun imageValues() = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName() + ".jpg")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/SmartCameraPro")
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (prefs.getBoolean("sound", true)) sound.play(MediaActionSound.SHUTTER_CLICK)
        shutter.isEnabled = false
        status.text = "फ़ोन स्थिर रखें…"
        if (softwarePortrait) { takePortrait(capture); return }
        val meta = ImageCapture.Metadata().apply {
            isReversedHorizontal = lens == CameraSelector.LENS_FACING_FRONT && prefs.getBoolean("mirror", true)
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageValues()
        ).setMetadata(meta).build()
        capture.takePicture(options, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    done(result.savedUri, "image/jpeg")
                }
                override fun onError(e: ImageCaptureException) = failed(e)
            })
    }

    private fun takePortrait(capture: ImageCapture) {
        val mirror = lens == CameraSelector.LENS_FACING_FRONT && prefs.getBoolean("mirror", true)
        val quality = prefs.getInt("jpeg", 100)
        capture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val degrees = image.imageInfo.rotationDegrees
                    val crop = image.cropRect
                    val full = image.use { it.toBitmap() }
                    val m = Matrix().apply {
                        postRotate(degrees.toFloat())
                        if (mirror) postScale(-1f, 1f)
                    }
                    var bmp = Bitmap.createBitmap(full, crop.left, crop.top, crop.width(), crop.height(), m, true)
                    // limit memory use on very large sensors (about 12 MP)
                    bmp = Portrait.scale(bmp, 4096)
                    val result = Portrait.apply(bmp, 70)
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageValues())!!
                    contentResolver.openOutputStream(uri)!!.use { result.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                    contentResolver.openFileDescriptor(uri, "rw")?.use {
                        ExifInterface(it.fileDescriptor).apply {
                            setAttribute(
                                ExifInterface.TAG_DATETIME_ORIGINAL,
                                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                            )
                            saveAttributes()
                        }
                    }
                    runOnUiThread { done(uri, "image/jpeg") }
                } catch (e: Throwable) {
                    runOnUiThread { failed(e) }
                }
            }
            override fun onError(e: ImageCaptureException) {
                runOnUiThread { failed(e) }
            }
        })
    }

    private fun startVideo() {
        val vc = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName() + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/SmartCameraPro")
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(this, options)
        if (granted(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            if (event is VideoRecordEvent.Status) {
                val s = event.recordingStats.recordedDurationNanos / 1_000_000_000
                status.text = "● %02d:%02d".format(s / 60, s % 60)
            } else if (event is VideoRecordEvent.Finalize) {
                recording = null
                refreshShutter()
                status.text = ""
                if (event.outputResults.outputUri != Uri.EMPTY) done(event.outputResults.outputUri, "video/mp4")
                else toast("वीडियो सेव नहीं हुआ")
            }
        }
        refreshShutter()
    }

    private fun done(uri: Uri?, mime: String) {
        shutter.isEnabled = true
        status.text = ""
        if (uri == null) return
        lastUri = uri
        lastMime = mime
        showThumb(uri)
        if (mime == "image/jpeg") reportPhoto(uri)
    }

    private fun failed(e: Throwable) {
        shutter.isEnabled = true
        status.text = ""
        toast("फ़ोटो सेव नहीं हुई: ${e.message}")
    }

    // ---------------- Gallery ----------------

    private fun showThumb(uri: Uri) {
        runCatching { contentResolver.loadThumbnail(uri, Size(200, 200), null) }
            .onSuccess { thumb.setImageBitmap(it) }
    }

    private fun loadLastPhoto() {
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        runCatching {
            contentResolver.query(
                base, arrayOf(MediaStore.MediaColumns._ID), null, null,
                MediaStore.MediaColumns.DATE_ADDED + " DESC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val uri = Uri.withAppendedPath(base, c.getLong(0).toString())
                    lastUri = uri
                    showThumb(uri)
                }
            }
        }
    }

    private fun openGallery() {
        val uri = lastUri
        val intent = if (uri != null) {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, lastMime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)
        }
        runCatching { startActivity(intent) }.onFailure { toast("गैलरी ऐप नहीं मिला") }
    }
}
