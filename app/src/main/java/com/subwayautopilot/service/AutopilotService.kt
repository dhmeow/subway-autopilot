package com.subwayautopilot.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.subwayautopilot.MainActivity
import com.subwayautopilot.R
import com.subwayautopilot.data.AppPrefs
import com.subwayautopilot.engine.DecisionEngine
import com.subwayautopilot.state.AutopilotPhase
import com.subwayautopilot.state.AutopilotSnapshot
import com.subwayautopilot.state.AutopilotState
import com.subwayautopilot.vision.OpenCvRuntime
import com.subwayautopilot.vision.Playfield
import com.subwayautopilot.vision.SceneAnalysis
import com.subwayautopilot.vision.SwipeAction
import com.subwayautopilot.vision.SimDebug
import com.subwayautopilot.vision.VisionAnalyzer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service that owns the whole autopilot loop:
 *
 *  MediaProjection -> ImageReader -> VisionAnalyzer -> DecisionEngine
 *      -> AccessibilityService.performSwipe()
 *
 * It also owns the floating panel and the ongoing notification.
 * All work is local. The app has no internet permission.
 */
class AutopilotService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineLock = Any()

    private lateinit var prefs: AppPrefs
    private var overlay: OverlayController? = null

    private val engine = DecisionEngine()
    private val vision = VisionAnalyzer()

    @Volatile
    private var paused = false

    @Volatile
    private var captureActive = false

    @Volatile
    private var shuttingDown = false

    @Volatile
    private var targetFps = AppPrefs.DEFAULT_TARGET_FPS

    @Volatile
    private var swipeDurationMs = AppPrefs.DEFAULT_SWIPE_MS.toLong()

    @Volatile
    private var collectCoins = false

    @Volatile
    private var detailedReadout = false

    @Volatile
    private var lastAccessibilityReady = true

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var captureW = 0
    private var captureH = 0
    private var frameBitmap: Bitmap? = null
    private var reusePadded: ByteArray? = null
    private var reuseContiguous: ByteArray? = null

    private var lastProcessedAt = 0L
    private var lastEngineStepAt = 0L
    private var lastFrameAt = 0L
    private var visionError: String? = null
    private var lastVisionErrorPublishedAt = 0L
    private var noFramesReported = false
    private var validSceneStreak = 0
    private var smoothedFps = 0f
    private val frameTimes = ArrayDeque<Long>()

    /**
     * Watches the capture loop. If no frame reaches the vision pass for
     * [NO_FRAMES_TIMEOUT_MS], the panel shows an error instead of a silent
     * "Waiting" state. A working frame clears it again.
     */
    private val frameWatchdog = object : Runnable {
        override fun run() {
            if (shuttingDown || !captureActive) return
            mainHandler.postDelayed(this, WATCHDOG_PERIOD_MS)
            if (paused) return
            val now = SystemClock.elapsedRealtime()
            if (lastFrameAt != 0L && now - lastFrameAt > NO_FRAMES_TIMEOUT_MS && !noFramesReported) {
                noFramesReported = true
                AutopilotState.update {
                    it.copy(
                        running = true,
                        captureReady = true,
                        paused = false,
                        phase = AutopilotPhase.ERROR,
                        statusLine = getString(R.string.status_no_frames),
                        detailLine = getString(R.string.status_no_frames_detail),
                        detectionLabel = DETECT_ERROR,
                        fps = 0f
                    )
                }
            }
        }
    }

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applyPreferences() }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        applyPreferences()
        prefs.registerListener(prefsListener)
        createNotificationChannel()

        overlay = OverlayController(
            context = this,
            onStart = { resumeAutopilot() },
            onPause = { pauseAutopilot() },
            onStop = { stopAutopilot(endedBySystem = false) }
        )

        serviceScope.launch {
            AutopilotState.snapshot.collect { snapshot ->
                overlay?.render(snapshot)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_PAUSE -> pauseAutopilot()
            ACTION_RESUME -> resumeAutopilot()
            ACTION_STOP -> stopAutopilot(endedBySystem = false)
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shuttingDown = true
        captureActive = false
        cleanupCapture()
        overlay?.remove()
        try {
            prefs.unregisterListener(prefsListener)
        } catch (_: Throwable) {
            // Already unregistered.
        }
        serviceScope.cancel()
        AutopilotState.reset()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Start / pause / resume / stop
    // ---------------------------------------------------------------------

    private fun handleStart(intent: Intent) {
        if (captureActive) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.w(TAG, "Start without a valid MediaProjection consent result")
            abortStart()
            return
        }
        if (!OpenCvRuntime.ensureLoaded()) {
            toast(getString(R.string.toast_opencv_failed))
            abortStart()
            return
        }
        val selfCheckError = runVisionSelfCheck()
        if (selfCheckError != null) {
            Log.e(TAG, "Vision self-check failed", selfCheckError)
            toast(getString(R.string.toast_vision_selfcheck_failed, shortError(selfCheckError)))
            abortStart()
            return
        }

        shuttingDown = false
        paused = false
        // Re-register in case a previous stop left this instance alive briefly.
        prefs.registerListener(prefsListener)
        lastProcessedAt = 0L
        lastEngineStepAt = 0L
        validSceneStreak = 0
        smoothedFps = 0f
        frameTimes.clear()
        lastAccessibilityReady = AutopilotAccessibilityService.instance != null

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            toast(getString(R.string.status_capture_failed))
            abortStart()
            return
        }

        AutopilotState.update {
            AutopilotSnapshot(
                running = true,
                captureReady = false,
                paused = false,
                phase = AutopilotPhase.STARTING,
                statusLine = getString(R.string.status_starting),
                detailLine = getString(R.string.status_starting_detail),
                detectionLabel = DETECT_WAIT
            )
        }

        val shown = overlay?.show() == true
        if (!shown) {
            Log.e(TAG, "Overlay could not be shown")
            toast(getString(R.string.dialog_need_overlay_message))
            abortStart()
            return
        }
        overlay?.render(AutopilotState.snapshot.value)

        val now = SystemClock.elapsedRealtime()
        synchronized(engineLock) {
            engine.reset(now)
        }

        if (!startCapture(resultCode, resultData)) {
            Log.e(TAG, "Capture could not start")
            stopAutopilot(endedBySystem = false)
            return
        }

        captureActive = true
        lastFrameAt = SystemClock.elapsedRealtime()
        visionError = null
        noFramesReported = false
        mainHandler.removeCallbacks(frameWatchdog)
        mainHandler.postDelayed(frameWatchdog, WATCHDOG_PERIOD_MS)
        val accReady = AutopilotAccessibilityService.instance != null
        AutopilotState.update {
            it.copy(
                captureReady = true,
                paused = false,
                phase = AutopilotPhase.WAITING_FOR_GAME,
                statusLine = getString(R.string.status_waiting),
                detailLine = getString(
                    if (accReady) R.string.status_waiting_detail else R.string.status_waiting_accessibility
                ),
                detectionLabel = DETECT_WAIT
            )
        }
    }

    private fun abortStart() {
        shuttingDown = true
        captureActive = false
        cleanupCapture()
        overlay?.remove()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
            // Not in foreground.
        }
        AutopilotState.reset()
        stopSelf()
    }

    private fun pauseAutopilot() {
        if (!captureActive) return
        val now = SystemClock.elapsedRealtime()
        synchronized(engineLock) {
            if (paused) return
            paused = true
            engine.onPaused(now)
        }
        frameTimes.clear()
        smoothedFps = 0f
        val (lane, coins) = readEngineSummary()
        AutopilotState.update {
            it.copy(
                paused = true,
                phase = AutopilotPhase.PAUSED,
                statusLine = getString(R.string.status_paused_line),
                detailLine = getString(R.string.status_paused_overlay_detail),
                detectionLabel = DETECT_PAUSED,
                fps = 0f,
                lane = lane,
                coinsEstimated = coins
            )
        }
        Log.i(TAG, "Autopilot paused")
    }

    private fun resumeAutopilot() {
        if (!captureActive) return
        val now = SystemClock.elapsedRealtime()
        synchronized(engineLock) {
            if (!paused) return
            paused = false
            engine.onResumed(now)
        }
        lastProcessedAt = 0L
        lastEngineStepAt = 0L
        lastFrameAt = SystemClock.elapsedRealtime()
        visionError = null
        noFramesReported = false
        validSceneStreak = 0
        frameTimes.clear()
        smoothedFps = 0f
        val accReady = AutopilotAccessibilityService.instance != null
        AutopilotState.update {
            it.copy(
                paused = false,
                phase = AutopilotPhase.WAITING_FOR_GAME,
                statusLine = getString(R.string.status_waiting),
                detailLine = getString(
                    if (accReady) R.string.status_waiting_detail else R.string.status_waiting_accessibility
                ),
                detectionLabel = DETECT_WAIT,
                fps = 0f
            )
        }
        Log.i(TAG, "Autopilot resumed")
    }

    private fun stopAutopilot(endedBySystem: Boolean) {
        if (shuttingDown) return
        shuttingDown = true
        captureActive = false
        paused = false
        cleanupCapture()
        overlay?.remove()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
            // Not in foreground.
        }
        AutopilotState.reset()
        if (endedBySystem) {
            toast(getString(R.string.status_capture_ended))
        }
        Log.i(TAG, "Autopilot stopped")
        stopSelf()
    }

    private fun cleanupCapture() {
        mainHandler.removeCallbacks(frameWatchdog)
        try {
            imageReader?.setOnImageAvailableListener(null, null)
        } catch (_: Throwable) {
            // Ignore.
        }
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // Ignore.
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Throwable) {
            // Ignore.
        }
        imageReader = null

        val projection = mediaProjection
        mediaProjection = null
        if (projection != null) {
            try {
                projection.stop()
            } catch (_: Throwable) {
                // Session already ended.
            }
        }

        captureHandler?.removeCallbacksAndMessages(null)
        captureHandler = null
        captureThread?.quitSafely()
        captureThread = null

        frameBitmap = null
        reusePadded = null
        reuseContiguous = null
    }

    // ---------------------------------------------------------------------
    // Screen capture
    // ---------------------------------------------------------------------

    private fun startCapture(resultCode: Int, resultData: Intent): Boolean {
        val manager = getSystemService(MediaProjectionManager::class.java) ?: return false
        val projection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            Log.e(TAG, "getMediaProjection failed", t)
            null
        } ?: return false

        val screen = realScreenSize()
        if (screen.x <= 0 || screen.y <= 0) return false

        val thread = HandlerThread("AutopilotCapture", Process.THREAD_PRIORITY_DEFAULT)
        thread.start()
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        val maxDim = max(screen.x, screen.y).toFloat()
        val scale = min(1f, CAPTURE_MAX_DIM / maxDim)
        // Width multiple of 16 keeps RGBA rows aligned on most GPUs.
        var capW = ((screen.x * scale) / 16f).roundToInt().coerceAtLeast(4) * 16
        var capH = ((screen.y * scale) / 2f).roundToInt().coerceAtLeast(32) * 2
        if (capW > screen.x) capW = (screen.x / 16) * 16
        if (capH > screen.y) capH = (screen.y / 2) * 2
        val densityDpi = (resources.displayMetrics.densityDpi * scale).roundToInt().coerceAtLeast(120)

        captureW = capW
        captureH = capH
        frameBitmap = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888)
        reusePadded = null
        reuseContiguous = null
        lastProcessedAt = 0L

        mediaProjection = projection

        return try {
            // Android 14+ requires the callback before createVirtualDisplay().
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(TAG, "MediaProjection session ended")
                        if (!shuttingDown && captureActive) {
                            mainHandler.post {
                                if (!shuttingDown && captureActive) {
                                    stopAutopilot(endedBySystem = true)
                                }
                            }
                        }
                    }
                },
                handler
            )

            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, MAX_IMAGES)
            imageReader = reader
            reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)

            virtualDisplay = projection.createVirtualDisplay(
                "SubwayAutopilotCapture",
                capW,
                capH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            Log.i(TAG, "Capture started: ${capW}x${capH} @ ${densityDpi}dpi")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", t)
            cleanupCapture()
            false
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage failed", t)
            return
        } ?: return

        if (!captureActive || paused) {
            image.close()
            return
        }

        val now = SystemClock.elapsedRealtime()
        val interval = (1000f / targetFps.coerceIn(AppPrefs.MIN_TARGET_FPS, AppPrefs.MAX_TARGET_FPS)).roundToInt()
        if (lastProcessedAt != 0L && now - lastProcessedAt < interval) {
            image.close()
            return
        }
        lastProcessedAt = now

        val bitmap: Bitmap? = try {
            copyImageToBitmap(image)
        } catch (t: Throwable) {
            Log.w(TAG, "Frame copy failed", t)
            null
        } finally {
            image.close()
        }
        if (bitmap == null) return

        processFrame(bitmap, now)
    }

    private fun copyImageToBitmap(image: Image): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (pixelStride != 4) {
            Log.w(TAG, "Unsupported pixel stride $pixelStride")
            return null
        }

        val bitmap = frameBitmap?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { frameBitmap = it }

        buffer.rewind()
        if (rowStride == width * 4) {
            bitmap.copyPixelsFromBuffer(buffer)
            return bitmap
        }

        // Rows may have alignment padding. Copy row by row into a packed buffer.
        val rowBytes = width * 4
        val padded = reusePadded?.takeIf { it.size >= rowStride }
            ?: ByteArray(rowStride).also { reusePadded = it }
        val packed = reuseContiguous?.takeIf { it.size >= rowBytes * height }
            ?: ByteArray(rowBytes * height).also { reuseContiguous = it }
        for (row in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val read = min(rowStride, remaining)
            buffer.get(padded, 0, read)
            System.arraycopy(padded, 0, packed, row * rowBytes, min(rowBytes, read))
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
        return bitmap
    }

    // ---------------------------------------------------------------------
    // Vision -> decision -> gesture
    // ---------------------------------------------------------------------

    private fun processFrame(bitmap: Bitmap, now: Long) {
        if (!captureActive) return
        lastFrameAt = now

        val laneHint = synchronized(engineLock) { engine.lane }
        val scene: SceneAnalysis = try {
            vision.analyze(bitmap, overlay?.normBounds, laneHint)
        } catch (t: Throwable) {
            Log.e(TAG, "Vision analysis failed", t)
            publishVisionError(t, now)
            return
        }
        if (!captureActive || paused) return
        visionError = null
        noFramesReported = false

        val dtMs = if (lastEngineStepAt == 0L) 0L else now - lastEngineStepAt
        lastEngineStepAt = now

        val decision: DecisionEngine.Decision = synchronized(engineLock) {
            engine.step(scene, now, dtMs, collectCoins)
        }
        if (decision.action != SwipeAction.NONE) {
            dispatchDecision(decision)
        }

        updateFps(now)

        val accReady = AutopilotAccessibilityService.instance != null
        lastAccessibilityReady = accReady
        publishRunningState(scene, now, accReady)
    }

    /**
     * Runs the full vision pass on a small synthetic frame before capture
     * starts, so a broken vision pipeline is reported at once.
     */
    private fun runVisionSelfCheck(): Throwable? {
        val bitmap = Bitmap.createBitmap(72, 160, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.rgb(140, 118, 176))
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(20, 90, 60)
            }
            canvas.drawRect(28f, 70f, 44f, 120f, paint)
            vision.analyze(bitmap, null, Playfield.CENTRE_LANE)
            null
        } catch (t: Throwable) {
            t
        } finally {
            bitmap.recycle()
        }
    }

    /** Shows a vision failure in the panel instead of a silent wait state. */
    private fun publishVisionError(t: Throwable, now: Long) {
        val message = shortError(t)
        val changed = message != visionError
        if (!changed && now - lastVisionErrorPublishedAt < VISION_ERROR_REPEAT_MS) return
        visionError = message
        lastVisionErrorPublishedAt = now
        AutopilotState.update {
            it.copy(
                running = true,
                captureReady = true,
                paused = false,
                phase = AutopilotPhase.ERROR,
                statusLine = getString(R.string.status_vision_error),
                detailLine = getString(R.string.status_vision_error_detail, message),
                detectionLabel = DETECT_ERROR,
                fps = (smoothedFps * 10f).roundToInt() / 10f
            )
        }
    }

    private fun shortError(t: Throwable): String {
        return (t.message ?: t.javaClass.simpleName).replace('\n', ' ').trim().take(80)
    }

    /** Hands one decision to the accessibility service on the main thread. */
    private fun dispatchDecision(decision: DecisionEngine.Decision) {
        mainHandler.post {
            if (!captureActive || paused || shuttingDown) {
                failDecision(decision)
                return@post
            }
            val accessibility = AutopilotAccessibilityService.instance
            if (accessibility == null) {
                failDecision(decision)
                return@post
            }
            val queued = try {
                accessibility.performSwipe(decision.action, swipeDurationMs) { ok ->
                    if (!ok) failDecision(decision)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "performSwipe threw", t)
                false
            }
            if (!queued) {
                failDecision(decision)
            } else {
                Log.d(TAG, "Swipe queued: ${decision.action} (${decision.reason})")
            }
        }
    }

    /** Rolls back the optimistic engine state after a failed dispatch. */
    private fun failDecision(decision: DecisionEngine.Decision) {
        captureHandler?.post {
            synchronized(engineLock) {
                engine.onActionFailed(decision, SystemClock.elapsedRealtime())
            }
        }
    }

    private fun updateFps(now: Long) {
        frameTimes.addLast(now)
        while (frameTimes.isNotEmpty() && now - frameTimes.first() > 1000L) {
            frameTimes.removeFirst()
        }
        val count = frameTimes.size
        val fps = if (count >= 3) {
            val span = now - frameTimes.first()
            if (span > 0L) (count - 1) * 1000f / span else 0f
        } else {
            0f
        }
        smoothedFps = if (smoothedFps <= 0f) fps else smoothedFps * 0.65f + fps * 0.35f
    }

    private fun publishRunningState(scene: SceneAnalysis, now: Long, accReady: Boolean) {
        val detail: String
        val statusLine: String
        val phase: AutopilotPhase
        val detect: String
        var laneNumber: Int? = null
        var latestReason = ""
        var latestAction = SwipeAction.NONE
        var coinsEstimate = 0

        synchronized(engineLock) {
            laneNumber = engine.lane + PlayfieldLaneOffset
            coinsEstimate = engine.estimatedCoins
            latestAction = engine.latestDecision.action
            if (engine.isLatestDecisionFresh(now)) {
                latestReason = reasonText(engine.latestDecision.reason)
            }
        }

        if (!scene.validGame) {
            validSceneStreak = 0
            phase = AutopilotPhase.WAITING_FOR_GAME
            statusLine = getString(R.string.status_waiting)
            detail = getString(
                if (accReady) R.string.status_waiting_detail else R.string.status_waiting_accessibility
            )
            detect = DETECT_WAIT
        } else {
            validSceneStreak++
            phase = AutopilotPhase.RUNNING
            statusLine = getString(R.string.status_active_line)
            detect = when {
                scene.overlayOverTrack -> DETECT_BLIND
                scene.hazards.isNotEmpty() -> DETECT_HAZARD
                else -> DETECT_CLEAR
            }
            detail = when {
                scene.overlayOverTrack -> getString(R.string.status_move_panel)
                latestReason.isNotEmpty() -> latestReason
                !accReady -> getString(R.string.status_reconnect)
                else -> detectionSummary(scene, laneNumber ?: PlayfieldCenterLane)
            }
        }

        AutopilotState.update {
            it.copy(
                running = true,
                captureReady = true,
                paused = false,
                phase = phase,
                statusLine = statusLine,
                detailLine = detail,
                detectionLabel = detect,
                fps = (smoothedFps * 10f).roundToInt() / 10f,
                lane = if (scene.validGame) laneNumber else null,
                coinsEstimated = coinsEstimate,
                lastAction = if (latestAction != SwipeAction.NONE) latestReason else "",
                debug = scene.debug
            )
        }
    }

    private fun detectionSummary(scene: SceneAnalysis, laneNumber: Int): String {
        val hazardLanes = scene.hazards.keys.sorted()
        val hazardText = when {
            hazardLanes.isEmpty() -> getString(R.string.status_track_clear)
            hazardLanes.size == 1 -> getString(R.string.hazard_summary_single, hazardLanes[0] + 1)
            else -> getString(
                R.string.hazard_summary_multi,
                hazardLanes.joinToString(", ") { "L${it + 1}" }
            )
        }
        return if (detailedReadout) {
            if (hazardLanes.isEmpty()) {
                getString(
                    R.string.status_lane_clear_with_counts,
                    laneNumber, scene.coinCount, scene.powerUpCount
                )
            } else {
                getString(
                    R.string.status_lane_hazards_with_counts,
                    laneNumber, hazardText, scene.coinCount, scene.powerUpCount
                )
            }
        } else {
            if (hazardLanes.isEmpty()) {
                getString(R.string.status_lane_clear, laneNumber)
            } else {
                getString(R.string.status_lane_hazards, laneNumber, hazardText)
            }
        }
    }

    private fun reasonText(reason: DecisionEngine.ReasonCode): String {
        return when (reason) {
            DecisionEngine.ReasonCode.NONE -> ""
            DecisionEngine.ReasonCode.JUMP_LOW -> getString(R.string.action_jump_low)
            DecisionEngine.ReasonCode.SLIDE_HIGH -> getString(R.string.action_slide_high)
            DecisionEngine.ReasonCode.TRAIN_LEFT -> getString(R.string.action_train_left)
            DecisionEngine.ReasonCode.TRAIN_RIGHT -> getString(R.string.action_train_right)
            DecisionEngine.ReasonCode.HAZARD_LEFT -> getString(R.string.action_hazard_left)
            DecisionEngine.ReasonCode.HAZARD_RIGHT -> getString(R.string.action_hazard_right)
            DecisionEngine.ReasonCode.COIN_LEFT -> getString(R.string.action_coin_left)
            DecisionEngine.ReasonCode.COIN_RIGHT -> getString(R.string.action_coin_right)
            DecisionEngine.ReasonCode.POWER_LEFT -> getString(R.string.action_power_left)
            DecisionEngine.ReasonCode.POWER_RIGHT -> getString(R.string.action_power_right)
        }
    }

    private fun readEngineSummary(): Pair<Int?, Int> {
        synchronized(engineLock) {
            return Pair(engine.lane + PlayfieldLaneOffset, engine.estimatedCoins)
        }
    }

    // ---------------------------------------------------------------------
    // Preferences, notification, helpers
    // ---------------------------------------------------------------------

    private fun applyPreferences() {
        val sens = prefs.sensitivityPercent / 100f
        vision.sensitivity = sens
        targetFps = prefs.targetFps
        swipeDurationMs = prefs.swipeDurationMs.toLong()
        collectCoins = prefs.collectCoins
        detailedReadout = prefs.detailedReadout
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.service_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AutopilotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText(getString(R.string.service_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                R.drawable.ic_stop,
                getString(R.string.service_notification_stop),
                stopIntent
            )
            .build()
    }

    private fun realScreenSize(): Point {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Point(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "SubwayAutopilotService"

        const val ACTION_START = "com.subwayautopilot.action.START_CAPTURE"
        const val ACTION_PAUSE = "com.subwayautopilot.action.PAUSE"
        const val ACTION_RESUME = "com.subwayautopilot.action.RESUME"
        const val ACTION_STOP = "com.subwayautopilot.action.STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "autopilot_capture"
        private const val NOTIFICATION_ID = 4201
        private const val CAPTURE_MAX_DIM = 960f
        private const val MAX_IMAGES = 2

        private const val DETECT_WAIT = "WAIT"
        private const val DETECT_CLEAR = "CLEAR"
        private const val DETECT_HAZARD = "HAZARD"
        private const val DETECT_PAUSED = "PAUSED"
        private const val DETECT_BLIND = "BLIND"
        private const val DETECT_ERROR = "ERROR"
        private const val WATCHDOG_PERIOD_MS = 1000L
        private const val NO_FRAMES_TIMEOUT_MS = 3000L
        private const val VISION_ERROR_REPEAT_MS = 1000L

        private const val PlayfieldLaneOffset = 1
        private const val PlayfieldCenterLane = 1

        /** Starts capture after the user granted MediaProjection consent. */
        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, AutopilotService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** Sends pause / resume / stop to an already running service. */
        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, AutopilotService::class.java).setAction(action)
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not send action $action", t)
            }
        }
    }
}
