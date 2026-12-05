package com.tfcleipzig.tracker.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.tfcleipzig.tracker.detection.Frame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The back camera through Camera2, delivering YUV frames (≈640×480 unless [setFrameWidth]) to a [FrameSink].
 *
 * Frames are asked for, not streamed: while reading, one capture every [readIntervalNs]
 * (5 a second), so sensor and ISP rest in between. The WP5's camera ignores frame durations and
 * frame rate ranges and streams at about 26 fps otherwise, which kept the camera HAL at 70 % CPU
 * and the phone warm. Calibration and sweeps, which score many frames per setting, get a stream
 * ([FAST_FRAME_NS]).
 *
 * The camera is zoomed in ([DEFAULT_ZOOM]): the counters are small, and digital zoom crops the
 * sensor before the frame is scaled down, so every stone gets more pixels. Zoom, exposure and
 * focus go into every request.
 *
 * Opens when the lifecycle owner starts and closes when it stops (screen off), like CameraX did:
 * [com.tfcleipzig.tracker.power.PowerIdle] relies on that to stop the camera on battery.
 */
class CameraPipeline(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
) {
    /** Gets every frame, on the analysis thread; the frame's buffers are reused afterwards. */
    fun interface FrameSink {
        fun onFrame(
            frame: Frame,
            timestampNs: Long,
        )
    }

    /** Zoom the camera runs at and its range; for the HUD. */
    data class Zoom(
        val ratio: Float,
        val min: Float,
        val max: Float,
    )

    /** Called on the main thread whenever the zoom is set. */
    var onZoom: (Zoom) -> Unit = {}

    /**
     * Auto exposure with compensation (in [step] EV per index; only the camera sweep uses it) and
     * whether exposure and white balance are locked.
     */
    data class Exposure(
        val index: Int,
        val range: IntRange,
        val step: Float,
        val locked: Boolean,
    )

    /** Called on the main thread whenever auto exposure is set. */
    var onExposure: (Exposure) -> Unit = {}

    /** What every request asks for. Changed on the main thread, read on the camera thread. */
    private data class Settings(
        val zoom: Float = DEFAULT_ZOOM,
        /** Manual exposure (ns, iso), or null for auto exposure with [compensation]. */
        val manual: Pair<Long, Int>? = null,
        val compensation: Int = 0,
        val aeLocked: Boolean = false,
        val awbLocked: Boolean = false,
        /** Between captures; [FAST_FRAME_NS] or less means a stream. */
        val intervalNs: Long = FAST_FRAME_NS,
        /** Focus region once [focusOn] ran, else continuous autofocus. */
        val focus: MeteringRectangle? = null,
        /** Fixed lens position in diopters (1 / metres), autofocus off; wins over [focus]. */
        val lensDiopters: Float? = null,
        /** Noise reduction and sharpening, by name ([NOISE_MODES], [EDGE_MODES]). */
        val noise: String = DEFAULT_PROCESSING,
        val edge: String = DEFAULT_PROCESSING,
    )

    @Volatile private var settings = Settings()

    /** Width of the frames asked for; the camera's nearest 4:3 YUV size not smaller ([frameSize]). */
    @Volatile var frameWidth: Int = ANALYSIS_SIZE.width
        private set

    /** The size frames come at, once the camera is open. */
    @Volatile var openSize: Size? = null
        private set

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraId: String? = manager.cameraIdList.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_BACK }
    private val characteristics = cameraId?.let { manager.getCameraCharacteristics(it) }
    private val activeArray: Rect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 1, 1)

    private val cameraThread = HandlerThread("camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val analysing = AtomicBoolean(false)
    private val copier = FrameCopier()

    private var sink: FrameSink? = null

    /** Off: the camera stays closed even while the lifecycle is started ([setEnabled]). */
    @Volatile private var enabled = true
    private var onBound: (() -> Unit)? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    /** Full-size JPEGs through the camera's photo path, for [takePhoto]. */
    private var jpegReader: ImageReader? = null
    private var photoCallback: ((ByteArray?) -> Unit)? = null
    private var streaming = false
    private var nextCapture: Runnable? = null

    /** When the last single capture was sent; the next goes one interval later. */
    private var lastSingleMs = 0L

    /** Focus trigger to send with the next request, and who to tell how it went. */
    private var pendingFocus: ((Boolean) -> Unit)? = null
    private var focusWatch: ((Boolean) -> Unit)? = null

    /** White balance settles while streaming after the camera opens, then follows [Settings.awbLocked]. */
    private var awbSettledAtMs = 0L

    init {
        lifecycleOwner.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (sink != null && enabled) cameraHandler.post { open() }
                }

                override fun onStop(owner: LifecycleOwner) {
                    cameraHandler.post { close() }
                }
            },
        )
    }

    /**
     * Starts delivering frames to [sink] at [zoomRatio]; opens the camera now if the lifecycle is
     * started, else when it starts. [onBound] runs once, on the main thread, when the first
     * session is ready.
     */
    fun start(
        sink: FrameSink,
        zoomRatio: Float = DEFAULT_ZOOM,
        onBound: () -> Unit = {},
    ) {
        this.sink = sink
        this.onBound = onBound
        setZoom(zoomRatio)
        if (enabled && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) cameraHandler.post { open() }
    }

    /**
     * Turns the camera off (closed, whatever the lifecycle does) or on again (opens if the
     * lifecycle is started). For holding back while the battery charges. Main thread.
     */
    fun setEnabled(on: Boolean) {
        enabled = on
        cameraHandler.post {
            when {
                !on -> close()
                sink != null && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> open()
            }
        }
    }

    /** Noise reduction levels the camera offers, weakest first ([NOISE_MODES]). */
    fun noiseModes(): List<String> = offered(NOISE_MODES, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)

    /** Sharpening levels the camera offers, weakest first ([EDGE_MODES]). */
    fun edgeModes(): List<String> = offered(EDGE_MODES, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)

    /** Noise reduction and sharpening in use, by name. */
    val noise get() = settings.noise
    val edge get() = settings.edge

    /** Sets noise reduction and sharpening by name; unknown or unoffered names are ignored. Main thread. */
    fun setProcessing(
        noise: String,
        edge: String,
    ) {
        update {
            it.copy(
                noise = noise.takeIf { n -> n in noiseModes() } ?: it.noise,
                edge = edge.takeIf { e -> e in edgeModes() } ?: it.edge,
            )
        }
        Log.i(TAG, "noise reduction $noise, sharpening $edge")
    }

    private fun offered(
        modes: Map<String, Int>,
        key: CameraCharacteristics.Key<IntArray>,
    ): List<String> {
        val available = characteristics?.get(key) ?: return emptyList()
        return modes.filterValues { it in available }.keys.toList()
    }

    /** The zoom range. */
    fun zoomRange(): ClosedFloatingPointRange<Float>? =
        characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower..it.upper }

    /** The exposure compensation range; null if the camera has none. */
    fun exposureRange(): IntRange? =
        characteristics
            ?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?.takeIf { it.lower != it.upper }
            ?.let { it.lower..it.upper }

    /**
     * Auto exposure at compensation [index], clamped to the camera's range, with exposure and
     * white balance locked or not. Streams (the sweep scores many frames). Main thread.
     */
    fun setExposure(
        index: Int,
        locked: Boolean,
    ): Exposure {
        val range = exposureRange() ?: 0..0
        val step = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val exposure = Exposure(index.coerceIn(range), range, step, locked)
        update { it.copy(manual = null, compensation = exposure.index, aeLocked = locked, awbLocked = locked, intervalNs = FAST_FRAME_NS) }
        Log.i(TAG, "exposure ${exposure.index} (${exposure.index * step} EV), ${if (locked) "locked" else "auto"}")
        onExposure(exposure)
        return exposure
    }

    /**
     * Manual exposure: auto exposure off, the sensor at [exposureNs] and [iso], white balance
     * locked. Auto exposure meters the whole frame, mostly dark floor around a lit table, and
     * overexposes the counters. [frameDurationNs] is the time between frames: [SLOW_FRAME_NS]
     * while reading (single captures), [FAST_FRAME_NS] while calibrating (a stream). Main thread.
     */
    fun setManualExposure(
        exposureNs: Long,
        iso: Int,
        frameDurationNs: Long = FAST_FRAME_NS,
    ): Boolean {
        update { it.copy(manual = exposureNs to iso, aeLocked = false, awbLocked = true, intervalNs = frameDurationNs) }
        Log.i(TAG, "manual exposure ${exposureNs / 1000} us, iso $iso, a frame every ${frameDurationNs / 1_000_000} ms")
        return true
    }

    /**
     * Focuses once on the region around ([x], [y]) of the camera frame (0..1, as the frames come,
     * before turning), [size] wide, and keeps the lens there. Continuous autofocus judges the
     * whole frame; the counters are what matter. Once autofocus locks, the lens is fixed where it
     * ended up ([setLensDiopters]). [onResult] gets whether the camera reports it in focus and the
     * lens position it fixed, on the main thread.
     */
    fun focusOn(
        x: Float,
        y: Float,
        size: Float,
        onResult: (Boolean, Float?) -> Unit = { _, _ -> },
    ): Boolean {
        if (device == null) return false
        val w = activeArray.width()
        val h = activeArray.height()
        val half = (size * minOf(w, h) / 2).toInt()
        val cx = activeArray.left + (x * w).toInt()
        val cy = activeArray.top + (y * h).toInt()
        val region =
            MeteringRectangle(
                Rect(
                    (cx - half).coerceIn(activeArray.left, activeArray.right - 1),
                    (cy - half).coerceIn(activeArray.top, activeArray.bottom - 1),
                    (cx + half).coerceIn(activeArray.left + 1, activeArray.right),
                    (cy + half).coerceIn(activeArray.top + 1, activeArray.bottom),
                ),
                MeteringRectangle.METERING_WEIGHT_MAX,
            )
        cameraHandler.post {
            settings = settings.copy(focus = region, lensDiopters = null)
            pendingFocus = { ok ->
                val fixed = lensNow.takeIf { ok }
                if (fixed != null) settings = settings.copy(lensDiopters = fixed)
                Log.i(TAG, "focus on (%.2f, %.2f) size %.2f: %s, lens %s".format(x, y, size, if (ok) "in focus" else "not in focus", fixed))
                ContextCompat.getMainExecutor(context).execute { onResult(ok, fixed) }
            }
            requestFrames()
        }
        return true
    }

    /** Lens fixed at [diopters] (clamped to the lens' range), autofocus off; null: autofocus again. Main thread. */
    fun setLensDiopters(diopters: Float?) {
        val d = diopters?.coerceIn(0f, minFocusDiopters)
        update { it.copy(lensDiopters = d) }
        Log.i(TAG, "lens ${d?.let { "fixed at $it dpt" } ?: "autofocus"}")
    }

    /** Nearest the lens focuses, in diopters; 0 if it can't focus at all. */
    val minFocusDiopters: Float = characteristics?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    /** Lens position the camera last reported, in diopters. */
    @Volatile var lensNow: Float? = null
        private set

    /** The fixed lens position asked for, or null with autofocus. */
    val lensFixed get() = settings.lensDiopters

    /** Sets the zoom, clamped to the camera's range. Main thread. */
    fun setZoom(ratio: Float): Zoom {
        val range = zoomRange() ?: 1f..1f
        val zoom = Zoom(ratio.coerceIn(range.start, range.endInclusive), range.start, range.endInclusive)
        update { it.copy(zoom = zoom.ratio) }
        Log.i(TAG, "zoom ${zoom.ratio} (range ${range.start}..${range.endInclusive})")
        onZoom(zoom)
        return zoom
    }

    /** Closes the camera; it opens again when the lifecycle starts or on [start]. */
    fun stop() {
        cameraHandler.post { close() }
    }

    fun shutdown() {
        cameraHandler.post { close() }
        cameraThread.quitSafely()
        analysisExecutor.shutdown()
    }

    private fun update(change: (Settings) -> Settings) {
        cameraHandler.post {
            settings = change(settings)
            requestFrames()
        }
    }

    private fun facing(id: String) = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)

    /** The camera's 4:3 YUV sizes up to [MAX_FRAME_WIDTH], smallest first. */
    fun frameSizes(): List<Size> =
        characteristics
            ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            .orEmpty()
            .filter { it.width * 3 == it.height * 4 && it.width <= MAX_FRAME_WIDTH }
            .sortedBy { it.width }

    /** Frames at the 4:3 size nearest [width], not smaller; reopens the camera if it is open. Main thread. */
    fun setFrameWidth(width: Int) {
        frameWidth = width
        cameraHandler.post {
            if (device == null) return@post
            close()
            open()
        }
    }

    /** Tries [open] again a little later, e.g. after the camera was refused or lost. */
    private val retryOpen = Runnable { open() }

    private fun scheduleRetry() {
        cameraHandler.removeCallbacks(retryOpen)
        cameraHandler.postDelayed(retryOpen, RETRY_MS)
    }

    /** The 4:3 YUV size nearest [frameWidth], not smaller. */
    private fun frameSize(): Size =
        frameSizes().filter { it.width >= frameWidth }.minByOrNull { it.width }
            ?: frameSizes().lastOrNull()
            ?: ANALYSIS_SIZE

    @SuppressLint("MissingPermission") // the activity asks for the camera before start()
    private fun open() {
        if (!enabled || device != null || cameraId == null) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        try {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        configure(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "camera disconnected, retrying")
                        camera.close()
                        if (device === camera) device = null
                        scheduleRetry()
                    }

                    override fun onError(
                        camera: CameraDevice,
                        error: Int,
                    ) {
                        Log.w(TAG, "camera error $error, retrying")
                        camera.close()
                        if (device === camera) device = null
                        scheduleRetry()
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            // CameraAccessException, SecurityException ("from background" when started with the
            // screen off) and the like: the tracker is the home app, a crash leaves the phone on
            // Android's home picker. Try again while the activity is visible.
            Log.w(TAG, "camera open failed, retrying: ${e.message}")
            scheduleRetry()
        }
    }

    private fun configure(camera: CameraDevice) {
        val size = frameSize()
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3).also { this.reader = it }
        reader.setOnImageAvailableListener({ onImage(it) }, cameraHandler)
        val jpegSize =
            characteristics
                ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height }
        val jpeg = jpegSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 1) }
        jpegReader = jpeg
        jpeg?.setOnImageAvailableListener({ onJpeg(it) }, cameraHandler)
        val config =
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOfNotNull(OutputConfiguration(reader.surface), jpeg?.let { OutputConfiguration(it.surface) }),
                { cameraHandler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        openSize = size
                        streaming = false
                        awbSettledAtMs = SystemClock.elapsedRealtime() + AWB_SETTLE_MS
                        Log.i(TAG, "camera open, ${size.width}x${size.height}")
                        requestFrames()
                        onBound?.let { callback ->
                            onBound = null
                            ContextCompat.getMainExecutor(context).execute(callback)
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.w(TAG, "camera session failed")
                    }
                },
            )
        camera.createCaptureSession(config)
    }

    private fun close() {
        nextCapture?.let { cameraHandler.removeCallbacks(it) }
        nextCapture = null
        streaming = false
        session?.close()
        session = null
        device?.close()
        device = null
        reader?.close()
        reader = null
        jpegReader?.close()
        jpegReader = null
        photoCallback?.invoke(null)
        photoCallback = null
        openSize = null
    }

    /**
     * Brings the camera in line with [settings]: a repeating request when streaming, else the
     * next single capture (now, or when the interval is up).
     */
    private fun requestFrames() {
        val s = session ?: return
        // Autofocus sweeps the lens over many frames: stream while it runs, even between stills.
        val focusing = pendingFocus != null || focusWatch != null
        val stream = focusing || settings.intervalNs <= FAST_FRAME_NS || SystemClock.elapsedRealtime() < awbSettledAtMs
        nextCapture?.let { cameraHandler.removeCallbacks(it) }
        nextCapture = null
        try {
            if (stream) {
                // The focus trigger goes out once, not with every frame of the stream.
                if (pendingFocus != null) {
                    s.capture(request(), results, cameraHandler)
                    cameraHandler.removeCallbacks(focusTimeout)
                    cameraHandler.postDelayed(focusTimeout, FOCUS_TIMEOUT_MS)
                }
                s.setRepeatingRequest(request(), results, cameraHandler)
                streaming = true
                // Re-check once white balance has had its time, to stop streaming if reading.
                val settle = awbSettledAtMs - SystemClock.elapsedRealtime()
                if (settle > 0) schedule(settle) { requestFrames() }
            } else {
                if (streaming) {
                    s.stopRepeating()
                    streaming = false
                }
                lastSingleMs = SystemClock.elapsedRealtime()
                // One still, made with the camera's best processing, per interval.
                s.capture(request(single = true), results, cameraHandler)
            }
        } catch (e: Exception) {
            Log.w(TAG, "request failed", e)
        }
    }

    private fun schedule(
        delayMs: Long,
        action: () -> Unit,
    ) {
        nextCapture?.let { cameraHandler.removeCallbacks(it) }
        val r = Runnable { action() }
        nextCapture = r
        cameraHandler.postDelayed(r, delayMs)
    }

    /**
     * One full-size JPEG from the camera's photo path, at the current zoom, exposure, focus and
     * processing; [onPhoto] gets the bytes, or null if the camera is closed or busy, on the camera
     * thread. For comparing with the frames the reader gets.
     */
    fun takePhoto(onPhoto: (ByteArray?) -> Unit) {
        cameraHandler.post {
            val s = session
            val jpeg = jpegReader
            if (s == null || jpeg == null || photoCallback != null) {
                onPhoto(null)
                return@post
            }
            photoCallback = onPhoto
            try {
                s.capture(request(target = jpeg), null, cameraHandler)
            } catch (e: Exception) {
                Log.w(TAG, "photo failed", e)
                photoCallback = null
                onPhoto(null)
            }
        }
    }

    private fun onJpeg(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        val bytes =
            image.use {
                val buffer = it.planes[0].buffer
                ByteArray(buffer.remaining()).also { b -> buffer.get(b) }
            }
        val callback = photoCallback
        photoCallback = null
        callback?.invoke(bytes)
    }

    private fun request(
        single: Boolean = false,
        target: ImageReader? = null,
    ): CaptureRequest {
        val d = device ?: error("no camera")
        val r = target ?: reader ?: error("no reader")
        val s = settings
        val settling = SystemClock.elapsedRealtime() < awbSettledAtMs
        return d
            .createCaptureRequest(if (single || target != null) CameraDevice.TEMPLATE_STILL_CAPTURE else CameraDevice.TEMPLATE_PREVIEW)
            .apply {
                addTarget(r.surface)
                if (target != null) set(CaptureRequest.JPEG_QUALITY, PHOTO_QUALITY)
                if (single) setTag(SINGLE)
                set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom)
                val manual = s.manual
                if (manual != null) {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.first)
                    set(CaptureRequest.SENSOR_SENSITIVITY, manual.second)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.compensation)
                    set(CaptureRequest.CONTROL_AE_LOCK, s.aeLocked)
                }
                set(CaptureRequest.CONTROL_AWB_LOCK, s.awbLocked && !settling)
                // Set for the stream too, so calibration scores frames that look like the stills.
                NOISE_MODES[s.noise]?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                EDGE_MODES[s.edge]?.let { set(CaptureRequest.EDGE_MODE, it) }
                val focus = s.focus
                val lens = s.lensDiopters
                if (lens != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, lens)
                } else if (focus == null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focus))
                    pendingFocus?.let { callback ->
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                        pendingFocus = null
                        focusWatch = callback
                    }
                }
            }.build()
    }

    /** Autofocus finished (or gave up): report it and go back to stills if reading. Camera thread. */
    private fun focusDone(ok: Boolean) {
        val watch = focusWatch ?: return
        focusWatch = null
        cameraHandler.removeCallbacks(focusTimeout)
        watch(ok)
        requestFrames()
    }

    private val focusTimeout = Runnable { focusDone(false) }

    private val results =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lensNow = it }
                focusWatch?.let {
                    when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> focusDone(true)
                        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> focusDone(false)
                    }
                }
                // Only single captures pace the next one; results of a stream just stopped don't.
                if (streaming || request.tag !== SINGLE) return
                val sinceMs = SystemClock.elapsedRealtime() - lastSingleMs
                schedule((settings.intervalNs / 1_000_000 - sinceMs).coerceAtLeast(0)) { requestFrames() }
            }
        }

    private fun onImage(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        val target = sink
        // One frame at a time: a frame that comes while the last is still being read is dropped.
        if (target == null || !analysing.compareAndSet(false, true)) {
            image.close()
            return
        }
        val timestamp = image.timestamp
        val frame =
            try {
                copier.copy(image)
            } finally {
                image.close()
            }
        analysisExecutor.execute {
            try {
                target.onFrame(frame, timestamp)
            } finally {
                analysing.set(false)
            }
        }
    }

    companion object {
        val ANALYSIS_SIZE = Size(640, 480)

        /** Largest frames offered; reading a frame takes about 4× longer per doubling of the width. */
        const val MAX_FRAME_WIDTH = 1920

        /** The zoom the reference photos in `testdata/` were taken at. */
        const val DEFAULT_ZOOM = 1.94f

        /** Time between captures: a stream while calibrating (many settings to score), one still a second while reading. */
        const val FAST_FRAME_NS = 33_333_333L
        const val SLOW_FRAME_NS = 1_000_000_000L

        /** Stills while the guide measures: the reading path, a little faster. */
        const val GUIDE_FRAME_NS = 500_000_000L

        /** After opening, stream this long so auto white balance settles before it is locked. */
        const val AWB_SETTLE_MS = 1500L

        /** JPEG quality of [takePhoto]. */
        private const val PHOTO_QUALITY: Byte = 95

        /** Longest the stream runs for a focus that never reports locked. */
        private const val FOCUS_TIMEOUT_MS = 3000L

        /** Wait before opening the camera again after it was refused or lost. */
        private const val RETRY_MS = 5000L

        private const val TAG = "CameraPipeline"

        /** Noise reduction levels by name, weakest first. */
        val NOISE_MODES =
            linkedMapOf(
                "off" to CaptureRequest.NOISE_REDUCTION_MODE_OFF,
                "minimal" to CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                "fast" to CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                "high" to CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            )

        /** Sharpening levels by name, weakest first. */
        val EDGE_MODES =
            linkedMapOf(
                "off" to CaptureRequest.EDGE_MODE_OFF,
                "fast" to CaptureRequest.EDGE_MODE_FAST,
                "high" to CaptureRequest.EDGE_MODE_HIGH_QUALITY,
            )

        const val DEFAULT_PROCESSING = "high"

        /** Tags single captures, so only their results schedule the next one. */
        private val SINGLE = Any()
    }
}
