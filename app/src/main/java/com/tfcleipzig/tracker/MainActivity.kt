package com.tfcleipzig.tracker

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings.Global
import android.provider.Settings.Secure
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tfcleipzig.tracker.calibration.Calibrator
import com.tfcleipzig.tracker.calibration.ExposureTracker
import com.tfcleipzig.tracker.calibration.Guide
import com.tfcleipzig.tracker.calibration.LostWatch
import com.tfcleipzig.tracker.camera.CameraPipeline
import com.tfcleipzig.tracker.camera.FrameAnalyzer
import com.tfcleipzig.tracker.databinding.ActivityMainBinding
import com.tfcleipzig.tracker.debug.CameraSweep
import com.tfcleipzig.tracker.debug.Collector
import com.tfcleipzig.tracker.debug.DebugPage
import com.tfcleipzig.tracker.debug.DebugServer
import com.tfcleipzig.tracker.debug.PhotoCheck
import com.tfcleipzig.tracker.debug.Recorder
import com.tfcleipzig.tracker.debug.Recording
import com.tfcleipzig.tracker.detection.EndVote
import com.tfcleipzig.tracker.detection.GoalDetector
import com.tfcleipzig.tracker.detection.NoopBallDetector
import com.tfcleipzig.tracker.detection.ScoreSync
import com.tfcleipzig.tracker.detection.Side
import com.tfcleipzig.tracker.detection.TableEnd
import com.tfcleipzig.tracker.detection.TableEndReader
import com.tfcleipzig.tracker.detection.Zone
import com.tfcleipzig.tracker.net.ServerClient
import com.tfcleipzig.tracker.net.ServerDiscovery
import com.tfcleipzig.tracker.net.TrackerReport
import com.tfcleipzig.tracker.net.WifiAwake
import com.tfcleipzig.tracker.power.BatteryGate
import com.tfcleipzig.tracker.power.PowerIdle
import com.tfcleipzig.tracker.settings.TrackerSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var camera: CameraPipeline
    private lateinit var discovery: ServerDiscovery
    private lateinit var settings: TrackerSettings
    private val client = ServerClient()

    @Volatile private var stats: FrameAnalyzer.Stats? = null

    @Volatile private var lastGoal: String = "-"

    @Volatile private var zoom: CameraPipeline.Zoom? = null

    @Volatile private var exposure: CameraPipeline.Exposure? = null

    /** Camera sweep for recordings, from the debug page; null when off. */
    @Volatile private var sweep: CameraSweep? = null

    /** Exposure set by hand on the debug page; overrides the [tracker] until set back to auto. */
    private data class Manual(
        val exposureNs: Long,
        val iso: Int,
    ) {
        override fun toString() = "${exposureNs / 1000} us iso $iso"
    }

    @Volatile private var manual: Manual? = null

    /** Keeps the stones' brightness as the light changes; null while calibrating, sweeping or set by hand. */
    @Volatile private var tracker: ExposureTracker? = null

    /** Focus on the counters at the next reading that finds both bars (start, after calibration, debug page). */
    @Volatile private var needsFocus = true

    /** Last focus on the counters, for the HUD and debug page. */
    @Volatile private var focusStatus = "auto"

    private lateinit var recorder: Recorder
    private var debugServer: DebugServer? = null

    /** Guided calibration from the debug page, fed from the analysis thread; null when none runs. */
    @Volatile private var guide: Guide? = null

    /** Guided recording from the debug page, fed from the analysis thread; null when none runs. */
    @Volatile private var collector: Collector? = null

    /** The guide started the recording, so it stops it too. */
    private var guideRecords = false

    /** Running calibration, fed from the analysis thread; null when none runs. */
    @Volatile private var calibrator: Calibrator? = null

    /** Outcome of the last calibration, for the HUD. */
    @Volatile private var calibration: String = "-"

    /** Calibrate once the camera is bound, even with a saved calibration (adb extra). */
    private var calibrateWhenBound = false

    /** Which end of the table the camera sees, settled over the frames since start. */
    private val endVote = EndVote(window = END_WINDOW, agree = END_AGREE)

    /** Counters gone for a few frames in a row outside calibration: calibrate again. */
    private val lost = LostWatch(LOST_FRAMES)

    /** Steady counter readings go to the server (see [ScoreSync]). */
    private val scoreSync = ScoreSync(SYNC_STEADY_READINGS)

    /** Last sync outcome, for the HUD. */
    @Volatile private var syncStatus = "-"

    @Volatile private var end: TableEnd? = null

    /** Debug: result for the photo on screen, or null while the live feed shows. */
    private var photoResult: String? = null

    private val photoCheck = PhotoCheck()

    private val pickPhoto =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) checkPhoto(uri.toString(), ImageDecoder.createSource(contentResolver, uri))
        }

    private val requestCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        fullscreen()

        settings = TrackerSettings(this)
        applySettings(intent)
        camera = CameraPipeline(this, this)
        camera.onZoom = {
            zoom = it
            renderStatus()
        }
        camera.onExposure = {
            exposure = it
            renderStatus()
        }
        takeHoldExtra(intent)
        calibrateWhenBound = takeCalibrateExtra(intent)
        recorder = Recorder(File(getExternalFilesDir(null), "recordings"), "${Build.MANUFACTURER} ${Build.MODEL}")
        startDebugServer()
        discovery = ServerDiscovery(this)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }

        binding.pickPhoto.setOnClickListener {
            pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        binding.photo.setOnClickListener { closePhoto() }
        binding.calibrate.setOnClickListener { startCalibration() }
        binding.zoomOut.setOnClickListener { stepZoom(-ZOOM_STEP) }
        binding.zoomIn.setOnClickListener { stepZoom(ZOOM_STEP) }
        binding.side.setOnClickListener { setSide(Side.entries[(settings.side.ordinal + 1) % Side.entries.size]) }
        renderSetup()

        lifecycleScope.launch { discovery.server.collect { renderStatus() } }
        startReporting()
        darkScreen()
        power = PowerIdle(this, keepScreenOn = { binding.root.keepScreenOn = it }, onChange = { powerStatus = it })
        power.start()
        wifi = WifiAwake(this).also { it.start() }
        battery =
            BatteryGate(this, onChange = { open, level ->
                batteryStatus = if (open) "battery $level %" else "battery $level %: charging to ${battery.openAt} % before tracking"
                if (open != cameraGateOpen) {
                    cameraGateOpen = open
                    camera.setEnabled(open)
                }
                renderStatus()
            })
        battery.start()
        checkPhotoExtra(intent)
    }

    /** Idles on battery, wakes on power (see [PowerIdle]). */
    private lateinit var power: PowerIdle

    /** Holds tracking back while the battery is nearly empty (see [BatteryGate]). */
    private lateinit var battery: BatteryGate

    /** Wi-Fi power save off while tracking (see [WifiAwake]). */
    private lateinit var wifi: WifiAwake

    /** Last gate state passed to the camera; null until the first battery reading. */
    private var cameraGateOpen: Boolean? = null

    @Volatile private var batteryStatus = "-"

    @Volatile private var powerStatus = "-"

    /**
     * No status or navigation bar. The app always draws under bars and cutout (edge-to-edge), so
     * the HUD and buttons keep clear of them with padding.
     */
    private fun fullscreen() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
    }

    /**
     * Backlight at its lowest: nobody watches the phone during operations, and the screen has to
     * stay on for the camera (it stops with the activity). A touch lights it for [SCREEN_LIT_MS].
     */
    private fun darkScreen() {
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF }
    }

    private val dim = Runnable { darkScreen() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            binding.root.removeCallbacks(dim)
            binding.root.postDelayed(dim, SCREEN_LIT_MS)
        }
        return super.dispatchTouchEvent(event)
    }

    /** Last report to the server, for the HUD. */
    @Volatile private var reportStatus = "-"

    /** Tells the server how this phone is doing, every [REPORT_INTERVAL_MS] while it runs (see [TrackerReport]). */
    private fun startReporting() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val server = discovery.server.value
                    if (server == null) {
                        reportStatus = "no server"
                    } else {
                        client
                            .report(server, report())
                            .onSuccess { reportStatus = "ok" }
                            .onFailure {
                                if (reportStatus == "ok" || reportStatus == "-") Log.w(TAG, "report not sent", it)
                                reportStatus = "failed: ${it.message}"
                            }
                    }
                    delay(REPORT_INTERVAL_MS)
                }
            }
        }
    }

    /** This phone's state for the server; main thread. */
    private fun report(): TrackerReport {
        val s = stats
        val r = s?.counters
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level =
            battery?.let {
                val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (l >= 0 && scale > 0) l * 100 / scale else null
            }
        val charging =
            battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.takeIf { it >= 0 }?.let {
                it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
            }
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
        val temperature =
            battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.let {
                it /
                    10f
            }

        val connectivity = getSystemService(ConnectivityManager::class.java)
        val rssi =
            (connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.transportInfo as? WifiInfo)
                ?.rssi
                ?.takeIf { it > -127 }
        val ip = wifiAddress()
        val id = Secure.getString(contentResolver, Secure.ANDROID_ID) ?: "unknown"
        val hand = manual
        val e = if (hand != null) ExposureTracker.Exposure(hand.exposureNs, hand.iso) else tracker?.exposure ?: settings.exposure
        return TrackerReport(
            id = id,
            name = deviceName() ?: "${Build.MODEL} ${id.takeLast(4)}",
            appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "?",
            ip = ip,
            debugUrl = ip?.let { "http://$it:${DebugServer.PORT}/" },
            uptimeS = SystemClock.elapsedRealtime() / 1000,
            battery = TrackerReport.Battery(level, charging, temperature, plugged, if (cameraGateOpen == false) this.battery.openAt else null),
            wifiRssi = rssi,
            tableEnd = end?.name,
            side = settings.side.name.lowercase(),
            reading = r?.let { TrackerReport.Reading(it.goals, it.sets, it.timeouts, it.confidence, it.problems) },
            camera =
                TrackerReport.Camera(
                    fps = s?.fps,
                    zoom = zoom?.ratio,
                    rotation = (s?.rotation ?: settings.rotation).degrees,
                    exposureNs = e.exposureNs,
                    iso = e.iso,
                    stoneLuma = r?.stoneLuma,
                    targetLuma = settings.stoneLuma,
                    readMs = s?.readMs,
                ),
            calibration = calibrator?.status ?: calibration,
            sync = syncStatus,
            power = "$powerStatus, $batteryStatus",
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (applySettings(intent)) {
            camera.setZoom(settings.zoom)?.let { settings.zoom = it.ratio }
            renderSetup()
        }
        takeHoldExtra(intent)
        if (takeCalibrateExtra(intent)) startCalibration()
        checkPhotoExtra(intent)
    }

    /** Settings passed as adb extras (see [TrackerSettings]); true if any were. */
    private fun applySettings(intent: Intent): Boolean {
        val side = settings.side
        val applied = settings.apply(intent)
        if (applied.isNotEmpty()) Log.i(TAG, "settings from intent: ${applied.joinToString()}")
        if (settings.side != side) scoreSync.forget()
        return applied.isNotEmpty()
    }

    /**
     * Hold: the phone isn't at its table (at home, on the bench), so nothing it sees may change the
     * saved calibration. `adb shell am start -n com.tfcleipzig.tracker/.MainActivity --ez hold true`
     */
    private fun takeHoldExtra(intent: Intent) {
        if (!intent.hasExtra(EXTRA_HOLD)) return
        setHold(intent.getBooleanExtra(EXTRA_HOLD, false))
        intent.removeExtra(EXTRA_HOLD)
    }

    /** Hold on: no calibration, no lost-counters recalibration, no exposure tracking. Main thread. */
    private fun setHold(on: Boolean) {
        settings.hold = on
        Log.i(TAG, "hold ${if (on) "on" else "off"}")
        if (on) {
            calibrator?.let { calibration = "held: calibration stopped" }
            calibrator = null
            stopSweep(restore = false)
            if (manual == null) useSavedExposure()
        }
        renderStatus()
    }

    /** `adb shell am start -n com.tfcleipzig.tracker/.MainActivity --ez calibrate true` */
    private fun takeCalibrateExtra(intent: Intent): Boolean {
        val calibrate = intent.getBooleanExtra(EXTRA_CALIBRATE, false)
        intent.removeExtra(EXTRA_CALIBRATE)
        return calibrate
    }

    /** Camera bound with the saved zoom: calibrate, or set the saved exposure and keep it tracking. */
    private fun onCameraBound() {
        if (settings.hold) {
            calibrateWhenBound = false
            calibration = "held"
            useSavedExposure()
            return
        }
        if (calibrateWhenBound || !settings.calibrated) {
            calibrateWhenBound = false
            startCalibration()
            return
        }
        calibration = "saved"
        useSavedExposure()
    }

    /** The saved manual exposure on the camera, tracked from there; main thread. */
    private fun useSavedExposure() {
        val e = settings.exposure
        camera.setManualExposure(e.exposureNs, e.iso, CameraPipeline.SLOW_FRAME_NS)
        tracker = ExposureTracker(settings.stoneLuma, e)
    }

    /**
     * Finds zoom and exposure for the counters (see [Calibrator]); replaces a running one. With
     * [keepZoom] the saved zoom stays: an automatic recalibration only follows the light.
     */
    private fun startCalibration(keepZoom: Boolean = false) {
        if (settings.hold) {
            calibration = "held: not calibrating (hold is on)"
            Log.i(TAG, "calibration skipped, hold is on")
            return
        }
        stopSweep(restore = false)
        manual = null
        tracker = null
        val zoomRange = camera.zoomRange() ?: return
        val c = Calibrator(zoomRange, settings.zoom, settings.exposure, settings.rotation, keepZoom = keepZoom)
        lost.reset()
        calibrator = c
        Log.i(TAG, "calibration started${if (keepZoom) " at the saved zoom" else ""}")
        applyCalibration(c, c.start())
    }

    /** Carries out [commands] from [c] on the camera; main thread. */
    private fun applyCalibration(
        c: Calibrator,
        commands: List<Calibrator.Command>,
    ) {
        if (calibrator !== c) return // replaced or cancelled meanwhile
        for (command in commands) {
            when (command) {
                is Calibrator.Command.Zoom -> camera.setZoom(command.ratio)
                is Calibrator.Command.SetExposure ->
                    camera.setManualExposure(
                        command.exposure.exposureNs,
                        command.exposure.iso,
                        CameraPipeline.FAST_FRAME_NS,
                    )
                is Calibrator.Command.Done -> {
                    settings.zoom = command.zoom
                    settings.exposure = command.exposure
                    settings.stoneLuma = command.stoneLuma
                    settings.rotation = command.rotation
                    tracker = ExposureTracker(command.stoneLuma, command.exposure)
                    // Back to reading speed.
                    camera.setManualExposure(command.exposure.exposureNs, command.exposure.iso, CameraPipeline.SLOW_FRAME_NS)
                    settings.calibrated = true
                    calibrator = null
                    calibration = c.status
                    Log.i(TAG, "calibration ${c.status}")
                }
                is Calibrator.Command.Failed -> {
                    calibrator = null
                    // The camera is back at the start exposure; keep it tracking if there was a calibration.
                    if (settings.calibrated) tracker = ExposureTracker(settings.stoneLuma, command.exposure)
                    camera.setManualExposure(command.exposure.exposureNs, command.exposure.iso, CameraPipeline.SLOW_FRAME_NS)
                    calibration = c.status
                    Log.w(TAG, "calibration ${c.status}")
                }
            }
        }
        renderStatus()
    }

    /** What the camera is doing apart from reading, for recordings. */
    private val mode get() =
        when {
            calibrator != null -> "calibrate"
            sweep != null -> "sweep"
            manual != null -> "manual $manual"
            else -> ""
        }

    /** The debug page on port 8081, for watching and driving the phone from the table. */
    private fun startDebugServer() {
        val host =
            object : DebugPage.Host {
                override val reading get() = stats?.counters
                override val end get() = this@MainActivity.end
                override val fps get() = stats?.fps ?: 0f
                override val zoom get() = this@MainActivity.zoom?.ratio
                override val exposure get() = this@MainActivity.exposure?.index
                override val exposureLocked get() = this@MainActivity.exposure?.locked ?: false
                override val mode get() = this@MainActivity.mode
                override val calibration get() = calibrator?.status ?: this@MainActivity.calibration
                override val rotation get() = stats?.rotation?.degrees ?: settings.rotation.degrees
                override val sync get() = syncStatus

                override val side get() = settings.side.name.lowercase()

                override fun side(name: String) =
                    runOnUiThread { Side.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let(::setSide) }

                override val resolution get() = camera.openSize?.let { "${it.width}x${it.height}" }
                override val resolutions get() = camera.frameSizes().map { "${it.width}x${it.height}" }

                override fun resolution(width: Int) =
                    runOnUiThread {
                        settings.frameWidth = width
                        camera.setFrameWidth(width)
                        Log.i(TAG, "frame width $width")
                    }

                override val noise get() = camera.noise
                override val noises get() = camera.noiseModes()
                override val edge get() = camera.edge
                override val edges get() = camera.edgeModes()

                override fun processing(
                    noise: String?,
                    edge: String?,
                ) = runOnUiThread {
                    noise?.let { settings.noise = it }
                    edge?.let { settings.edge = it }
                    camera.setProcessing(settings.noise, settings.edge)
                }

                override val manual get() = this@MainActivity.manual?.toString()
                override val exposureInfo get() = exposureInfo()

                override fun manual(
                    exposureNs: Long,
                    iso: Int,
                ) = runOnUiThread { setManual(exposureNs, iso) }

                override val focus get() =
                    focusStatus + (camera.lensFixed?.let { "; lens fixed at %.2f dpt".format(it) } ?: "; autofocus") +
                        (camera.lensNow?.let { " (now %.2f)".format(it) } ?: "")

                override val lensRange get() = camera.minFocusDiopters

                override fun lens(diopters: Float?) =
                    runOnUiThread {
                        settings.lensDiopters = diopters
                        camera.setLensDiopters(diopters)
                        focusStatus = diopters?.let { "set by hand" } ?: "autofocus"
                    }

                override val hold get() = settings.hold

                override fun hold(on: Boolean) = runOnUiThread { setHold(on) }

                override fun focus(
                    x: Float?,
                    y: Float?,
                    size: Float?,
                ) {
                    if (x == null || y == null) {
                        needsFocus = true
                        return
                    }
                    focusStatus = "focusing on (%.2f, %.2f)".format(x, y)
                    runOnUiThread {
                        camera.focusOn(x, y, size ?: 0.15f) { ok, fixed ->
                            focusStatus =
                                "on (%.2f, %.2f) %s".format(x, y, if (ok) "ok" else "not confirmed")
                            fixLens(ok, fixed)
                        }
                    }
                }

                override fun zoom(ratio: Float) = runOnUiThread { setZoomTo(ratio) }

                override val sweeping get() = sweep != null

                override fun calibrate() = runOnUiThread { startCalibration() }

                override fun sweep(on: Boolean) = runOnUiThread { if (on) startSweep() else stopSweep(restore = true) }

                override val guide get() = this@MainActivity.guide

                override fun guide(action: String) =
                    runOnUiThread {
                        when (action) {
                            "start" -> startGuide()
                            "set" -> guideStonesSet()
                            "skip" -> guide?.let { g -> applyGuide(g, g.skip()) }
                            "stop" -> stopGuide()
                        }
                    }

                override val collector get() = this@MainActivity.collector

                override fun collect(action: String) =
                    runOnUiThread {
                        when (action) {
                            "start" -> startCollecting()
                            "set" -> collectStonesSet()
                            "skip" -> collector?.let { c -> applyCollect(c, c.skip()) }
                            "stop" -> stopCollecting()
                        }
                    }

                override fun photo(): ByteArray? {
                    val done = java.util.concurrent.CountDownLatch(1)
                    var bytes: ByteArray? = null
                    camera.takePhoto {
                        bytes = it
                        done.countDown()
                    }
                    done.await(PHOTO_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
                    return bytes
                }
            }
        val page = DebugPage(this, recorder, host)
        debugServer =
            DebugServer(handle = page::handle).also { server ->
                runCatching { server.start() }.onFailure { Log.w(TAG, "no debug page", it) }
            }
    }

    /** Starts guided recording at the current settings; main thread. */
    private fun startCollecting() {
        if (guide != null) stopGuide()
        val c = Collector(seed = COLLECT_SEED, startAt = settings.collectStep)
        collector = c
        guideRecords = !recorder.recording
        if (guideRecords) recorder.start()
        Log.i(TAG, "guided recording from step ${c.step}")
        applyCollect(c, c.begin())
    }

    private fun stopCollecting() {
        collector = null
        if (guideRecords) recorder.stop()
        guideRecords = false
        recorder.truth = null
        recorder.handInView = false
    }

    /** Does what the collector asks; main thread. */
    private fun applyCollect(
        c: Collector,
        command: Collector.Command,
    ) {
        if (collector !== c) return
        when (command) {
            is Collector.Command.SetStones -> {
                settings.collectStep = c.step
                recorder.truth = null
                recorder.handInView = true
            }
            is Collector.Command.Record -> {
                val p = command.position
                recorder.truth = Recording.Truth(p.goals, p.sets, p.timeouts)
                recorder.handInView = false
                recorder.mark("stones ${p.style.name.lowercase()}: ${p.style.hint}")
            }
        }
    }

    private fun collectStonesSet() {
        val c = collector ?: return
        c.stonesSet()?.let { applyCollect(c, it) }
    }

    /** Starts guided calibration at the current settings; main thread. */
    private fun startGuide() {
        if (collector != null) stopCollecting()
        calibrator = null
        stopSweep(restore = false)
        tracker = null
        val start = manual?.let { ExposureTracker.Exposure(it.exposureNs, it.iso) } ?: settings.exposure
        val g = Guide(candidates = Guide.candidates(start, camera.noiseModes(), camera.edgeModes()), start = start)
        guide = g
        guideRecords = !recorder.recording
        if (guideRecords) recorder.start()
        Log.i(TAG, "guide started, ${g.candidates.size} settings at ${g.positions.size} positions")
        applyGuide(g, g.begin())
    }

    private fun stopGuide() {
        guide = null
        if (guideRecords) recorder.stop()
        guideRecords = false
        recorder.truth = null
        restoreReading()
    }

    /** Back to reading at the saved settings, one still a second; main thread. */
    private fun restoreReading() {
        camera.setProcessing(settings.noise, settings.edge)
        manual = null
        useSavedExposure()
    }

    /** Does what the guide asks; main thread. */
    private fun applyGuide(
        g: Guide,
        command: Guide.Command,
    ) {
        if (guide !== g) return
        when (command) {
            is Guide.Command.SetStones -> {
                // Hands on the stones until they are set.
                recorder.truth = null
                recorder.handInView = true
                restoreReading()
                Log.i(TAG, "guide: set ${command.position}")
            }
            is Guide.Command.Try -> {
                val c = command.candidate
                camera.setProcessing(c.noise, c.edge)
                // Stills, as when reading: the guide measures what the tracker will use.
                camera.setManualExposure(c.exposure.exposureNs, c.exposure.iso, CameraPipeline.GUIDE_FRAME_NS)
            }
            is Guide.Command.Done -> {
                val best = command.best
                val c = best.candidate
                Log.i(TAG, "guide done: $best")
                settings.exposure = c.exposure
                settings.noise = c.noise
                settings.edge = c.edge
                best.stoneLuma?.let { settings.stoneLuma = it }
                settings.calibrated = true
                calibration =
                    "guided: %s, %s/%s, %d of %d right".format(Calibrator.describe(c.exposure), c.noise, c.edge, best.right, best.total)
                // Keep the guide around (done) so the page can show the results.
                if (guideRecords) recorder.stop()
                guideRecords = false
                recorder.truth = null
                restoreReading()
            }
        }
    }

    /** The stones show the guide's position; main thread. */
    private fun guideStonesSet() {
        val g = guide ?: return
        val p = g.position
        recorder.truth = Recording.Truth(p.goals, p.sets, p.timeouts)
        recorder.handInView = false
        g.stonesSet()?.let { applyGuide(g, it) }
    }

    /** [t] wants [e] for the light now; main thread. */
    private fun followLight(
        t: ExposureTracker,
        e: ExposureTracker.Exposure,
    ) {
        if (tracker !== t) return // calibration, sweep or a hand setting took over meanwhile
        camera.setManualExposure(e.exposureNs, e.iso, CameraPipeline.SLOW_FRAME_NS)
        settings.exposure = e
        Log.i(TAG, "light changed: exposure %.1f ms iso %d".format(e.exposureNs / 1e6, e.iso))
    }

    /** Manual exposure from the debug page, or back to the saved auto exposure for 0; main thread. */
    private fun setManual(
        exposureNs: Long,
        iso: Int,
    ) {
        if (exposureNs <= 0L) {
            manual = null
            useSavedExposure()
            return
        }
        calibrator = null
        tracker = null
        stopSweep(restore = false)
        if (camera.setManualExposure(exposureNs, iso, CameraPipeline.SLOW_FRAME_NS)) manual = Manual(exposureNs, iso)
    }

    /** Cycles zoom × exposure for a recording (see [CameraSweep]); main thread. */
    private fun startSweep() {
        if (sweep != null) return
        manual = null
        tracker = null
        calibrator = null
        val zooms = CameraSweep.zoomsAround(settings.zoom, camera.zoomRange() ?: return)
        sweep =
            CameraSweep(zooms, camera.exposureRange() ?: 0..0) { z, e ->
                camera.setZoom(z)
                camera.setExposure(e, locked = false)
            }.also { it.start() }
    }

    /** Stops the sweep; with [restore], back to the saved zoom and exposure. Main thread. */
    private fun stopSweep(restore: Boolean) {
        val s = sweep ?: return
        s.stop()
        sweep = null
        if (!restore) return
        camera.setZoom(settings.zoom)
        useSavedExposure()
    }

    private fun stepZoom(step: Float) {
        // Zooming by hand overrides a running calibration or sweep.
        calibrator = null
        stopSweep(restore = false)
        val current = zoom?.ratio ?: settings.zoom
        val next = Math.round((current + step) * 100) / 100f
        camera.setZoom(next)?.let { settings.zoom = it.ratio }
    }

    /** Zoom set by hand from the debug page; overrides calibration or sweep, kept. Main thread. */
    private fun setZoomTo(ratio: Float) {
        calibrator = null
        stopSweep(restore = false)
        camera.setZoom(ratio)?.let { settings.zoom = it.ratio }
    }

    /** The team this end counts for; the score goes out again for it. Main thread. */
    private fun setSide(side: Side) {
        if (side != settings.side) {
            settings.side = side
            scoreSync.forget()
            Log.i(TAG, "side $side")
        }
        renderSetup()
    }

    private fun renderSetup() {
        binding.side.text = getString(R.string.side_button, settings.side.name.lowercase())
        renderStatus()
    }

    /**
     * Debug without the photo picker (MediaStore on the tracker phones may not index anything):
     *   adb push x.jpg /sdcard/Android/data/com.tfcleipzig.tracker/files/
     *   adb shell am start -n com.tfcleipzig.tracker/.MainActivity --es photo x.jpg
     * A relative name is looked up in the app's external files dir.
     */
    private fun checkPhotoExtra(intent: Intent) {
        val name = intent.getStringExtra(EXTRA_PHOTO) ?: return
        intent.removeExtra(EXTRA_PHOTO)
        val file = File(name).takeIf { it.isAbsolute } ?: File(getExternalFilesDir(null), name)
        checkPhoto(file.path, ImageDecoder.createSource(file))
    }

    override fun onStart() {
        super.onStart()
        discovery.start()
    }

    override fun onStop() {
        discovery.stop()
        super.onStop()
    }

    override fun onDestroy() {
        if (::power.isInitialized) power.stop()
        if (::wifi.isInitialized) wifi.stop()
        if (::battery.isInitialized) battery.stop()
        debugServer?.stop()
        recorder.stop()
        sweep?.stop()
        camera.shutdown()
        super.onDestroy()
    }

    private fun startCamera() {
        val goals = GoalDetector(DEFAULT_GOALS, ::onGoal)
        val analyzer =
            FrameAnalyzer(
                NoopBallDetector(),
                goals,
                rotations = { calibrator?.rotations ?: listOf(settings.rotation) },
                // Calibration and sweeps score many frames per setting; reading needs a few a second.
                minIntervalMs = { if (calibrator != null || sweep != null || guide != null) 0L else READ_INTERVAL_MS },
                onFrame = { frame, reading, readMs ->
                    val z = zoom
                    val e = exposure
                    recorder.record(frame, reading, Recorder.Camera(z?.ratio, e?.index, e?.locked ?: false, mode), readMs)
                },
            ) { s ->
                val settled = endVote.add(s.counters.end)
                if (settled != end) Log.i(TAG, "table end $settled")
                end = settled
                if (needsFocus && calibrator == null) focusOnCounters(s)
                val c = calibrator
                val g = guide
                val col = collector
                if (col != null) {
                    col.feed(s.counters)?.let { command -> runOnUiThread { applyCollect(col, command) } }
                } else if (g != null) {
                    // While the stones are moved, readings just show on the page.
                    g.feed(s.counters)?.let { command -> runOnUiThread { applyGuide(g, command) } }
                } else if (c != null) {
                    val commands = c.feed(s.readings, s.rawWidth, s.rawHeight)
                    if (commands.isNotEmpty()) runOnUiThread { applyCalibration(c, commands) }
                } else if (sweep == null) {
                    // Only readings at the calibrated settings count; a sweep tries bad ones on purpose.
                    // While exposure is set by hand, a bad value must not start a calibration.
                    if (lost.update(s.counters) && manual == null && !settings.hold) {
                        Log.i(TAG, "counters lost for $LOST_FRAMES readings, recalibrating")
                        runOnUiThread { if (calibrator == null && sweep == null) startCalibration(keepZoom = settings.calibrated) }
                    } else {
                        scoreSync.update(s.counters)?.let(::sendScore)
                        val t = tracker
                        if (!settings.hold) t?.update(s.counters.stoneLuma)?.let { e -> runOnUiThread { followLight(t, e) } }
                    }
                }
                stats = s
                binding.status.post { renderStatus() }
            }
        // No preview: nobody looks at the phone during operations, and the stream and its drawing
        // cost a camera stream and the GPU. The debug page shows the picture.
        camera.setFrameWidth(settings.frameWidth)
        camera.setProcessing(settings.noise, settings.edge)
        // The lens stays where it was fixed; only a phone that was never focused focuses by itself.
        camera.setLensDiopters(settings.lensDiopters)
        needsFocus = settings.lensDiopters == null
        camera.start(analyzer, settings.zoom) { onCameraBound() }
    }

    /**
     * Focuses on the counters in [s]'s reading, if it found both bars; analysis thread. The
     * region spans both bars with some room, mapped from the turned frame back to the camera's.
     */
    private fun focusOnCounters(s: FrameAnalyzer.Stats) {
        val r = s.counters
        val line = r.line ?: return
        val set = r.setBar ?: return
        val goal = r.goalBar ?: return
        needsFocus = false
        val cx = (set.left + goal.right) / 2f
        val (x, y) = s.rotation.toCamera(cx / s.width, line.centerAt(cx.toInt()) / s.height)
        val size = ((goal.right - set.left) * FOCUS_MARGIN / s.width).coerceIn(0.1f, 0.8f)
        focusStatus = "focusing"
        runOnUiThread {
            val started =
                camera.focusOn(x, y, size) { ok, fixed ->
                    focusStatus = if (ok) "on counters" else "on counters, not confirmed"
                    fixLens(ok, fixed)
                }
            if (!started) needsFocus = true
        }
    }

    /** Keeps the lens position autofocus found; main thread. */
    private fun fixLens(
        ok: Boolean,
        diopters: Float?,
    ) {
        if (!ok || diopters == null) return
        settings.lensDiopters = diopters
        Log.i(TAG, "lens fixed at $diopters dpt")
    }

    /** Puts a steady reading on the server's scoreboard for this end's team; any thread. */
    private fun sendScore(score: ScoreSync.Score) {
        val server = discovery.server.value
        if (server == null) {
            syncStatus = "no server"
            scoreSync.failed(score)
            return
        }
        val side = settings.side
        lifecycleScope.launch {
            client
                .sync(server, side, score.goals, score.sets)
                .onSuccess {
                    scoreSync.accepted(score)
                    syncStatus = "sent ${side.name.lowercase()} goals ${score.goals} sets ${score.sets}"
                    Log.i(TAG, syncStatus)
                }.onFailure {
                    syncStatus = "failed: ${it.message}"
                    Log.w(TAG, "score not sent", it)
                    delay(SYNC_RETRY_MS)
                    scoreSync.failed(score)
                }
        }
    }

    /** Called on the analysis thread. */
    private fun onGoal(side: Side) {
        lastGoal = side.name.lowercase()
        Log.i(TAG, "goal for $side")
        val server = discovery.server.value
        if (server == null) {
            Log.w(TAG, "no server, goal dropped")
            return
        }
        lifecycleScope.launch {
            client.goal(server, side).onFailure { Log.w(TAG, "goal not sent", it) }
        }
    }

    private fun checkPhoto(
        name: String,
        source: ImageDecoder.Source,
    ) {
        photoResult = "reading…"
        renderStatus()
        lifecycleScope.launch {
            val result = runCatching { withContext(Dispatchers.Default) { photoCheck.check(source) } }
            result
                .onSuccess { r ->
                    binding.photo.setImageBitmap(r.image)
                    binding.photo.visibility = View.VISIBLE
                    val aspect = if (r.sourceWidth * 3 != r.sourceHeight * 4) "  [not 4:3 landscape, squeezed]" else ""
                    val bars = geometry(r.reading, PhotoCheck.WIDTH)
                    photoResult =
                        listOf(
                            describe(r.reading),
                            bars,
                            "${r.sourceWidth}x${r.sourceHeight}$aspect",
                            "tap photo to go back to live",
                        ).joinToString("\n       ")
                    Log.i(TAG, "photo $name: ${r.reading}")
                }.onFailure {
                    Log.w(TAG, "photo $name failed", it)
                    photoResult = "failed: ${it.message}"
                }
            renderStatus()
        }
    }

    private fun closePhoto() {
        binding.photo.visibility = View.GONE
        binding.photo.setImageDrawable(null)
        photoResult = null
        renderStatus()
    }

    /** "10.3 ms iso 400 (tracking), stones 196 / target 200" for the HUD and debug page. */
    private fun exposureInfo(): String {
        val hand = manual
        val e = if (hand != null) ExposureTracker.Exposure(hand.exposureNs, hand.iso) else tracker?.exposure ?: settings.exposure
        val how =
            when {
                hand != null -> "by hand"
                settings.hold -> "held"
                calibrator != null -> "calibrating"
                sweep != null -> "sweep"
                tracker != null -> "tracking"
                else -> "saved"
            }
        val stones = stats?.counters?.stoneLuma?.let { "%.0f".format(it) } ?: "?"
        return "%.1f ms iso %d (%s), stones %s / target %.0f".format(e.exposureNs / 1e6, e.iso, how, stones, settings.stoneLuma)
    }

    private fun renderStatus() {
        val s = stats
        binding.status.text =
            buildString {
                appendLine("server ${discovery.server.value ?: "searching…"}")
                appendLine("phone  ${deviceName() ?: "unnamed"}  ${wifiAddress() ?: "no wifi"}  adb :5555")
                append(
                    "setup  end ${end ?: "?"}  ${settings.side.name.lowercase()}  turn ${(s?.rotation ?: settings.rotation).degrees}°  zoom ",
                )
                append(zoom?.let { "%.2f (%.2f–%.2f)".format(it.ratio, it.min, it.max) } ?: "%.2f".format(settings.zoom))
                appendLine(
                    exposure?.let {
                        "  exposure %+.1f EV %s".format(it.index * it.step, if (it.locked) "locked" else "auto")
                    } ?: "",
                )
                appendLine("calib  ${if (settings.hold) "HOLD  " else ""}${calibrator?.status ?: calibration}")
                appendLine("sync   $syncStatus  report $reportStatus")
                appendLine("light  ${exposureInfo()}")
                appendLine("power  $powerStatus, $batteryStatus")
                if (recorder.recording) appendLine("rec    ${recorder.session?.name}  ${recorder.frames} frames, ${recorder.rawFrames} raw")
                appendLine("debug  http://${wifiAddress() ?: "?"}:${DebugServer.PORT}/")
                if (s != null) {
                    appendLine("frame  ${s.width}x${s.height}  %.1f fps".format(s.fps))
                    appendLine(
                        "time   capture %.0f + copy %.1f + read %.1f = %.0f ms".format(s.captureAgeMs, s.copyMs, s.readMs, s.totalMs),
                    )
                    appendLine("bars   ${geometry(s.counters, s.width)}")
                    appendLine("count  ${describe(s.counters)}  conf %.2f".format(s.counters.confidence))
                }
                append("goal   $lastGoal")
                photoResult?.let { append("\nphoto  $it") }
            }
    }

    private fun describe(r: TableEndReader.Reading): String =
        "goals ${r.goals ?: "?"}  sets ${r.sets ?: "?"}  timeouts ${r.timeouts ?: "?"}" +
            if (r.problems.isEmpty()) "" else "\n       " + r.problems.joinToString("\n       ")

    /**
     * The phone's name (tracker1, tracker2), set by tools/setup-phone.sh. Android also sends it as
     * the DHCP hostname. Null while it is still the GSI default.
     */
    private fun deviceName(): String? =
        Global
            .getString(contentResolver, Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() && it != Build.MODEL.replace('_', ' ') }

    /** This phone's IPv4 address on Wi-Fi, to reach it with `adb connect`. */
    private fun wifiAddress(): String? =
        runCatching {
            NetworkInterface
                .getByName("wlan0")
                ?.inetAddresses
                ?.toList()
                ?.firstOrNull { it is Inet4Address }
                ?.hostAddress
        }.getOrNull()

    /**
     * Bar pitch in pixels (11 at the reference zoom) and the free margin left of the set bar and
     * right of the goal bar, in pitches: what to look at when setting the zoom.
     */
    private fun geometry(
        r: TableEndReader.Reading,
        width: Int,
    ): String {
        val set = r.setBar
        val goal = r.goalBar
        if (set == null || goal == null) return "-"
        return "pitch %.1f / %.1f px  margin %.1f / %.1f pitches".format(
            set.pitch,
            goal.pitch,
            set.left / set.pitch,
            (width - goal.right) / goal.pitch,
        )
    }

    private companion object {
        const val TAG = "Tracker"
        const val ZOOM_STEP = 0.05f
        const val EXTRA_PHOTO = "photo"
        const val EXTRA_CALIBRATE = "calibrate"
        const val EXTRA_HOLD = "hold"
        const val LOST_FRAMES = 3
        const val PHOTO_TIMEOUT_S = 10L

        /** Guided recording's order of combinations: fixed, so it can resume where it stopped. */
        const val COLLECT_SEED = 1L
        const val SYNC_RETRY_MS = 2000L

        /** How often the phone reports to the server. */
        const val REPORT_INTERVAL_MS = 5000L

        /** Focus region: both bars' span times this. */
        const val FOCUS_MARGIN = 1.3f

        /** Readings in a row that must agree before a score is sent: two captures, one a second, so 1–2 s. */
        const val SYNC_STEADY_READINGS = 2

        /** The table end is taken once this many of the last [END_WINDOW] readings agree (≈6 s between captures). */
        const val END_WINDOW = 6
        const val END_AGREE = 5

        /** Frames closer than this are dropped outside calibration. */
        const val READ_INTERVAL_MS = 0L

        /** How long a touch lights the dark screen. */
        const val SCREEN_LIT_MS = 60_000L

        // TODO: calibrate per table (tap goal corners on the preview) and persist.
        val DEFAULT_GOALS =
            GoalDetector.Config(
                homeGoal = Zone(0.00f, 0.35f, 0.08f, 0.65f),
                awayGoal = Zone(0.92f, 0.35f, 1.00f, 0.65f),
            )
    }
}
