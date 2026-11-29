package com.lyne.adas.l1.pipeline

import android.content.Context
import android.content.Intent
import android.util.Size
import androidx.camera.view.PreviewView
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleOwner
import com.lyne.adas.l1.alerts.AlertManager
import com.lyne.adas.l1.calibration.CalibrationStore
import com.lyne.adas.l1.calibration.CameraGeometry
import com.lyne.adas.l1.calibration.VehiclePreset
import com.lyne.adas.l1.logging.AccuracyLogger
import com.lyne.adas.l1.calibration.CameraIntrinsics
import com.lyne.adas.l1.calibration.IntrinsicsReader
import com.lyne.adas.l1.camera.CameraController
import com.lyne.adas.l1.camera.CameraHealthMonitor
import com.lyne.adas.l1.camera.FrameStats
import com.lyne.adas.l1.camera.FrameAnalyzer
import com.lyne.adas.l1.camera.ImageBuffers
import com.lyne.adas.l1.config.AdasConfig
import com.lyne.adas.l1.config.DayNightMode
import com.lyne.adas.l1.config.DeviceTier
import com.lyne.adas.l1.config.SensitivityPreset
import com.lyne.adas.l1.config.SettingsStore
import com.lyne.adas.l1.fusion.AdasEvent
import com.lyne.adas.l1.fusion.FusionEngine
import com.lyne.adas.l1.inference.DetectorProvider
import com.lyne.adas.l1.inference.DetectorSet
import com.lyne.adas.l1.inference.InferenceScheduler
import com.lyne.adas.l1.inference.Perception
import com.lyne.adas.l1.logging.Log
import com.lyne.adas.l1.perf.DeviceGuidance
import com.lyne.adas.l1.perf.DeviceHint
import com.lyne.adas.l1.perf.PerfMonitor
import com.lyne.adas.l1.perf.ThermalManager
import com.lyne.adas.l1.perf.TierSelector
import com.lyne.adas.l1.recording.RingBufferRecorder
import com.lyne.adas.l1.sensors.LightSensor
import com.lyne.adas.l1.sensors.LocationProvider
import com.lyne.adas.l1.sensors.MotionProvider
import java.io.File
import java.util.ArrayDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Top-level orchestration: resolves the device tier, builds the camera→inference→fusion→alert
 * pipeline for that tier, fuses sensor data each frame, and publishes [AdasUiState] for the HUD.
 * Lifecycle-safe: [start]/[stop] are idempotent and tear inference + camera down cleanly.
 */
class AdasController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
) {
    private val _state = MutableStateFlow(AdasUiState())
    val state: StateFlow<AdasUiState> = _state.asStateFlow()

    private val settings = SettingsStore(context)
    private val tripStore = TripStore(context)
    private var config: AdasConfig = settings.loadConfig()

    private val tierSelector = TierSelector(context)
    private val calibration = CalibrationStore(context)
    private val perf = PerfMonitor()
    private val thermal = ThermalManager(context)
    private val location = LocationProvider(context)
    private val motion = MotionProvider(context)
    private val light = LightSensor(context)
    private val alerts = AlertManager(context)
    private val camera = CameraController(context, lifecycleOwner)

    // Day/night
    private var dayNightMode: DayNightMode = settings.dayNightMode
    @Volatile private var nightAuto: Boolean = light.isNight

    // Drive session + recent-event log ring.
    private var session: DriveSession? = null
    private val eventRing = ArrayDeque<AdasEvent>()
    private var recentSnapshot: List<AdasEvent> = emptyList()

    private var detectors: DetectorSet? = null
    private var scheduler: InferenceScheduler? = null
    private var pool: ImageBuffers? = null
    private var analyzer: FrameAnalyzer? = null
    private var fusion: FusionEngine? = null
    private var recorder: RingBufferRecorder? = null
    private var rovix: com.lyne.adas.l1.logging.RovixEventWriter? = null

    private var previewView: PreviewView? = null
    @Volatile private var started = false

    @Volatile private var baseIntrinsics: CameraIntrinsics = CameraIntrinsics.DEFAULT
    @Volatile private var effIntrinsics: CameraIntrinsics = CameraIntrinsics.DEFAULT
    @Volatile private var distanceScale: Float = 1f
    @Volatile private var cameraHeightM: Float = CameraGeometry.DEFAULT_CAMERA_HEIGHT_M
    private var streamIntrinsics: CameraIntrinsics = CameraIntrinsics.DEFAULT
    private var streamW = 0; private var streamH = 0
    private var modelInputPx = 256
    private var accuracyLog: AccuracyLogger? = null
    private val rangeCheck = com.lyne.adas.l1.logging.RangeCheck(context)
    private var lastUiPushMs = 0L
    private var lastDiagMs = 0L
    private var startedMs = 0L
    private val diagEvents = StringBuilder()
    private val leadSampler = com.lyne.adas.l1.inference.BitmapLeadSampler()

    // Camera self-check (blocked lens / bad mount) and phone battery/heat guidance.
    @Volatile private var cameraHealth = CameraHealthMonitor()
    private var lastBatteryMs = 0L
    @Volatile private var batteryPct: Int? = null
    @Volatile private var charging: Boolean? = null

    fun start(preview: PreviewView?) {
        startedMs = System.currentTimeMillis()
        if (started) return
        started = true
        previewView = preview

        val resolved = tierSelector.resolve()
        val profile = resolved.profile
        perf.tierName = resolved.tier.name
        perf.inputResolution = profile.inputResolution

        baseIntrinsics = IntrinsicsReader.read(context)
        effIntrinsics = calibration.effectiveIntrinsics(baseIntrinsics)
        distanceScale = calibration.distanceScale
        cameraHeightM = calibration.cameraHeightM
        streamW = 0; streamH = 0
        modelInputPx = if (profile.useNanoModels) 256 else 320
        motion.mount.seed(calibration.lastPitchRad, calibration.lastRollTan)
        alerts.voiceEnabled = config.voiceAlerts
        cameraHealth = CameraHealthMonitor()
        lastBatteryMs = 0L

        buildPipeline()

        session = DriveSession(System.currentTimeMillis())

        if (location.hasPermission()) location.start()
        if (motion.available) { motion.speedEstimator = location.estimator; motion.start() }
        light.start { night -> nightAuto = night; pushNight() }
        thermal.start { status, label ->
            scheduler?.setThermalStatus(status)
            perf.thermal = label
            pushDeviceHints()
        }

        val target = analysisTargetFor(profile.inputResolution)
        camera.start(
            previewView = preview,
            analyzer = analyzer!!,
            analysisTarget = target,
            videoCapture = recorder?.buildUseCase(),
            onReady = { pushBase(resolved.tier, resolved.probeSummary()) },
            onError = { t -> _state.value = _state.value.copy(error = t.message ?: "camera error", cameraReady = false) },
            onDashcamBound = { ok -> if (ok) recorder?.onBound() else recorder?.onBindFailed() },
        )
        pushBase(resolved.tier, resolved.probeSummary())
        Log.i(TAG, "started tier=${resolved.tier} obj=${detectors?.obj?.name} lane=${detectors?.lane?.name} sign=${detectors?.sign?.name}")
    }

    private fun buildPipeline() {
        val resolved = tierSelector.resolve()
        val profile = resolved.profile
        val dets = DetectorProvider.build(context, config, profile)
        detectors = dets
        perf.backend = dets.obj.backend
        fusion = FusionEngine(config, profile.features, calibration.heightScale,
            calibration.autoCalEnabled && !config.videoTestMode)
        accuracyLog = if (config.accuracyLog) AccuracyLogger(context) else null
        recorder = RingBufferRecorder(context, config, profile)
        rovix = if (config.emitRovixSidecar)
            com.lyne.adas.l1.logging.RovixEventWriter(context, resolved.tier, dets.obj.backend) else null

        val pl = ImageBuffers(profile.inputResolution, profile.pixelFormat, capacity = profile.inferenceQueueDepth + 2)
        pool = pl
        val sch = InferenceScheduler(
            detectors = dets,
            profile = profile,
            perf = perf,
            onResult = ::onPerception,
            recycle = { frame -> pl.release(frame.bitmap) },
        )
        scheduler = sch
        analyzer = FrameAnalyzer(pl, sch, perf, ::onFrameStats)
    }

    private fun onPerception(p: Perception) {
        val f = fusion ?: return
        val nowMs = System.currentTimeMillis()
        val video = config.videoTestMode
        // GPS speed, held and dead-reckoned with the IMU through short outages (tunnels, underpasses).
        val speed = if (video) config.videoTestSpeedKph / 3.6f else location.fusedSpeedMps
        val speedEstimated = !video && location.speedEstimated
        scheduler?.setSpeed(speed, nowMs)
        motion.longAccel = location.longAccel
        val geom = geometry(f)
        // The lane-line detector measures in metres with the same geometry (used from the next frame on).
        scheduler?.setLaneGeometry(geom.horizonY(0.5f), geom.tanHalfH, geom.tanHalfV, geom.cameraHeightM)
        // The pooled frame is only valid during this callback: expose it to the brake-light sampler
        // for the duration of the fusion step.
        leadSampler.bitmap = p.frame?.bitmap
        val raw = try {
            f.update(
                p = p,
                speedMps = speed,
                yawRate = if (motion.hasGyro && !video) motion.yawRate else 0f,
                geom = geom,
                inputPx = if (p.objectInputPx > 0) p.objectInputPx else modelInputPx,
                nowMs = nowMs,
                pixels = leadSampler,
            )
        } finally { leadSampler.bitmap = null }
        // Camera self-check: mount verdict from the IMU; a blocked lens suspends collision warnings.
        cameraHealth.onMount(
            nowMs, motion.mount.pitchRad,
            Math.toDegrees(kotlin.math.atan(motion.mount.rollTan.toDouble())).toFloat(),
            streamIntrinsics.verticalFovDeg, enabled = !video && motion.available,
        )
        val health = cameraHealth.health
        val result = if (health.blocked) CameraHealthMonitor.suppressFcw(raw) else raw
        if (nowMs - lastBatteryMs >= BATTERY_POLL_MS) { lastBatteryMs = nowMs; readBattery() }
        alerts.onResult(result, nowMs, speed * 3.6f)
        accuracyLog?.record(nowMs, raw) // raw measurements, before any warning suppression
        for (e in result.events) diagEvents.append(e.type.name).append(':').append(e.severity.name.take(4)).append(' ')
        if (nowMs - lastDiagMs >= 1000L) { lastDiagMs = nowMs; logDiag(result, speed); diagEvents.setLength(0); pushDeviceHints() }
        val rcChanged = rangeCheck.onResult(result, nowMs)
        session?.tick(nowMs, location.speedMps, location.latitude, location.longitude, result.events)
        if (result.topSeverity == com.lyne.adas.l1.fusion.Severity.CRITICAL) recorder?.onEvent()
        if (result.events.isNotEmpty()) {
            rovix?.let { w -> result.events.forEach(w::record) }
            synchronized(eventRing) {
                for (e in result.events) { eventRing.addLast(e); if (eventRing.size > 100) eventRing.pollFirst() }
                recentSnapshot = eventRing.toList()
            }
        }
        perf.backend = p.objectBackend
        // UI at <= ~20 Hz: recomposition costs more than inference on budget phones.
        if (result.events.isEmpty() && !rcChanged && nowMs - lastUiPushMs < 50L) return
        lastUiPushMs = nowMs
        val a = analyzer
        val aspect = if (a != null && a.displayHeight > 0) a.displayWidth.toFloat() / a.displayHeight else _state.value.frameAspect
        _state.value = _state.value.copy(
            fusion = result,
            perf = perf.snapshot(),
            frameAspect = aspect,
            session = session?.snapshot(nowMs),
            recentEvents = recentSnapshot,
            isNight = currentNight(),
            mountPitchDeg = motion.mount.pitchRad.let { if (it.isNaN()) null else Math.toDegrees(it.toDouble()).toFloat() },
            mountRollDeg = Math.toDegrees(kotlin.math.atan(motion.mount.rollTan.toDouble())).toFloat(),
            mountConvergence = motion.mount.convergence,
            rangeCheck = rangeCheck.state,
            cameraHealth = health,
            speedEstimated = speedEstimated,
        )
    }

    /** Analyzer-thread hook: cheap per-frame image statistics for the blocked-lens check. */
    private fun onFrameStats(s: FrameStats) {
        val before = cameraHealth.health
        val after = cameraHealth.onFrame(System.currentTimeMillis(), s.meanLuma, s.lumaStd, s.detail, ambientNight = light.isNight)
        if (after != before) {
            Log.i(TAG, "camera health: $after (luma=%.0f sd=%.1f detail=%.1f)".format(s.meanLuma, s.lumaStd, s.detail))
            _state.value = _state.value.copy(cameraHealth = after)
        }
    }

    /** Battery level/charging from the sticky ACTION_BATTERY_CHANGED intent (no receiver kept). */
    private fun readBattery() {
        try {
            val i = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
            val status = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            val plugged = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else null
            charging = plugged != 0 || status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            pushDeviceHints()
        } catch (t: Throwable) { Log.w(TAG, "battery read failed", t) }
    }

    private fun pushDeviceHints() {
        val gps = if (config.videoTestMode) com.lyne.adas.l1.perf.GpsState.OK
        else if (System.currentTimeMillis() - startedMs < GPS_GRACE_MS) com.lyne.adas.l1.perf.GpsState.OK // first fix takes a moment
        else location.gpsState()
        val hints: List<DeviceHint> = DeviceGuidance.hints(batteryPct, charging, DeviceGuidance.thermalStatusFromLabel(perf.thermal), gps)
        if (hints != _state.value.deviceHints) _state.value = _state.value.copy(deviceHints = hints)
    }

    /** 1 Hz pipeline summary for bench/road testing: `adb logcat | grep Lyne/Diag`. */
    private fun logDiag(r: com.lyne.adas.l1.fusion.FusionResult, speedMps: Float) {
        val objs = r.objects.joinToString(" ") { o ->
            "${o.cls.name.take(3)}#${o.id}${if (o.isLead) "*" else ""}" +
                (o.distanceM?.let { "@%.0f".format(it) } ?: "") + (if (o.inPath) "P" else "")
        }
        val ps = perf.snapshot()
        val ll = r.laneLines
        Log.i("Diag", "fps=%.1f th=%s deg=%s v=%s%s raw=%d trk=%d lead=%s±%s cl=%s ttc=%s fcw=%s vru=%s hw=%s ldw=%s lane=%s(lines %.2f %s/%s off=%s) top=%s ev=%s | %s".format(
            ps.fps, ps.thermal, ps.degradeLabel, if (speedMps.isNaN()) "NaN" else "%.0f".format(speedMps * 3.6f),
            if (!config.videoTestMode && location.speedEstimated) "~" else "",
            r.detections.size, r.objects.size,
            r.leadDistanceM?.let { "%.1f".format(it) } ?: "-", r.leadSigmaM?.let { "%.1f".format(it) } ?: "-",
            r.leadClosingMps?.let { "%.1f".format(it) } ?: "-", r.ttcSec?.let { "%.1f".format(it) } ?: "-",
            r.fcw, r.vru, r.headway, r.ldw,
            r.laneSource.name, ll.confidence, if (ll.hasLeft) "%.1f".format(ll.leftM) else "-",
            if (ll.hasRight) "%.1f".format(ll.rightM) else "-", r.laneOffset?.let { "%.2f".format(it) } ?: "-",
            (r.topMessage ?: "-") + (if (r.leadBraking) " [BRK]" else ""),
            diagEvents.toString().trim().ifEmpty { "-" }, objs))
    }

    /** Camera geometry for this frame: stream FoV, mount height x auto-cal, IMU pitch/roll. */
    private fun geometry(f: FusionEngine): CameraGeometry {
        val a = analyzer
        if (a != null && (a.displayWidth != streamW || a.displayHeight != streamH) && a.displayWidth > 0) {
            streamW = a.displayWidth; streamH = a.displayHeight
            streamIntrinsics = effIntrinsics.forStream(streamW, streamH)
            Log.i(TAG, "stream ${streamW}x$streamH hFov=${streamIntrinsics.horizontalFovDeg} vFov=${streamIntrinsics.verticalFovDeg}")
        }
        val m = motion.mount
        val video = config.videoTestMode
        val pitch = when {
            video -> VIDEO_PITCH_RAD
            m.pitchRad.isNaN() -> DEFAULT_PITCH_RAD
            else -> m.pitchRad.coerceIn(-0.35f, 0.35f)
        }
        val pitchSigma = if (video || m.pitchRad.isNaN()) 0.05f else m.pitchSigma()
        return CameraGeometry(
            hFovDeg = streamIntrinsics.horizontalFovDeg,
            vFovDeg = streamIntrinsics.verticalFovDeg,
            cameraHeightM = cameraHeightM * f.autoCal.scale,
            pitchRad = pitch,
            rollTan = if (video) 0f else m.rollTan.coerceIn(-0.2f, 0.2f),
            distanceScale = distanceScale,
            pitchSigmaRad = pitchSigma,
        )
    }

    private fun currentNight(): Boolean = when (dayNightMode) {
        DayNightMode.AUTO -> nightAuto
        DayNightMode.DAY -> false
        DayNightMode.NIGHT -> true
    }

    private fun pushNight() {
        _state.value = _state.value.copy(isNight = currentNight(), dayNightMode = dayNightMode)
    }

    private fun pushBase(tier: DeviceTier, probe: String) {
        val profile = tierSelector.resolve().profile
        _state.value = _state.value.copy(
            cameraReady = true,
            tier = tier,
            profile = profile,
            probeSummary = probe,
            usingStub = detectors?.obj?.isStub ?: true,
            signStub = detectors?.sign?.isStub ?: true,
            debugInject = config.debugInjectSynthetic,
            videoTest = config.videoTestMode,
            muted = alerts.muted,
            intrinsics = effIntrinsics,
            calibrated = calibration.isCalibrated,
            perf = perf.snapshot(),
            isNight = currentNight(),
            dayNightMode = dayNightMode,
            sensitivity = settings.sensitivity,
            showPerf = config.showPerfOverlay,
            cameraHeightM = cameraHeightM,
            vehiclePreset = calibration.vehiclePreset,
            autoCalEnabled = calibration.autoCalEnabled,
            distanceScale = distanceScale,
        )
    }

    // --- Runtime controls (debug screen / HUD) ---

    fun toggleMute() { alerts.muted = !alerts.muted; _state.value = _state.value.copy(muted = alerts.muted) }

    fun setTierOverride(tier: DeviceTier?) {
        tierSelector.setOverride(tier)
        restart()
    }

    fun applyConfig(newConfig: AdasConfig) {
        config = newConfig
        settings.saveConfig(newConfig)
        restart()
    }

    fun setSensitivity(preset: SensitivityPreset) {
        config = settings.applyPreset(preset)
        _state.value = _state.value.copy(sensitivity = preset)
        restart()
    }

    fun setDayNightMode(mode: DayNightMode) {
        dayNightMode = mode
        settings.dayNightMode = mode
        pushNight()
    }

    fun togglePerf() {
        config = config.copy(showPerfOverlay = !config.showPerfOverlay)
        settings.saveConfig(config)
        _state.value = _state.value.copy(showPerf = config.showPerfOverlay)
    }

    /** Location was granted while running (asked after start): begin GPS speed updates now. */
    fun onLocationPermissionGranted() { if (started) location.start() }

    fun isOnboarded(): Boolean = settings.onboarded
    fun needsDisclaimer(): Boolean = com.lyne.adas.l1.config.SafetyDisclaimer.needsAcceptance(settings.disclaimerAcceptedVersion)
    fun acceptDisclaimer() { settings.disclaimerAcceptedVersion = com.lyne.adas.l1.config.SafetyDisclaimer.VERSION }
    fun setOnboarded() { settings.onboarded = true }
    fun currentConfig(): AdasConfig = config

    /** Share the ROVIX sidecar via a chooser (FileProvider content URI). */
    fun shareRovix() {
        val path = rovix?.path() ?: return
        val file = File(path)
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Export ROVIX events").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            Log.w(TAG, "share rovix failed", t)
        }
    }

    /** Dashcam clips saved on disk (newest first), independent of recorder lifecycle. */
    fun listClips(): List<File> {
        val dir = File(context.getExternalFilesDir(null), "dashcam")
        return (dir.listFiles { f -> f.name.startsWith("clip_") && f.extension == "mp4" } ?: emptyArray())
            .sortedByDescending { it.lastModified() }
    }

    fun playClip(file: File) = openClip(file, Intent.ACTION_VIEW, "Play clip")
    fun shareClip(file: File) = openClip(file, Intent.ACTION_SEND, "Share clip")

    private fun openClip(file: File, action: String, title: String) {
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(action).apply {
                if (action == Intent.ACTION_SEND) { type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, uri) }
                else { setDataAndType(uri, "video/mp4") }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) { Log.w(TAG, "open clip failed", t) }
    }

    fun setFovOverride(deg: Float?) {
        calibration.fovOverrideDeg = deg
        effIntrinsics = calibration.effectiveIntrinsics(baseIntrinsics)
        streamW = 0; streamH = 0 // force stream-FoV recompute on the next frame
        _state.value = _state.value.copy(intrinsics = effIntrinsics, calibrated = calibration.isCalibrated)
    }

    fun setCameraHeight(m: Float, preset: VehiclePreset?) {
        calibration.cameraHeightM = m
        calibration.vehiclePreset = preset
        cameraHeightM = calibration.cameraHeightM
        _state.value = _state.value.copy(cameraHeightM = cameraHeightM, vehiclePreset = preset, calibrated = calibration.isCalibrated)
    }

    fun setAutoCal(enabled: Boolean) {
        calibration.autoCalEnabled = enabled
        _state.value = _state.value.copy(autoCalEnabled = enabled)
        restart()
    }

    fun resetAutoCal() {
        calibration.resetAutoCal()
        restart()
    }

    fun startRangeCheck(trueM: Float) {
        rangeCheck.start(trueM, System.currentTimeMillis())
        _state.value = _state.value.copy(rangeCheck = rangeCheck.state)
    }

    fun cancelRangeCheck() {
        rangeCheck.cancel()
        _state.value = _state.value.copy(rangeCheck = rangeCheck.state)
    }

    /** Share all accuracy files (range checks + per-frame drive logs) in one go. */
    fun shareAccuracyLog() {
        val dir = File(context.getExternalFilesDir(null), "accuracy")
        val files = dir.listFiles { f -> f.extension == "csv" }?.sortedByDescending { it.lastModified() }?.take(10)
        if (files.isNullOrEmpty()) return
        try {
            val uris = ArrayList(files.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) })
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/csv"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Export accuracy data").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) { Log.w(TAG, "share csv failed", t) }
    }

    /** Multiplies the current manual distance correction by [factor]; 1.0 resets it. */
    fun setDistanceScale(factor: Float) {
        calibration.distanceScale = if (factor == 1.0f) 1.0f else calibration.distanceScale * factor
        distanceScale = calibration.distanceScale
        _state.value = _state.value.copy(calibrated = calibration.isCalibrated, distanceScale = distanceScale)
    }

    private fun restart() {
        if (!started) return
        stop()
        start(previewView)
    }

    fun stop() {
        if (!started) return
        started = false
        // Persist the finished drive for trip history.
        session?.let { s -> if (s.hasData) runCatching { tripStore.save(s.toTrip(System.currentTimeMillis())) } }
        session = null
        if (!config.videoTestMode) { // never learn calibration from a phone aimed at a monitor
            fusion?.let { f -> if (calibration.autoCalEnabled) calibration.heightScale = f.autoCal.scale }
            motion.mount.pitchRad.takeIf { !it.isNaN() }?.let { calibration.lastPitchRad = it; calibration.lastRollTan = motion.mount.rollTan }
        }
        accuracyLog?.close(); accuracyLog = null
        recorder?.stop(); recorder = null
        camera.stop()
        thermal.stop()
        location.stop()
        motion.stop()
        light.stop()
        scheduler?.close()
        analyzer?.recycle()
        pool?.recycleAll()
        scheduler = null; analyzer = null; pool = null; detectors = null; fusion = null
    }

    /** Past drives, newest first, for the trip-history screen. */
    fun recentTrips(): List<Trip> = tripStore.list()

    fun release() {
        stop()
        camera.shutdown()
        alerts.close()
    }

    private fun analysisTargetFor(inputRes: Int): Size {
        // Keep analysis modestly above the model input so downscale stays sharp, capped for low-end.
        return when {
            inputRes >= 384 -> Size(1280, 720)
            inputRes >= 320 -> Size(960, 540)
            else -> Size(640, 480)
        }
    }

    companion object {
        /** Don't nag about GPS during the first fix after start. */
        private const val GPS_GRACE_MS = 20_000L
        private const val TAG = "AdasController"
        /** Typical windshield mount looks ~3 deg down until the IMU says otherwise. */
        private const val DEFAULT_PITCH_RAD = 0.05f
        /** Dashcam footage usually has the horizon slightly above centre. */
        private const val VIDEO_PITCH_RAD = 0.03f
        /** Battery is read from the sticky intent at most this often. */
        private const val BATTERY_POLL_MS = 30_000L
    }
}

private fun com.lyne.adas.l1.perf.ResolvedTier.probeSummary(): String =
    probe?.summary ?: (if (overridden) "tier override=${tier.name}" else "tier=${tier.name} (cached)")
