package com.duckchess.live.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.ui.InAppChessActivity
import com.duckchess.live.ui.LiveMainActivity
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import com.duckchess.live.vision.GeometricArrowMask
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiveAnalyzerService : Service(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()

    private var windowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null
    private var boardOverlayView: BoardOverlayView? = null
    private var arrowParams: WindowManager.LayoutParams? = null
    private var floatingHudView: FloatingHudView? = null
    private var hudParams: WindowManager.LayoutParams? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var lastAppliedSettings: LiveSettings? = null
    private val engineReqGen = AtomicLong(0L)

    @Volatile
    private var serviceAlive = false

    @Volatile
    private var pendingSync = false

    @Volatile
    private var pendingManualSync = false

    @Volatile
    private var hasValidBoardSync = false

    @Volatile
    private var modalOccludedActive = false

    @Volatile
    private var hideOverlaysUntilMs = 0L

    @Volatile
    private var detectedNormRect: NormalizedRect? = null

    private var cachedDetectedRegion: BoardDetector.DetectedRegion? = null
    private var framePixelsBuffer: IntArray = IntArray(0)

    @Volatile
    private var currentSuggestions: List<MoveSuggestion> = emptyList()

    @Volatile
    private var currentArrowMask: BooleanArray? = null

    @Volatile
    private var overlayViewportW = 0

    @Volatile
    private var overlayViewportH = 0

    private var realScreenW = 1080
    private var realScreenH = 2400
    private var screenDpi = 420
    private var capW = 540
    private var capH = 1200

    private var latestFrameBitmap: Bitmap? = null
    private var latestFrameTimestampMs = 0L
    private var syncRequestedAtMs = 0L
    private var prevFrameThumb: IntArray? = null
    private var lastEvaluatedThumb: IntArray? = null
    private var lastFailedProbeThumb: IntArray? = null
    private var staticSinceMs = 0L
    private var lastAutoProbeMs = 0L
    private var lastHeartbeatMs = 0L
    private var holdingPieceSinceMs = 0L
    private var premoveQueuedSinceMs = 0L
    private var liveFrameVerifyCounter = 0
    private var needsFollowUpCheck = false
    private var arrowsTemporarilySuppressed = false
    private var arrowSuppressedOnceForCurrentMove = false
    private var rejectedWithArrowsCount = 0
    private var consecutiveRejectedLiveFrames = 0
    private var consecutiveBlackProbes = 0
    private var pendingConfirmFen: String? = null

    @Volatile
    private var overlayBaselineRefreshAtMs = 0L

    private val themeClearListener: () -> Unit = {
        val h = captureHandler
        if (h != null) {
            h.post {
                vision.clearThemeBank()
                LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
            }
        } else {
            vision.clearThemeBank()
            LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
        }
    }

    private val failsafeUnsuppressArrowsRunnable = Runnable {
        arrowsTemporarilySuppressed = false
        boardOverlayView?.setArrowsSuppressed(false)
        boardOverlayView?.nudgeCompositorFlush()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
    }

    private val failsafeRestoreRunnable = Runnable {
        restoreOverlaysAfterSync()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceAlive = true
        settingsStore = SettingsStore.get(this)
        lastAppliedSettings = settingsStore.settings
        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, SettingsStore.THEME_BANK_FILENAME))
        LiveStateRepository.addThemeClearListener(themeClearListener)
        displayManager = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        createOverlayWindows()
        if (!serviceAlive) {
            return
        }
        updateOverlayVisibilityForHostApp(LiveStateRepository.isMainActivityVisible)
        LiveStateRepository.onMainActivityVisibilityChanged = { inHostApp ->
            mainHandler.post {
                updateOverlayVisibilityForHostApp(inHostApp)
            }
            if (!inHostApp && mediaProjection != null && LiveStateRepository.current.hasProjection) {
                triggerCleanSync(180L)
            }
        }
        settingsStore.addListener(this)
        LiveStateRepository.update {
            it.copy(
                serviceRunning = true,
                isModalOccluded = false,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = "Đang chờ cấp quyền quay màn hình…"
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureHandler?.post { ensureDisplayMetricsMatch() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                if (mediaProjection == null || !LiveStateRepository.current.hasProjection) {
                    ProjectionRequestActivity.launch(this)
                } else {
                    triggerCleanSync(manualUserRequest = true)
                }
                return START_NOT_STICKY
            }
            ACTION_CLEAR_THEMES -> {
                SettingsStore.clearLearnedThemesOnDisk(this)
                return START_NOT_STICKY
            }
            ACTION_START_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (code == Activity.RESULT_OK && data != null) {
                    startAsForeground()
                    startScreenCapture(code, data)
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        val prev = lastAppliedSettings
        lastAppliedSettings = settings
        val needReanalysis = settings.requiresEngineReanalysis(prev)

        if (!needReanalysis && prev?.showOverlayArrows != settings.showOverlayArrows) {
            captureHandler?.post {
                currentArrowMask = GeometricArrowMask.buildMask(
                    DuckVisionEngine.BOARD_SIZE,
                    vision.orientation,
                    currentSuggestions,
                    settings.showOverlayArrows
                )
                overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
            }
        }

        mainHandler.post {
            val snap = LiveStateRepository.current
            boardOverlayView?.updateDisplay(
                suggestions = currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent
            )
            floatingHudView?.render(snap)
        }

        // Only re-run Stockfish on worker handler when engine parameters actually changed
        if (needReanalysis) {
            captureHandler?.post {
                if (serviceAlive &&
                    mediaProjection != null &&
                    hasValidBoardSync &&
                    !modalOccludedActive &&
                    !gameTracker.position.isGameOver()
                ) {
                    runEngineForCurrentPosition()
                }
            }
        }
    }

    private fun startAsForeground() {
        val channelId = "duckchess_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "duckchess Live", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, LiveMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("duckchess đang theo dõi trực tiếp")
            .setContentText("Bấm ↻ trên khung nổi để đồng bộ bàn cờ")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openApp)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notif)
        }
    }

    private fun createOverlayWindows() {
        if (!Settings.canDrawOverlays(this)) {
            serviceAlive = false
            stopSelf()
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        refreshScreenMetrics()

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val arrowView = BoardOverlayView(this).apply {
            setScreenMetrics(realScreenW, realScreenH)
            onViewportChanged = { vw, vh ->
                overlayViewportW = vw
                overlayViewportH = vh
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
        val aParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Fix Bug #9: Android 12–15 (API 31+) blocks 100% of pass-through touches under
            // TYPE_APPLICATION_OVERLAY windows unless window alpha <= maximumObscuringOpacityForTouch (0.8f)!
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maxOp = (getSystemService(Context.INPUT_SERVICE) as? InputManager)
                    ?.maximumObscuringOpacityForTouch ?: 0.8f
                alpha = (maxOp * 0.95f).coerceIn(0.35f, 0.78f)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(arrowView, aParams)
        boardOverlayView = arrowView
        arrowParams = aParams

        val hParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 140
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val hud = FloatingHudView(
            this,
            wm,
            hParams,
            settingsStore,
            object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    if (mediaProjection == null || !LiveStateRepository.current.hasProjection) {
                        ProjectionRequestActivity.launch(this@LiveAnalyzerService)
                    } else {
                        triggerCleanSync(manualUserRequest = true)
                    }
                }

                override fun onStopClicked() {
                    stopSelf()
                }

                override fun onOpenInAppWebClicked() {
                    InAppChessActivity.launch(this@LiveAnalyzerService, fromService = true)
                    mainHandler.postDelayed({ stopSelf() }, 150L)
                }
            }
        )
        wm.addView(hud, hParams)
        floatingHudView = hud
        hudParams = hParams
    }

    private fun queryPhysicalDisplayMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val disp = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (disp != null) {
            @Suppress("DEPRECATION")
            disp.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(dm)
        }
        // Cross-check orientation with fullscreen overlay window when BlueStacks rotates
        val vw = overlayViewportW
        val vh = overlayViewportH
        if (vw >= 360 && vh >= 360 && dm.widthPixels > 0 && dm.heightPixels > 0) {
            val dmLandscape = dm.widthPixels > dm.heightPixels
            val viewLandscape = vw > vh
            if (dmLandscape != viewLandscape) {
                val tmp = dm.widthPixels
                dm.widthPixels = dm.heightPixels
                dm.heightPixels = tmp
            }
        }
        return dm
    }

    private fun refreshScreenMetrics() {
        val dm = queryPhysicalDisplayMetrics()
        realScreenW = max(360, dm.widthPixels)
        realScreenH = max(360, dm.heightPixels)
        screenDpi = max(160, dm.densityDpi)
        boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
    }

    private fun startScreenCapture(resultCode: Int, resultData: Intent) {
        stopCaptureOnly()
        refreshScreenMetrics()
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        val proj = try {
            mgr.getMediaProjection(resultCode, resultData)
        } catch (_: SecurityException) {
            LiveStateRepository.update {
                it.copy(
                    hasProjection = false,
                    statusMessage = "Quyền quay màn hình đã hết hạn — bấm ↻ để cấp lại"
                )
            }
            mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
            null
        } ?: return
        mediaProjection = proj

        val thread = HandlerThread("duckchess-capture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        // Android 14+ (API 34+) REQUIRES registerCallback BEFORE createVirtualDisplay
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                try {
                    proj.unregisterCallback(this)
                } catch (_: Exception) {
                }
                if (projectionCallback === this) {
                    projectionCallback = null
                }
                try {
                    virtualDisplay?.release()
                } catch (_: Exception) {
                }
                virtualDisplay = null
                try {
                    imageReader?.close()
                } catch (_: Exception) {
                }
                imageReader = null
                if (mediaProjection === proj) {
                    mediaProjection = null
                }
                releaseLatestFrameBitmap()
                hasValidBoardSync = false
                modalOccludedActive = false
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                mainHandler.post {
                    restoreOverlaysAfterSync()
                    LiveStateRepository.update {
                        it.copy(
                            hasProjection = false,
                            isModalOccluded = false,
                            statusMessage = "Quyền quay màn hình đã dừng — bấm ↻ để cấp lại"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        }
        projectionCallback = cb
        proj.registerCallback(cb, handler)

        capW = min(720, max(480, realScreenW / 2))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)
        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = proj.createVirtualDisplay(
            "duckchess_live_display",
            capW,
            capH,
            max(160, (screenDpi * capW) / realScreenW),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        LiveStateRepository.update {
            it.copy(
                hasProjection = true,
                isModalOccluded = false,
                statusMessage = if (LiveStateRepository.isMainActivityVisible) {
                    "Đã bật theo dõi — hãy mở app cờ để bắt đầu"
                } else {
                    "Đang tìm bàn cờ & đồng bộ…"
                }
            )
        }
        if (!LiveStateRepository.isMainActivityVisible) {
            triggerCleanSync()
        }
        scheduleNextFrame(80L)
    }

    private fun updateOverlayVisibilityForHostApp(inHostApp: Boolean) {
        val vis = if (inHostApp) View.GONE else View.VISIBLE
        boardOverlayView?.visibility = vis
        floatingHudView?.visibility = vis
    }

    private fun requestCompositorNudge() {
        mainHandler.post {
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    private fun releaseLatestFrameBitmap() {
        val old = latestFrameBitmap
        latestFrameBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    private fun setHudTouchable(touchable: Boolean) {
        val wm = windowManager ?: return
        val hud = floatingHudView ?: return
        val hp = hudParams ?: return
        val desiredFlags = if (touchable) {
            hp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            hp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (hp.flags != desiredFlags) {
            hp.flags = desiredFlags
            if (hud.isAttachedToWindow) {
                try {
                    wm.updateViewLayout(hud, hp)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun triggerCleanSync(delayMs: Long = 160L, manualUserRequest: Boolean = false) {
        val now = System.currentTimeMillis()
        syncRequestedAtMs = now
        if (manualUserRequest) {
            pendingManualSync = true
        }
        hideOverlaysUntilMs = now + max(150L, delayMs)
        mainHandler.post {
            boardOverlayView?.alpha = 0f
            floatingHudView?.alpha = 0f
            setHudTouchable(false)
            boardOverlayView?.nudgeCompositorFlush()
            floatingHudView?.invalidate()
            val t = System.currentTimeMillis()
            syncRequestedAtMs = t
            hideOverlaysUntilMs = t + max(140L, delayMs)
            if (manualUserRequest) {
                pendingManualSync = true
            }
            pendingSync = true
            mainHandler.removeCallbacks(failsafeRestoreRunnable)
            mainHandler.postDelayed(failsafeRestoreRunnable, 1100L)
        }
    }

    private fun restoreOverlaysAfterSync() {
        mainHandler.removeCallbacks(failsafeRestoreRunnable)
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        arrowsTemporarilySuppressed = false
        boardOverlayView?.setArrowsSuppressed(false)
        boardOverlayView?.alpha = 1f
        floatingHudView?.alpha = 1f
        setHudTouchable(true)
        boardOverlayView?.nudgeCompositorFlush()
    }

    private fun scheduleNextFrame(delayMs: Long) {
        if (!serviceAlive) return
        captureHandler?.postDelayed(::processFrame, delayMs)
    }

    private fun processFrame() {
        if (!serviceAlive) return
        var nextDelay = 55L
        var img: Image? = null
        try {
            if (LiveStateRepository.isMainActivityVisible) {
                // Pause screen scanning while user is inside duckchess main UI
                nextDelay = 220L
                return
            }
            if (ensureDisplayMetricsMatch()) {
                nextDelay = 120L
                return
            }
            if (System.currentTimeMillis() < hideOverlaysUntilMs) {
                // Wait for compositor to hide overlays cleanly before capturing sync/clean frame
                nextDelay = 40L
                return
            }
            val reader = imageReader ?: return
            val now = System.currentTimeMillis()
            img = reader.acquireLatestImage()
            var gotFreshImage = false
            if (img != null) {
                val decoded = imageToBitmap(img)
                img.close()
                img = null
                if (decoded != null) {
                    val oldBmp = latestFrameBitmap
                    latestFrameBitmap = decoded
                    latestFrameTimestampMs = now
                    if (oldBmp != null && oldBmp !== decoded && !oldBmp.isRecycled) {
                        oldBmp.recycle()
                    }
                    gotFreshImage = true
                }
            }

            val bmp = latestFrameBitmap
            if (bmp == null || bmp.isRecycled) {
                requestCompositorNudge()
                nextDelay = 50L
                return
            }

            if (pendingSync) {
                // Ensure we have a post-hide frame if overlays were just hidden; nudge once if needed
                if (!gotFreshImage && latestFrameTimestampMs < syncRequestedAtMs && (now - syncRequestedAtMs) < 280L) {
                    requestCompositorNudge()
                    nextDelay = 45L
                    return
                }
                val isManual = pendingManualSync
                pendingSync = false
                pendingManualSync = false
                handleSyncFrame(bmp, isManualUserSync = isManual)
                staticSinceMs = now
                nextDelay = if (modalOccludedActive) 750L else if (!hasValidBoardSync) 380L else 60L
            } else if (!hasValidBoardSync) {
                val curFullThumb = extractFullFrameThumb48(bmp)
                val prevFailed = lastFailedProbeThumb
                val staticFailedUnchanged = prevFailed != null &&
                    curFullThumb != null &&
                    maxSquareDiff48(prevFailed, curFullThumb) <= 2.5f
                if (staticFailedUnchanged) {
                    if (!gotFreshImage && (now - lastAutoProbeMs) >= 1400L) {
                        lastAutoProbeMs = now
                        requestCompositorNudge()
                    }
                    nextDelay = 380L
                } else if (now - lastAutoProbeMs >= 700L) {
                    lastAutoProbeMs = now
                    requestCompositorNudge()
                    if (isFrameBlackedOut(bmp)) {
                        recordBlackFrameObservation(isBlack = true)
                        lastFailedProbeThumb = curFullThumb
                        nextDelay = 380L
                    } else {
                        recordBlackFrameObservation(isBlack = false)
                        val pixels = getFramePixels(bmp)
                        val probe = BoardDetector.locateBoard(pixels, bmp.width, bmp.height)
                        if (probe != null && probe.size >= 80) {
                            val probeNorm = NormalizedRect(
                                probe.left.toFloat() / bmp.width,
                                probe.top.toFloat() / bmp.height,
                                (probe.left + probe.size).toFloat() / bmp.width,
                                (probe.top + probe.size).toFloat() / bmp.height
                            )
                            val curThumb = extractBoardThumb48(bmp, probeNorm)
                            val prevEval = lastEvaluatedThumb
                            val moved = curThumb == null || prevEval == null || maxSquareDiff48(prevEval, curThumb) > 2.5f
                            if (detectedNormRect == null || moved) {
                                lastFailedProbeThumb = null
                                cachedDetectedRegion = probe
                                triggerCleanSync(150L)
                                nextDelay = 80L
                            } else {
                                lastFailedProbeThumb = curFullThumb
                                nextDelay = 380L
                            }
                        } else {
                            lastFailedProbeThumb = curFullThumb
                            nextDelay = 380L
                        }
                    }
                } else {
                    nextDelay = 160L
                }
            } else if (modalOccludedActive) {
                val curThumb = extractBoardThumb48(bmp)
                if (curThumb != null) {
                    val prevEval = lastEvaluatedThumb
                    val diff = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
                    if (diff > 2.4f) {
                        val pixels = getFramePixels(bmp)
                        val reg = currentRegionForFrame(bmp.width, bmp.height)
                        if (reg != null && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, reg)) {
                            lastEvaluatedThumb = curThumb
                        } else {
                            modalOccludedActive = false
                            LiveStateRepository.update { it.copy(isModalOccluded = false) }
                            triggerCleanSync(130L)
                            nextDelay = 60L
                            return
                        }
                    }
                }
                if (!gotFreshImage) requestCompositorNudge()
                nextDelay = 750L
            } else {
                val curThumb = extractBoardThumb48(bmp)
                if (curThumb != null) {
                    val frameMotion: Float
                    if (gotFreshImage) {
                        val prevFrame = prevFrameThumb
                        frameMotion = if (prevFrame != null) maxSquareDiff48(prevFrame, curThumb) else 0f
                        prevFrameThumb = curThumb
                    } else {
                        // acquireLatestImage() returned null => SurfaceFlinger confirms 0 pixels changed!
                        frameMotion = 0f
                        prevFrameThumb = curThumb
                    }

                    val refreshBaselineAt = overlayBaselineRefreshAtMs
                    if (refreshBaselineAt > 0L) {
                        if (now < refreshBaselineAt || frameMotion > 4.2f) {
                            if (!gotFreshImage) requestCompositorNudge()
                            nextDelay = 45L
                        } else {
                            // Lock baseline thumbnail WITH our suggestion arrows drawn so arrows stay rock-solid!
                            lastEvaluatedThumb = curThumb
                            overlayBaselineRefreshAtMs = 0L
                            arrowSuppressedOnceForCurrentMove = false
                            rejectedWithArrowsCount = 0
                        }
                    } else if (frameMotion > 4.2f) {
                        // Piece or UI animation is actively moving; retain latestFrameBitmap and
                        // re-check in 45ms so even if the screen goes completely static next, we process it immediately!
                        staticSinceMs = now
                        nextDelay = 45L
                    } else {
                        // Board is 100% stationary!
                        val prevEval = lastEvaluatedThumb
                        val deltaFromEvaluated = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
                        val isGameOver = gameTracker.position.isGameOver()
                        val heartbeatDue = currentSuggestions.isEmpty() && !isGameOver && (now - lastHeartbeatMs) >= 600L

                        if (deltaFromEvaluated > 2.4f || needsFollowUpCheck || heartbeatDue) {
                            if (deltaFromEvaluated > 6.0f && !arrowsTemporarilySuppressed) {
                                arrowSuppressedOnceForCurrentMove = false
                            }
                            handleLiveFrame(bmp, curThumb, now)
                            nextDelay = when {
                                modalOccludedActive -> 750L
                                needsFollowUpCheck -> 45L
                                gameTracker.position.isGameOver() -> 380L
                                else -> 60L
                            }
                        } else if (isGameOver) {
                            if (!gotFreshImage && (now - lastAutoProbeMs) >= 1100L) {
                                lastAutoProbeMs = now
                                requestCompositorNudge()
                            }
                            nextDelay = 380L
                        } else if (now - staticSinceMs > 2000L) {
                            nextDelay = 100L
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                img?.close()
            } catch (_: Exception) {
            }
            scheduleNextFrame(nextDelay)
        }
    }

    private fun ensureDisplayMetricsMatch(): Boolean {
        val dm = queryPhysicalDisplayMetrics()
        val curW = max(360, dm.widthPixels)
        val curH = max(360, dm.heightPixels)
        if (curW == realScreenW && curH == realScreenH) return false

        val orientationFlipped = (curW > curH) != (realScreenW > realScreenH)
        realScreenW = curW
        realScreenH = curH
        screenDpi = max(160, dm.densityDpi)
        capW = min(720, max(480, realScreenW / 2))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)

        releaseLatestFrameBitmap()
        if (orientationFlipped) {
            detectedNormRect = null
            cachedDetectedRegion = null
            hasValidBoardSync = false
            modalOccludedActive = false
            resetLiveTrackingCache(clearEvaluatedThumb = true)
        }

        val oldReader = imageReader
        if (virtualDisplay != null) {
            val newReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            imageReader = newReader
            virtualDisplay?.resize(capW, capH, max(160, (screenDpi * capW) / realScreenW))
            virtualDisplay?.setSurface(newReader.surface)
            oldReader?.close()
        }

        mainHandler.post {
            boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
            if (orientationFlipped) {
                boardOverlayView?.setBoardNormRect(null)
            }
        }
        triggerCleanSync(220L)
        return true
    }

    private fun resetLiveTrackingCache(clearEvaluatedThumb: Boolean = true) {
        prevFrameThumb = null
        if (clearEvaluatedThumb) {
            lastEvaluatedThumb = null
        }
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        needsFollowUpCheck = false
        arrowsTemporarilySuppressed = false
        arrowSuppressedOnceForCurrentMove = false
        rejectedWithArrowsCount = 0
        consecutiveRejectedLiveFrames = 0
        overlayBaselineRefreshAtMs = 0L
        pendingConfirmFen = null
        mainHandler.post {
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            boardOverlayView?.setArrowsSuppressed(false)
        }
    }

    private fun getFramePixels(bmp: Bitmap): IntArray {
        val needed = bmp.width * bmp.height
        var buf = framePixelsBuffer
        if (buf.size < needed) {
            buf = IntArray(needed)
            framePixelsBuffer = buf
        }
        bmp.getPixels(buf, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return buf
    }

    private fun currentRegionForFrame(w: Int, h: Int): BoardDetector.DetectedRegion? {
        val norm = detectedNormRect ?: return null
        val left = (norm.left * w).roundToInt().coerceIn(0, max(0, w - 1))
        val top = (norm.top * h).roundToInt().coerceIn(0, max(0, h - 1))
        val size = min((norm.width() * w).roundToInt(), (norm.height() * h).roundToInt()).coerceAtLeast(1)
        val cached = cachedDetectedRegion
        if (cached != null &&
            abs(cached.left - left) <= 2 &&
            abs(cached.top - top) <= 2 &&
            abs(cached.size - size) <= 2
        ) {
            return cached
        }
        return BoardDetector.DetectedRegion(left, top, size, 1f).also { cachedDetectedRegion = it }
    }

    private fun enterModalOccludedState(curThumb: IntArray?) {
        modalOccludedActive = true
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        currentArrowMask = null
        pendingConfirmFen = null
        needsFollowUpCheck = false
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        rejectedWithArrowsCount = 0
        consecutiveRejectedLiveFrames = 0
        overlayBaselineRefreshAtMs = 0L
        if (curThumb != null) {
            lastEvaluatedThumb = curThumb
        }
        mainHandler.post {
            restoreSuppressedArrowsIfUnchanged()
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(
                    isModalOccluded = true,
                    analysis = it.analysis?.copy(suggestions = emptyList()),
                    statusMessage = "Ván cờ kết thúc / bị che — đang chờ ván mới…"
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun suppressOverlayArrowsForCleanRead() {
        if (arrowsTemporarilySuppressed) return
        arrowsTemporarilySuppressed = true
        hideOverlaysUntilMs = System.currentTimeMillis() + 80L
        mainHandler.post {
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            boardOverlayView?.setArrowsSuppressed(true)
            boardOverlayView?.nudgeCompositorFlush()
            mainHandler.postDelayed(failsafeUnsuppressArrowsRunnable, 650L)
        }
    }

    private fun restoreSuppressedArrowsIfUnchanged() {
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        if (!arrowsTemporarilySuppressed) {
            mainHandler.post { boardOverlayView?.setArrowsSuppressed(false) }
            return
        }
        arrowsTemporarilySuppressed = false
        mainHandler.post {
            boardOverlayView?.setArrowsSuppressed(false)
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    /**
     * Detects when an external app (e.g. native Chess.com Android APK) enforces FLAG_SECURE
     * or Android 14 single-app projection goes blank, causing SurfaceFlinger to deliver
     * an all-black (#000000) VirtualDisplay frame outside our own FloatingHudView region.
     */
    /**
     * Temporarily disabled per user direction ("tắt tạm thời rồi nghiên cứu sau") to eliminate
     * false-positive black-screen / modal-occlusion pauses during Bot & Dark-Mode games.
     */
    private val enableBlackFrameDetector = false
    private val enableModalOcclusionPause = false

    private fun isFrameBlackedOut(bmp: Bitmap): Boolean {
        if (!enableBlackFrameDetector) return false
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 64 || bh < 64) return false

        val hud = floatingHudView
        val hp = hudParams
        var hudL = -1
        var hudT = -1
        var hudR = -1
        var hudB = -1
        if (hud != null && hp != null && hud.visibility == View.VISIBLE && hud.alpha > 0.05f &&
            realScreenW > 0 && realScreenH > 0
        ) {
            val hw = if (hud.width > 0) hud.width else 480
            val hh = if (hud.height > 0) hud.height else 160
            hudL = ((hp.x - 16).toFloat() / realScreenW * bw).toInt()
            hudT = ((hp.y - 16).toFloat() / realScreenH * bh).toInt()
            hudR = ((hp.x + hw + 16).toFloat() / realScreenW * bw).toInt()
            hudB = ((hp.y + hh + 16).toFloat() / realScreenH * bh).toInt()
        }

        var validSamples = 0
        var blackSamples = 0
        val cols = 10
        val rows = 14
        for (ry in 0 until rows) {
            val py = ((0.10f + 0.80f * (ry / (rows - 1f))) * bh).toInt().coerceIn(0, bh - 1)
            for (cx in 0 until cols) {
                val px = ((0.08f + 0.84f * (cx / (cols - 1f))) * bw).toInt().coerceIn(0, bw - 1)
                if (px in hudL..hudR && py in hudT..hudB) continue
                validSamples++
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r <= 8 && g <= 8 && b <= 8) {
                    blackSamples++
                }
            }
        }
        return validSamples >= 35 && blackSamples >= (validSamples * 0.96f).toInt()
    }

    private fun recordBlackFrameObservation(isBlack: Boolean) {
        if (isBlack) {
            consecutiveBlackProbes++
            if (consecutiveBlackProbes >= 2 && !LiveStateRepository.current.isProtectedBlackFrame) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = true,
                            statusMessage = "App cờ chặn quay màn hình — bấm 🌐 Mở Web Cờ"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        } else {
            val wasProtected = LiveStateRepository.current.isProtectedBlackFrame
            consecutiveBlackProbes = 0
            if (wasProtected) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = false,
                            statusMessage = if (hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ — hãy mở ván cờ…"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        }
    }

    private fun handleSyncFrame(bmp: Bitmap, isManualUserSync: Boolean = false) {
        try {
            val prevBoardFen = gameTracker.position.boardFen()
            val prevWhiteToMove = gameTracker.position.whiteToMove
            val wasSynced = hasValidBoardSync

            // Do NOT clear lastEvaluatedThumb before sync succeeds!
            resetLiveTrackingCache(clearEvaluatedThumb = false)
            val frameBlack = isFrameBlackedOut(bmp)
            recordBlackFrameObservation(frameBlack)
            val pixels = if (frameBlack) null else getFramePixels(bmp)
            val detected = if (pixels != null) BoardDetector.locateBoard(pixels, bmp.width, bmp.height) else null
            if (detected == null || detected.size < 80 || pixels == null) {
                hasValidBoardSync = false
                modalOccludedActive = false
                detectedNormRect = null
                cachedDetectedRegion = null
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                currentSuggestions = emptyList()
                currentArrowMask = null
                lastFailedProbeThumb = extractFullFrameThumb48(bmp)
                val blocked = frameBlack || LiveStateRepository.current.isProtectedBlackFrame
                mainHandler.post {
                    restoreOverlaysAfterSync()
                    boardOverlayView?.setBoardNormRect(null)
                    boardOverlayView?.updateDisplay(
                        suggestions = emptyList(),
                        evaluation = null,
                        orientation = vision.orientation,
                        showArrows = settingsStore.settings.showOverlayArrows,
                        showEvalBar = false,
                        arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                    )
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = null,
                            isModalOccluded = false,
                            isProtectedBlackFrame = blocked,
                            analysis = null,
                            statusMessage = if (blocked) {
                                "App cờ chặn quay màn hình — bấm 🌐 Mở Web Cờ"
                            } else {
                                "Đang tự tìm bàn cờ — hãy mở ván cờ…"
                            }
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
                return
            }

            lastFailedProbeThumb = null
            cachedDetectedRegion = detected
            val norm = NormalizedRect(
                detected.left.toFloat() / bmp.width,
                detected.top.toFloat() / bmp.height,
                (detected.left + detected.size).toFloat() / bmp.width,
                (detected.top + detected.size).toFloat() / bmp.height
            )
            detectedNormRect = norm

            if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, detected)) {
                hasValidBoardSync = true
                mainHandler.post { boardOverlayView?.setBoardNormRect(norm) }
                enterModalOccludedState(extractBoardThumb48(bmp, norm))
                return
            }
            modalOccludedActive = false

            val canonical = vision.cropAndCanonicalize(
                pixels,
                bmp.width,
                bmp.height,
                detected.left,
                detected.top,
                detected.size
            )
            val opening = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)

            if (opening != null) {
                val pos = ChessPosition.fromFen(opening.fen) ?: ChessPosition.start()
                vision.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = null)
                gameTracker.reset(pos, opening.movesUci.lastOrNull())
                hasValidBoardSync = true
                lastEvaluatedThumb = extractBoardThumb48(bmp, norm)
                val statusMsg = if (opening.movesUci.isEmpty()) {
                    "Đã đồng bộ bàn đầu · Tự học bộ cờ"
                } else {
                    "Đã đồng bộ (${opening.movesUci.size} nước đầu) · Tự học bộ cờ"
                }
                publishPositionUpdate(norm, statusMsg)
                runEngineForCurrentPosition()
                return
            }

            // Mid-game 100% auto sync: preserve current Black/White side when auto-resyncing mid-game
            val preferredOri = if (wasSynced && !isManualUserSync) vision.orientation else null
            var rec = vision.recognizeBestOrientation(canonical, null, preferredOri)
            val reconciled = gameTracker.reconcilePiecePlacement(
                observedBoardFen = rec.boardFen,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                observedWhiteMask = rec.whiteBitboard,
                observedBlackMask = rec.blackBitboard,
                maxSquareMismatches = 1,
                maxPlies = 4,
                allowFuzzyOrMultiPlyCommit = true
            )

            val needFullResync = if (isManualUserSync) {
                // On an explicit user tap of ↻, NEVER skip resync when UNCHANGED (fixes stuck "Chờ đối thủ"!)
                reconciled.outcome != GameStateTracker.Outcome.ADVANCED
            } else {
                if (reconciled.outcome == GameStateTracker.Outcome.UNCHANGED) {
                    gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
                    false
                } else {
                    reconciled.outcome != GameStateTracker.Outcome.ADVANCED
                }
            }

            if (!needFullResync) {
                gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
            } else {
                var obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                var geoHl = if (obsPos != null) inferGeometricHighlightMove(obsPos, rec.highlightedPair) else null
                var inferredTurn = resolveSyncTurn(
                    boardFen = rec.boardFen,
                    hl = rec.highlightedPair,
                    isManualUserSync = isManualUserSync,
                    prevBoardFen = prevBoardFen,
                    prevWhiteToMove = prevWhiteToMove,
                    wasSynced = wasSynced
                )
                var synced = gameTracker.resyncPiecePlacement(
                    rec.boardFen,
                    inferredTurn,
                    geoHl?.first,
                    geoHl == null
                )

                // Automatic opposite-orientation fallback for sparse endgames
                if (!synced) {
                    val altOri = if (vision.orientation == "white") "black" else "white"
                    vision.orientation = altOri
                    rec = vision.recognize(canonical, arrowMask = null)
                    obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                    geoHl = if (obsPos != null) inferGeometricHighlightMove(obsPos, rec.highlightedPair) else null
                    inferredTurn = resolveSyncTurn(
                        boardFen = rec.boardFen,
                        hl = rec.highlightedPair,
                        isManualUserSync = isManualUserSync,
                        prevBoardFen = prevBoardFen,
                        prevWhiteToMove = prevWhiteToMove,
                        wasSynced = wasSynced
                    )
                    synced = gameTracker.resyncPiecePlacement(
                        rec.boardFen,
                        inferredTurn,
                        geoHl?.first,
                        geoHl == null
                    )
                }

                if (!synced) {
                    hasValidBoardSync = false
                    engineReqGen.incrementAndGet()
                    stockfish.stopCurrentSearch()
                    currentSuggestions = emptyList()
                    currentArrowMask = null
                    lastFailedProbeThumb = extractFullFrameThumb48(bmp)
                    mainHandler.post {
                        restoreOverlaysAfterSync()
                        boardOverlayView?.setBoardNormRect(norm)
                        boardOverlayView?.updateDisplay(
                            suggestions = emptyList(),
                            evaluation = null,
                            orientation = vision.orientation,
                            showArrows = settingsStore.settings.showOverlayArrows,
                            showEvalBar = false,
                            arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                        )
                        LiveStateRepository.update {
                            it.copy(
                                boardNormRect = norm,
                                isModalOccluded = false,
                                analysis = null,
                                learnedThemeCount = vision.learnedThemeCount,
                                statusMessage = "Chưa rõ thế cờ — hãy mở bàn cờ rõ nét và bấm ↻"
                            )
                        }
                        floatingHudView?.render(LiveStateRepository.current)
                    }
                    return
                }
            }
            hasValidBoardSync = true
            lastEvaluatedThumb = extractBoardThumb48(bmp, norm)
            val syncLabel = if (isManualUserSync) {
                "Đã đồng bộ lại (${if (gameTracker.position.whiteToMove) "Lượt Trắng" else "Lượt Đen"})"
            } else {
                "Đã tự đồng bộ giữa ván"
            }
            publishPositionUpdate(norm, syncLabel)
            runEngineForCurrentPosition()
        } finally {
            mainHandler.post { restoreOverlaysAfterSync() }
        }
    }

    private fun handleLiveFrame(bmp: Bitmap, curThumb: IntArray, nowMs: Long) {
        lastHeartbeatMs = nowMs
        val norm = detectedNormRect ?: return
        val region = currentRegionForFrame(bmp.width, bmp.height) ?: return
        if (region.size < 64) return

        val pixels = getFramePixels(bmp)
        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, region)) {
            enterModalOccludedState(curThumb)
            return
        }

        liveFrameVerifyCounter++
        if (liveFrameVerifyCounter % 8 == 0) {
            if (!BoardDetector.verifyCachedRegion(pixels, bmp.width, bmp.height, region)) {
                cachedDetectedRegion = null
                triggerCleanSync(130L)
                return
            }
        }

        val canonical = vision.cropAndCanonicalize(
            pixels,
            bmp.width,
            bmp.height,
            region.left,
            region.top,
            region.size
        )
        val activeMask = if (arrowsTemporarilySuppressed) null else currentArrowMask
        val rec = vision.recognize(canonical, activeMask)

        // Instant detection of New Game / Board Reset (32 pieces restored after captures)
        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if (obsCount == 32 && curCount <= 29) {
            triggerCleanSync(130L)
            return
        }

        val secondConfirmReady = (pendingConfirmFen != null && pendingConfirmFen == rec.boardFen)
        var res = gameTracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxSquareMismatches = 1,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = secondConfirmReady
        )

        if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
            premoveQueuedSinceMs = 0L
            if (holdingPieceSinceMs == 0L) {
                holdingPieceSinceMs = nowMs
            }
            if (nowMs - holdingPieceSinceMs <= 850L) {
                // NEVER set lastEvaluatedThumb = curThumb on HOLDING_PIECE!
                pendingConfirmFen = null
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                needsFollowUpCheck = true
                if (arrowsTemporarilySuppressed) {
                    restoreSuppressedArrowsIfUnchanged()
                }
                return
            } else {
                // Persistent > 850ms HOLDING_PIECE (e.g. post-capture misread 26...Qxd5): escalate!
                res = GameStateTracker.ReconciliationResult(
                    GameStateTracker.Outcome.REJECTED,
                    gameTracker.position,
                    detail = "Quá thời gian giữ quân (>850ms)"
                )
            }
        } else {
            holdingPieceSinceMs = 0L
        }

        if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
            if (premoveQueuedSinceMs == 0L) {
                premoveQueuedSinceMs = nowMs
            }
            pendingConfirmFen = null
            rejectedWithArrowsCount = 0
            consecutiveRejectedLiveFrames = 0
            if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed && !arrowSuppressedOnceForCurrentMove) {
                arrowSuppressedOnceForCurrentMove = true
                needsFollowUpCheck = true
                suppressOverlayArrowsForCleanRead()
                return
            }
            if (arrowsTemporarilySuppressed) {
                restoreSuppressedArrowsIfUnchanged()
                overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
            }
            if (nowMs - premoveQueuedSinceMs < 350L) {
                needsFollowUpCheck = true
            } else {
                needsFollowUpCheck = false
                lastEvaluatedThumb = curThumb
            }
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Đã đặt Premove · Chờ đối thủ đi")
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            return
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec.occupiedBitboard != 0L) {
            val occRes = gameTracker.reconcileOccupancyAndColors(
                whiteMask = rec.whiteBitboard,
                blackMask = rec.blackBitboard,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                maxPlies = 4,
                maxMismatches = 1,
                allowFuzzyOrMultiPlyCommit = secondConfirmReady
            )
            if (occRes.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
                if (holdingPieceSinceMs == 0L) {
                    holdingPieceSinceMs = nowMs
                }
                if (nowMs - holdingPieceSinceMs <= 850L) {
                    pendingConfirmFen = null
                    rejectedWithArrowsCount = 0
                    consecutiveRejectedLiveFrames = 0
                    needsFollowUpCheck = true
                    if (arrowsTemporarilySuppressed) {
                        restoreSuppressedArrowsIfUnchanged()
                    }
                    return
                }
            } else if (occRes.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                if (premoveQueuedSinceMs == 0L) {
                    premoveQueuedSinceMs = nowMs
                }
                pendingConfirmFen = null
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                if (arrowsTemporarilySuppressed) {
                    restoreSuppressedArrowsIfUnchanged()
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                }
                if (nowMs - premoveQueuedSinceMs < 350L) {
                    needsFollowUpCheck = true
                } else {
                    needsFollowUpCheck = false
                    lastEvaluatedThumb = curThumb
                }
                return
            } else {
                res = occRes
            }
        }
        premoveQueuedSinceMs = 0L

        // Fast auto-switch when starting a new game or flipping colors early (even 32->32 pieces!)
        if (res.outcome == GameStateTracker.Outcome.REJECTED && obsCount >= 28) {
            val possibleNewGame = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = activeMask)
            if (possibleNewGame != null &&
                (possibleNewGame.orientation != vision.orientation || possibleNewGame.boardFen != gameTracker.position.boardFen())
            ) {
                val newPos = ChessPosition.fromFen(possibleNewGame.fen)
                if (newPos != null) {
                    vision.calibrate(canonical, newPos.boardFen(), possibleNewGame.orientation, arrowMask = activeMask)
                    gameTracker.reset(newPos, possibleNewGame.movesUci.lastOrNull())
                    pendingConfirmFen = null
                    holdingPieceSinceMs = 0L
                    premoveQueuedSinceMs = 0L
                    needsFollowUpCheck = false
                    arrowsTemporarilySuppressed = false
                    arrowSuppressedOnceForCurrentMove = false
                    rejectedWithArrowsCount = 0
                    consecutiveRejectedLiveFrames = 0
                    lastEvaluatedThumb = curThumb
                    staticSinceMs = nowMs
                    publishPositionUpdate(norm, "Tự nhận ván mới (${if (possibleNewGame.orientation == "white") "Quân Trắng" else "Quân Đen"})")
                    runEngineForCurrentPosition()
                    return
                }
            }
        }

        when {
            res.needsSecondConfirmation -> {
                pendingConfirmFen = rec.boardFen
                needsFollowUpCheck = true
                requestCompositorNudge()
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                recordBlackFrameObservation(false)
                lastEvaluatedThumb = curThumb
                if (arrowsTemporarilySuppressed) {
                    restoreSuppressedArrowsIfUnchanged()
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                }
                // Auto-fix stale turn if 2-square or unambiguous single highlight proves otherwise
                if (gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)) {
                    publishPositionUpdate(norm, "Đã tự chuẩn hoá lượt đi")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                arrowsTemporarilySuppressed = false
                arrowSuppressedOnceForCurrentMove = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                recordBlackFrameObservation(false)
                lastEvaluatedThumb = curThumb
                staticSinceMs = nowMs
                publishPositionUpdate(norm, "Đã nhận ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                // REJECTED or AMBIGUOUS
                pendingConfirmFen = null
                needsFollowUpCheck = true
                consecutiveRejectedLiveFrames++
                requestCompositorNudge()

                if (isFrameBlackedOut(bmp)) {
                    recordBlackFrameObservation(true)
                    hasValidBoardSync = false
                    detectedNormRect = null
                    cachedDetectedRegion = null
                    currentSuggestions = emptyList()
                    currentArrowMask = null
                    mainHandler.post {
                        boardOverlayView?.setBoardNormRect(null)
                    }
                    return
                }

                if (!BoardDetector.verifyCachedRegion(pixels, bmp.width, bmp.height, region)) {
                    if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, region)) {
                        enterModalOccludedState(curThumb)
                    } else {
                        cachedDetectedRegion = null
                        triggerCleanSync(130L)
                    }
                    return
                }

                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed && !arrowSuppressedOnceForCurrentMove) {
                    rejectedWithArrowsCount++
                    if (rejectedWithArrowsCount >= 2) {
                        arrowSuppressedOnceForCurrentMove = true
                        rejectedWithArrowsCount = 0
                        suppressOverlayArrowsForCleanRead()
                    }
                } else if (gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs)) {
                    consecutiveRejectedLiveFrames = 0
                    triggerCleanSync(130L)
                }
            }
        }
    }

    private fun inferGeometricHighlightMove(pos: ChessPosition, hl: Pair<Int, Int>?): Pair<String, Boolean>? {
        if (hl == null) return null
        val p1 = pos.pieceAt(hl.first)
        val p2 = pos.pieceAt(hl.second)
        // A valid completed move highlight must have 1 empty origin square and 1 occupied destination square
        if ((p1 == '.') == (p2 == '.')) return null
        val src = if (p1 == '.') hl.first else hl.second
        val dst = if (p1 == '.') hl.second else hl.first
        val movedPiece = pos.pieceAt(dst)
        if (!ChessPosition.matchesMoveGeometry(movedPiece, src, dst)) return null
        val uci = "${ChessPosition.squareName(src)}${ChessPosition.squareName(dst)}"
        val nextWhiteToMove = !movedPiece.isUpperCase()
        return uci to nextWhiteToMove
    }

    private fun resolveSyncTurn(
        boardFen: String,
        hl: Pair<Int, Int>?,
        isManualUserSync: Boolean,
        prevBoardFen: String,
        prevWhiteToMove: Boolean,
        wasSynced: Boolean
    ): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return true
        // 1. If either King is currently in check, the checked side MUST be the side to move!
        if (pos.isInCheck(true)) return true
        if (pos.isInCheck(false)) return false

        val playerIsWhite = vision.orientation == "white"
        val geoHl = inferGeometricHighlightMove(pos, hl)
        if (geoHl != null) {
            val hlNextTurn = geoHl.second
            // If user explicitly pressed ↻ while already stuck on "Chờ đối thủ" on the exact same board,
            // allow manual ↻ to act as a debug/recovery override to the player's turn!
            if (isManualUserSync && wasSynced && boardFen == prevBoardFen &&
                prevWhiteToMove == hlNextTurn && prevWhiteToMove != playerIsWhite
            ) {
                return playerIsWhite
            }
            return hlNextTurn
        }

        // 2. Single-square highlight (e.g. CHECKMATE! capture 15...c5xb4) or no highlight:
        // Default to player's turn so syncing mid-game immediately analyzes & draws arrows for the player!
        return playerIsWhite
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        modalOccludedActive = false
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        currentSuggestions = emptyList()
        currentArrowMask = null

        mainHandler.post {
            boardOverlayView?.setBoardNormRect(norm)
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            floatingHudView?.avoidBoardOverlap(norm, realScreenH)
            LiveStateRepository.update {
                it.copy(
                    isModalOccluded = false,
                    fen = pos.toFen(),
                    boardFen = pos.boardFen(),
                    orientation = vision.orientation,
                    whiteToMove = pos.whiteToMove,
                    fullmoveNumber = pos.fullmoveNumber,
                    lastMoveUci = gameTracker.lastMoveUci,
                    checkSquare = checkSq,
                    statusMessage = statusMsg,
                    learnedThemeCount = vision.learnedThemeCount,
                    boardNormRect = norm
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private data class SmartPremove(
        val uci: String,
        val san: String,
        val reason: String
    )

    private fun runEngineForCurrentPosition() {
        val pos = gameTracker.position
        val expectedFen = pos.toFen()
        val cfg = settingsStore.settings

        if (pos.isGameOver()) {
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            val termEval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            val snap = AnalysisSnapshot(
                fen = expectedFen,
                bestMove = null,
                bestSan = null,
                evaluation = termEval,
                depth = 0,
                suggestions = emptyList()
            )
            currentSuggestions = emptyList()
            currentArrowMask = null
            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                boardOverlayView?.updateDisplay(
                    suggestions = emptyList(),
                    evaluation = termEval,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    it.copy(
                        analysis = snap,
                        statusMessage = if (pos.isCheckmate()) {
                            "Chiếu hết · Đang chờ ván mới…"
                        } else {
                            "Hoà cờ · Đang chờ ván mới…"
                        }
                    )
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            return
        }

        val myGen = engineReqGen.incrementAndGet()
        val playerIsWhite = vision.orientation == "white"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        val multipv = if (isPlayerTurn) cfg.moveCount else 1

        stockfish.analyzeAsync(pos, movetime, multipv, cfg.elo) { rawSnap ->
            if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                return@analyzeAsync
            }

            val finalSnap: AnalysisSnapshot = if (isPlayerTurn) {
                val withOpening = if (openingKey.isNotEmpty()) {
                    OpeningBook.applyOpeningPreference(pos, rawSnap.suggestions, openingKey)
                } else {
                    rawSnap.suggestions
                }
                val clipped = withOpening.take(cfg.moveCount)
                rawSnap.copy(
                    bestMove = clipped.firstOrNull()?.move ?: rawSnap.bestMove,
                    bestSan = clipped.firstOrNull()?.san ?: rawSnap.bestSan,
                    suggestions = clipped
                )
            } else {
                // Opponent's turn: keep EvalBar live + check for smart Premove!
                val premove = computeSmartPremove(pos, cfg.elo, myGen, expectedFen)
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@analyzeAsync
                }
                val premoveList = if (premove != null) {
                    listOf(
                        MoveSuggestion(
                            move = premove.uci,
                            san = premove.san,
                            category = MoveCategory.PREMOVE,
                            reason = premove.reason
                        )
                    )
                } else emptyList()
                rawSnap.copy(
                    bestMove = premove?.uci ?: "Chờ đối thủ",
                    bestSan = premove?.san ?: "Chờ đối thủ",
                    suggestions = premoveList,
                    isPremove = premove != null
                )
            }

            currentSuggestions = finalSnap.suggestions
            currentArrowMask = GeometricArrowMask.buildMask(
                DuckVisionEngine.BOARD_SIZE,
                vision.orientation,
                finalSnap.suggestions,
                cfg.showOverlayArrows
            )

            mainHandler.post {
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@post
                }
                boardOverlayView?.updateDisplay(
                    suggestions = finalSnap.suggestions,
                    evaluation = finalSnap.evaluation,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                if (finalSnap.suggestions.isNotEmpty() && cfg.showOverlayArrows) {
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                }
                LiveStateRepository.update {
                    val topSuggestion = finalSnap.suggestions.firstOrNull()
                    val topReason = topSuggestion?.reason.orEmpty()
                    val promoVi = topSuggestion?.promotionVietnameseLabel()
                    val baseMoveTxt = finalSnap.bestSan ?: finalSnap.bestMove ?: "-"
                    val moveTxt = if (promoVi != null) "$baseMoveTxt ($promoVi)" else baseMoveTxt
                    it.copy(
                        analysis = finalSnap,
                        statusMessage = if (isPlayerTurn) {
                            when {
                                topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                                topReason == "Trong sách khai cuộc" -> "Sách khai cuộc: $moveTxt"
                                else -> "Gợi ý: $moveTxt"
                            }
                        } else if (finalSnap.isPremove) {
                            topReason.ifEmpty { "Premove sẵn sàng" }
                        } else {
                            "Lượt đối thủ · Đang theo dõi"
                        }
                    )
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
        }
    }

    private fun computeSmartPremove(
        pos: ChessPosition,
        elo: Int?,
        reqGen: Long,
        expectedFen: String
    ): SmartPremove? {
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val replies = pos.legalMoves()
        if (replies.isEmpty()) return null
        if (replies.size == 1) {
            val only = replies[0]
            val after = pos.applyMove(only)
            if (after.isGameOver()) return null
            val res = stockfish.analyzeSync(after, movetimeMs = 150, multipv = 1, elo = elo)
            if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                return null
            }
            val bm = res.bestMove ?: return null
            val mv = after.parseUciMove(bm) ?: return null
            val san = after.toSan(mv)
            return SmartPremove(
                uci = bm,
                san = san,
                reason = "Premove $san · đối thủ chỉ có ${pos.toSan(only)}"
            )
        }
        val mating = MoveQualityClassifier.findMatingPremove(pos) ?: return null
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val sampleAfter = pos.applyMove(replies[0])
        val mv = sampleAfter.parseUciMove(mating.first)
        val san = if (mv != null) sampleAfter.toSan(mv) else mating.first
        return SmartPremove(
            uci = mating.first,
            san = san,
            reason = mating.second
        )
    }

    private fun extractFullFrameThumb48(bmp: Bitmap): IntArray? {
        if (bmp.width < 32 || bmp.height < 32) return null
        val thumbSize = 48
        val small = IntArray(thumbSize * thumbSize)
        val stepX = bmp.width.toFloat() / thumbSize
        val stepY = bmp.height.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = ((y + 0.5f) * stepY).toInt().coerceIn(0, bmp.height - 1)
            for (x in 0 until thumbSize) {
                val px = ((x + 0.5f) * stepX).toInt().coerceIn(0, bmp.width - 1)
                small[y * thumbSize + x] = bmp.getPixel(px, py)
            }
        }
        return small
    }

    private fun extractBoardThumb48(bmp: Bitmap, overrideNorm: NormalizedRect? = null): IntArray? {
        val norm = overrideNorm ?: detectedNormRect ?: return null
        val thumbSize = 48
        val rect = Rect(
            (norm.left * bmp.width).roundToInt().coerceIn(0, bmp.width - 1),
            (norm.top * bmp.height).roundToInt().coerceIn(0, bmp.height - 1),
            (norm.right * bmp.width).roundToInt().coerceIn(1, bmp.width),
            (norm.bottom * bmp.height).roundToInt().coerceIn(1, bmp.height)
        )
        if (rect.width() < 32 || rect.height() < 32) return null
        val small = IntArray(thumbSize * thumbSize)
        val stepX = rect.width().toFloat() / thumbSize
        val stepY = rect.height().toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = (rect.top + (y + 0.5f) * stepY).toInt().coerceIn(0, bmp.height - 1)
            for (x in 0 until thumbSize) {
                val px = (rect.left + (x + 0.5f) * stepX).toInt().coerceIn(0, bmp.width - 1)
                small[y * thumbSize + x] = bmp.getPixel(px, py)
            }
        }
        return small
    }

    /**
     * Maximum per-square mean channel difference (0..255) across all 64 squares of two 48x48 thumbnails.
     * Detects even a single small pawn move immediately while remaining immune to global averaging dilution.
     */
    private fun maxSquareDiff48(a: IntArray, b: IntArray): Float {
        var maxSq = 0f
        for (sr in 0 until 8) {
            val yBase = sr * 6
            for (sc in 0 until 8) {
                val xBase = sc * 6
                var sqSum = 0
                for (dy in 1..4) {
                    val rowOff = (yBase + dy) * 48 + xBase
                    for (dx in 1..4) {
                        val c1 = a[rowOff + dx]
                        val c2 = b[rowOff + dx]
                        sqSum += abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
                            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
                            abs((c1 and 0xFF) - (c2 and 0xFF))
                    }
                }
                // 4x4 inner samples * 3 channels = 48 values
                val sqMean = sqSum / 48f
                if (sqMean > maxSq) maxSq = sqMean
            }
        }
        return maxSq
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val width = image.width
        val height = image.height
        val rowPadding = rowStride - pixelStride * width
        val bmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        return if (bmp.width != width) {
            val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
            bmp.recycle()
            cropped
        } else {
            bmp
        }
    }

    private fun stopCaptureOnly() {
        val proj = mediaProjection
        mediaProjection = null
        val cb = projectionCallback
        projectionCallback = null
        val vd = virtualDisplay
        virtualDisplay = null
        val reader = imageReader
        imageReader = null
        val thread = captureThread
        captureThread = null
        val handler = captureHandler
        captureHandler = null

        if (proj != null && cb != null) {
            try {
                proj.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        try {
            vd?.release()
        } catch (_: Exception) {
        }
        try {
            proj?.stop()
        } catch (_: Exception) {
        }

        // Close ImageReader and recycle latestFrameBitmap on captureHandler BEFORE quitSafely()
        // so JNI surfaces/bitmaps are never torn down concurrently across threads.
        if (thread != null && thread.isAlive && handler != null) {
            if (Looper.myLooper() == thread.looper) {
                handler.removeCallbacksAndMessages(null)
                try {
                    reader?.close()
                } catch (_: Exception) {
                }
                releaseLatestFrameBitmap()
                thread.quitSafely()
            } else {
                handler.removeCallbacksAndMessages(null)
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    try {
                        reader?.close()
                    } catch (_: Exception) {
                    }
                    releaseLatestFrameBitmap()
                    thread.quitSafely()
                    latch.countDown()
                }
                if (posted) {
                    try {
                        latch.await(200L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                    }
                } else {
                    try {
                        reader?.close()
                    } catch (_: Exception) {
                    }
                    releaseLatestFrameBitmap()
                    thread.quitSafely()
                }
            }
        } else {
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            releaseLatestFrameBitmap()
            thread?.quitSafely()
        }
    }

    override fun onDestroy() {
        serviceAlive = false
        instance = null
        engineReqGen.incrementAndGet()
        LiveStateRepository.onMainActivityVisibilityChanged = null
        LiveStateRepository.removeThemeClearListener(themeClearListener)
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        settingsStore.removeListener(this)
        stopCaptureOnly()
        stockfish.shutdown()
        val wm = windowManager
        if (wm != null) {
            boardOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            floatingHudView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        }
        boardOverlayView = null
        floatingHudView = null
        LiveStateRepository.update {
            it.copy(
                serviceRunning = false,
                hasProjection = false,
                isProtectedBlackFrame = false,
                isModalOccluded = false,
                statusMessage = "Đã dừng theo dõi trực tiếp"
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START_PROJECTION = "com.duckchess.live.START_PROJECTION"
        const val ACTION_SYNC_NOW = "com.duckchess.live.SYNC_NOW"
        const val ACTION_CLEAR_THEMES = "com.duckchess.live.CLEAR_THEMES"
        const val ACTION_STOP = "com.duckchess.live.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        @Volatile
        private var instance: LiveAnalyzerService? = null

        fun isRunning(): Boolean = instance != null
    }
}
