package com.autochess.service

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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.autochess.R
import com.autochess.chess.ChessGame
import com.autochess.chess.GameStatus
import com.autochess.chess.Move
import com.autochess.chess.PieceColor
import com.autochess.config.AppPreferences
import com.autochess.config.InputMode
import com.autochess.engine.EngineManager
import com.autochess.overlay.OverlayManager
import com.autochess.ui.MainActivity
import com.autochess.vision.BoardLocator
import com.autochess.vision.BoardRect
import com.autochess.vision.GameStateTracker
import com.autochess.vision.PixelBuffer
import com.autochess.vision.TrackerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Foreground MediaProjection service that captures the screen, runs BoardLocator + GameStateTracker,
 * queries Stockfish (or Kotlin fallback), and dispatches strictly verified moves via
 * AutoChessAccessibilityService.
 *
 * All MediaProjection setup/resize/teardown mutations are serialized on the main thread and guarded
 * by a monotonic [sessionToken], preventing late callbacks from superseded sessions from tearing
 * down a replacement session.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "auto_chess_channel"
        private const val NOTIFICATION_ID = 4201
        private const val ASPECT_RATIO_TOLERANCE = 0.04f

        const val ACTION_INIT_PROJECTION = "com.autochess.action.INIT_PROJECTION"
        const val ACTION_START_AUTO_PLAY = "com.autochess.action.START_AUTO_PLAY"
        const val ACTION_TOGGLE_PAUSE = "com.autochess.action.TOGGLE_PAUSE"
        const val ACTION_SET_FOREGROUND = "com.autochess.action.SET_FOREGROUND"
        const val ACTION_STOP_ALL = "com.autochess.action.STOP_ALL"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_START_IMMEDIATELY = "start_immediately"
        const val EXTRA_IN_FOREGROUND = "in_foreground"

        fun initProjection(context: Context, resultCode: Int, data: Intent, startImmediately: Boolean) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_INIT_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_START_IMMEDIATELY, startImmediately)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startAutoPlay(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_AUTO_PLAY
            }
            context.startService(intent)
        }

        fun setAppInForeground(context: Context, inForeground: Boolean) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_SET_FOREGROUND
                putExtra(EXTRA_IN_FOREGROUND, inForeground)
            }
            context.startService(intent)
        }

        fun stopAll(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            context.startService(intent)
        }
    }

    private data class CaptureGeometry(
        val realWidth: Int,
        val realHeight: Int,
        val captureWidth: Int,
        val captureHeight: Int,
        val densityDpi: Int,
        val transformValid: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var prefs: AppPreferences
    private lateinit var engine: EngineManager
    private lateinit var overlayManager: OverlayManager
    private val tracker = GameStateTracker()

    private val captureLock = Any()
    private var activeSessionToken: Long = 0L
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile
    private var geometry = CaptureGeometry(1080, 2400, 540, 1200, 420, transformValid = false)
    @Volatile
    private var contentVisible: Boolean = true
    private val geometryVersion = AtomicLong(0L)

    private var loopJob: Job? = null
    @Volatile
    private var userPaused: Boolean = false
    @Volatile
    private var chessAppForeground: Boolean = true
    @Volatile
    private var isThinking: Boolean = false
    private var movesPlayedCount: Int = 0

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        engine = EngineManager(this)
        overlayManager = OverlayManager(this)
        createNotificationChannel()

        serviceScope.launch {
            AutoPlayRuntime.state.collect { st ->
                if (overlayManager.isHudShowing()) {
                    overlayManager.updateHud(st)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mediaProjection != null) {
            handleDisplayOrContentResize(contentWidth = null, contentHeight = null)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_INIT_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val startNow = intent.getBooleanExtra(EXTRA_START_IMMEDIATELY, true)

                startAsMediaProjectionForeground()

                if (data != null && setupMediaProjectionOnMain(resultCode, data)) {
                    AutoPlayRuntime.update {
                        it.copy(
                            captureReady = true,
                            statusText = if (startNow) "Starting..." else "Armed",
                            detailText = if (startNow) "" else "Open Chess.com",
                            tone = if (startNow) HudTone.WATCHING else HudTone.IDLE
                        )
                    }
                    if (startNow) {
                        beginAutoPlayLoop()
                    }
                } else {
                    Log.e(TAG, "Failed to initialize MediaProjection")
                    stopEverythingOnMain()
                }
            }

            ACTION_START_AUTO_PLAY -> {
                if (mediaProjection != null) {
                    beginAutoPlayLoop()
                }
            }

            ACTION_TOGGLE_PAUSE -> {
                togglePause()
            }

            ACTION_SET_FOREGROUND -> {
                val fg = intent.getBooleanExtra(EXTRA_IN_FOREGROUND, true)
                chessAppForeground = fg
                if (!fg) {
                    overlayManager.hideHud()
                    overlayManager.dismissBoardHighlight()
                    engine.stopSearch()
                } else if (AutoPlayRuntime.state.value.autoPlayActive) {
                    showHudOverlay()
                }
            }

            ACTION_STOP_ALL -> {
                stopEverythingOnMain()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopLoop()
        releaseProjectionOnMain()
        // Non-blocking teardown (process.destroyForcibly + background pipe close)
        engine.shutdown()
        overlayManager.dismissAll()
        serviceScope.cancel()
        AutoPlayRuntime.update { AutoPlayUiState() }
        super.onDestroy()
    }

    private fun startAsMediaProjectionForeground() {
        val notification = buildNotification("Auto Chess active — ready to play")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupMediaProjectionOnMain(resultCode: Int, data: Intent): Boolean {
        releaseProjectionOnMain()
        val token = ++activeSessionToken
        val measured = measureRealDisplay()
        geometry = measured
        contentVisible = true
        geometryVersion.incrementAndGet()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            return false
        } ?: return false

        val thread = HandlerThread("AutoChessCapture-$token").apply { start() }
        val handler = Handler(thread.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    if (token != activeSessionToken) {
                        Log.d(TAG, "Ignoring late onStop for superseded session $token")
                        return@post
                    }
                    Log.i(TAG, "MediaProjection stopped by system for active session $token")
                    stopEverythingOnMain()
                }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                mainHandler.post {
                    if (token != activeSessionToken) return@post
                    handleDisplayOrContentResize(width, height)
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                mainHandler.post {
                    if (token != activeSessionToken) return@post
                    contentVisible = isVisible
                    geometryVersion.incrementAndGet()
                    if (!isVisible) {
                        engine.stopSearch()
                        overlayManager.dismissBoardHighlight()
                    }
                }
            }
        }

        return try {
            // Android 14+ REQUIRES registerCallback BEFORE createVirtualDisplay
            projection.registerCallback(callback, mainHandler)

            val reader = ImageReader.newInstance(
                measured.captureWidth,
                measured.captureHeight,
                PixelFormat.RGBA_8888,
                2
            )
            val display = projection.createVirtualDisplay(
                "AutoChessVirtualDisplay",
                measured.captureWidth,
                measured.captureHeight,
                measured.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            if (display == null) {
                Log.e(TAG, "createVirtualDisplay returned null")
                cleanupPartialSetup(projection, callback, null, reader, thread)
                return false
            }

            synchronized(captureLock) {
                mediaProjection = projection
                projectionCallback = callback
                virtualDisplay = display
                imageReader = reader
                captureThread = thread
                captureHandler = handler
            }
            Log.i(
                TAG,
                "Capture initialized (session=$token): real=${measured.realWidth}x${measured.realHeight}, capture=${measured.captureWidth}x${measured.captureHeight}"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "MediaProjection virtual display setup failed", e)
            cleanupPartialSetup(projection, callback, virtualDisplay, imageReader, thread)
            false
        }
    }

    private fun handleDisplayOrContentResize(contentWidth: Int?, contentHeight: Int?) {
        val measured = measureRealDisplay()

        // If Android 14/15 reports captured content dimensions (e.g. single-app capture or rotation),
        // verify the aspect ratio matches the full display so touch coordinates stay 1:1.
        val aspectMatchesFullDisplay = if (contentWidth != null && contentHeight != null && contentWidth > 0 && contentHeight > 0) {
            val contentAspect = contentWidth.toFloat() / contentHeight.toFloat()
            val displayAspect = measured.realWidth.toFloat() / measured.realHeight.toFloat()
            abs(contentAspect - displayAspect) <= ASPECT_RATIO_TOLERANCE
        } else {
            true
        }

        val updated = measured.copy(transformValid = aspectMatchesFullDisplay)
        val sizeChanged = updated.captureWidth != geometry.captureWidth || updated.captureHeight != geometry.captureHeight
        geometry = updated
        geometryVersion.incrementAndGet()
        engine.stopSearch()
        overlayManager.dismissBoardHighlight()
        tracker.resetToBoardSearch()

        if (!aspectMatchesFullDisplay) {
            Log.w(
                TAG,
                "Captured content ${contentWidth}x${contentHeight} does not match full display ${measured.realWidth}x${measured.realHeight}; suspending gestures"
            )
            AutoPlayRuntime.update {
                it.copy(
                    statusText = "Re-share full screen",
                    detailText = "Single-app capture unsupported",
                    tone = HudTone.ERROR
                )
            }
            return
        }

        if (sizeChanged) {
            synchronized(captureLock) {
                val vd = virtualDisplay ?: return
                val oldReader = imageReader
                try {
                    val newReader = ImageReader.newInstance(
                        updated.captureWidth,
                        updated.captureHeight,
                        PixelFormat.RGBA_8888,
                        2
                    )
                    vd.resize(updated.captureWidth, updated.captureHeight, updated.densityDpi)
                    vd.surface = newReader.surface
                    imageReader = newReader
                    oldReader?.close()
                    Log.i(TAG, "Resized capture surface to ${updated.captureWidth}x${updated.captureHeight}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed resizing VirtualDisplay; suspending capture", e)
                    geometry = updated.copy(transformValid = false)
                }
            }
        }
    }

    private fun measureRealDisplay(): CaptureGeometry {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rw: Int
        val rh: Int
        val dpi: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            rw = bounds.width()
            rh = bounds.height()
            dpi = resources.displayMetrics.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            rw = dm.widthPixels
            rh = dm.heightPixels
            dpi = dm.densityDpi
        }

        // Preserve exact integer scale ratio so sx == sy cleanly
        val scale = if (minOf(rw, rh) >= 900) 2 else 1
        val cw = (rw / scale).coerceAtLeast(360)
        val ch = (rh / scale).coerceAtLeast(360)
        return CaptureGeometry(
            realWidth = rw,
            realHeight = rh,
            captureWidth = cw,
            captureHeight = ch,
            densityDpi = dpi,
            transformValid = true
        )
    }

    private fun captureFrame(): Pair<PixelBuffer, CaptureGeometry>? {
        val geo = geometry
        if (!geo.transformValid || !contentVisible) return null

        synchronized(captureLock) {
            val reader = imageReader ?: return null
            val image = try {
                reader.acquireLatestImage()
            } catch (e: Exception) {
                Log.w(TAG, "acquireLatestImage error", e)
                return null
            } ?: return null

            try {
                val imgW = image.width
                val imgH = image.height
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * imgW
                val paddedWidth = imgW + rowPadding / pixelStride

                val bitmap = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(buffer)

                val pixels = IntArray(imgW * imgH)
                bitmap.getPixels(pixels, 0, imgW, 0, 0, imgW, imgH)
                bitmap.recycle()
                val effectiveGeo = if (imgW == geo.captureWidth && imgH == geo.captureHeight) {
                    geo
                } else {
                    geo.copy(captureWidth = imgW, captureHeight = imgH)
                }
                return Pair(PixelBuffer(imgW, imgH, pixels), effectiveGeo)
            } catch (e: Exception) {
                Log.w(TAG, "Failed converting frame", e)
                return null
            } finally {
                image.close()
            }
        }
    }

    private fun beginAutoPlayLoop() {
        stopLoop()
        tracker.reset()
        userPaused = false
        chessAppForeground = true
        isThinking = false
        movesPlayedCount = 0

        showHudOverlay()
        AutoPlayRuntime.update {
            it.copy(
                captureReady = true,
                autoPlayActive = true,
                paused = false,
                statusText = "Initializing engine...",
                detailText = "",
                tone = HudTone.WATCHING,
                movesPlayed = 0
            )
        }

        loopJob = serviceScope.launch {
            val ok = engine.initialize()
            Log.i(TAG, "Engine initialized=$ok (${engine.name})")
            AutoPlayRuntime.update {
                it.copy(
                    engineName = engine.name,
                    statusText = "Watching for game",
                    detailText = "Start a match",
                    tone = HudTone.WATCHING
                )
            }

            while (isActive) {
                if (userPaused || !chessAppForeground || !contentVisible || !geometry.transformValid) {
                    delay(300)
                    continue
                }

                if (isThinking) {
                    delay(120)
                    continue
                }

                val a11y = AutoChessAccessibilityService.instance
                if (a11y == null) {
                    AutoPlayRuntime.update {
                        it.copy(
                            statusText = "Accessibility off",
                            detailText = "Enable in Settings",
                            tone = HudTone.ERROR
                        )
                    }
                    delay(600)
                    continue
                }

                if (!a11y.isChessAppInForeground()) {
                    delay(250)
                    continue
                }

                val captured = captureFrame()
                if (captured == null) {
                    delay(140)
                    continue
                }
                val (frame, frameGeo) = captured

                val event = tracker.onFrame(frame, System.currentTimeMillis())
                handleTrackerEvent(event, frameGeo, a11y)

                val loopDelay = when (tracker.phase) {
                    GameStateTracker.Phase.SEARCHING_BOARD -> 320L
                    GameStateTracker.Phase.WAITING_GAME_START -> 240L
                    GameStateTracker.Phase.GAME_OVER -> 380L
                    else -> 160L
                }
                delay(loopDelay)
            }
        }
    }

    private suspend fun handleTrackerEvent(
        event: TrackerEvent,
        frameGeo: CaptureGeometry,
        a11y: AutoChessAccessibilityService
    ) {
        when (event) {
            is TrackerEvent.SearchingForBoard -> {
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "Watching for board",
                        detailText = "Open a game",
                        tone = HudTone.WATCHING
                    )
                }
            }

            is TrackerEvent.BoardFoundWaitingForGame -> {
                val screenRect = toScreenRect(event.rect, frameGeo)
                if (prefs.showBoardLockIndicator && screenRect != null) {
                    overlayManager.flashBoardLock(screenRect, 900L)
                }
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "Board locked",
                        detailText = "Waiting for game start",
                        tone = HudTone.WATCHING
                    )
                }
            }

            is TrackerEvent.GameStarted -> {
                val screenRect = toScreenRect(event.rect, frameGeo)
                movesPlayedCount = 0
                if (prefs.showBoardLockIndicator && screenRect != null) {
                    overlayManager.flashBoardLock(screenRect, 1000L)
                }
                val sideLabel = if (event.playerColor == PieceColor.WHITE) "White" else "Black"
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "Playing $sideLabel",
                        detailText = if (event.isOurTurn) "Your turn" else "Opponent's turn",
                        tone = HudTone.PLAYING,
                        movesPlayed = 0
                    )
                }
            }

            is TrackerEvent.ReadyForEngineMove -> {
                computeAndExecuteMove(event.game, event.playerColor, a11y)
            }

            is TrackerEvent.OurMoveConfirmed -> {
                movesPlayedCount++
                val sideLabel = if (tracker.playerColor == PieceColor.WHITE) "White" else "Black"
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "$sideLabel • ${event.move.toDisplayString()}",
                        detailText = "Opponent's turn",
                        tone = HudTone.PLAYING,
                        movesPlayed = movesPlayedCount
                    )
                }
            }

            is TrackerEvent.OurMoveNeedsRetry -> {
                // Always verify fresh frame + latest tracker rect before retrying!
                val fresh = captureFrame() ?: return
                val (freshFrame, freshGeo) = fresh
                val latestRect = tracker.boardRect ?: event.rect
                if (!BoardLocator.verifyBoard(freshFrame, latestRect).isValid) {
                    Log.w(TAG, "Skipping retry #${event.attempt}: board no longer valid")
                    return
                }
                val screenRect = toScreenRect(latestRect, freshGeo) ?: return
                if (!a11y.isChessAppInForeground()) return
                val focusGen = a11y.focusGeneration

                Log.w(TAG, "Move ${event.move} did not land yet — retry #${event.attempt}")
                val forceDrag = (prefs.inputMode == InputMode.AUTO && event.attempt >= 2) ||
                    prefs.inputMode == InputMode.DRAG
                overlayManager.dismissBoardHighlight()
                executeMoveGesture(event.move, tracker.playerColor, screenRect, a11y, forceDrag, focusGen)
            }

            is TrackerEvent.OpponentMoved -> {
                val sideLabel = if (tracker.playerColor == PieceColor.WHITE) "White" else "Black"
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = sideLabel,
                        detailText = "Opp: ${event.move.toDisplayString()}",
                        tone = HudTone.PLAYING
                    )
                }
            }

            is TrackerEvent.GameEnded -> {
                val msg = when (event.status) {
                    GameStatus.WHITE_WINS_CHECKMATE -> "Checkmate (White wins)"
                    GameStatus.BLACK_WINS_CHECKMATE -> "Checkmate (Black wins)"
                    GameStatus.DRAW_STALEMATE -> "Stalemate"
                    else -> "Game Over (Draw)"
                }
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = msg,
                        detailText = "Ready for rematch",
                        tone = HudTone.FINISHED
                    )
                }
            }

            is TrackerEvent.BoardObstructed -> {
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "Game ended / popup",
                        detailText = "Start new game",
                        tone = HudTone.WATCHING
                    )
                }
            }

            is TrackerEvent.ResyncRequired -> {
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "Board changed",
                        detailText = "Waiting for new game",
                        tone = HudTone.WATCHING
                    )
                }
            }

            is TrackerEvent.Waiting -> Unit
        }
    }

    private suspend fun computeAndExecuteMove(
        gameSnapshot: ChessGame,
        playerColor: PieceColor,
        a11y: AutoChessAccessibilityService
    ) {
        isThinking = true
        val startGeoVersion = geometryVersion.get()
        val startFocusGen = a11y.focusGeneration
        try {
            val sideLabel = if (playerColor == PieceColor.WHITE) "White" else "Black"
            AutoPlayRuntime.update {
                it.copy(
                    statusText = "$sideLabel • Thinking",
                    detailText = engine.name,
                    tone = HudTone.THINKING
                )
            }

            val result = engine.findBestMove(gameSnapshot, prefs.thinkTimeMs)
            if (result == null) {
                Log.w(TAG, "Engine returned no move")
                return
            }

            if (userPaused || !chessAppForeground || !contentVisible || !geometry.transformValid) {
                return
            }
            if (geometryVersion.get() != startGeoVersion || a11y.focusGeneration != startFocusGen || !a11y.isChessAppInForeground()) {
                Log.w(TAG, "Aborting move dispatch: focus or capture geometry changed during search")
                return
            }

            val evalLabel = when {
                result.mateIn != null -> "M${result.mateIn}"
                result.scoreCp != null -> {
                    val pawns = result.scoreCp / 100.0
                    String.format("%+.1f", pawns)
                }
                else -> "d${result.depth}"
            }

            AutoPlayRuntime.update {
                it.copy(
                    statusText = "$sideLabel • ${result.bestMove.toDisplayString()}",
                    detailText = "$evalLabel (d${result.depth})",
                    tone = HudTone.PLAYING
                )
            }

            val moveDelay = prefs.moveDelayMs.toLong()
            if (moveDelay > 0) {
                delay(moveDelay)
            }

            // Fresh pre-dispatch verification: confirm window focus, geometry, board lock, AND
            // board position are still intact immediately before touching the screen!
            if (userPaused || !chessAppForeground || !contentVisible || !geometry.transformValid) {
                return
            }
            if (geometryVersion.get() != startGeoVersion || a11y.focusGeneration != startFocusGen || !a11y.isChessAppInForeground()) {
                Log.w(TAG, "Aborting move dispatch after delay: focus or geometry changed")
                return
            }

            val fresh = captureFrame() ?: return
            val (freshFrame, freshGeo) = fresh
            val verifiedCaptureRect = tracker.verifyReadyForDispatch(freshFrame, gameSnapshot)
            if (verifiedCaptureRect == null) {
                Log.w(TAG, "Aborting move dispatch: board moved, obstructed, or position changed")
                return
            }
            val screenRect = toScreenRect(verifiedCaptureRect, freshGeo) ?: return

            // Clear board outline before dispatching touch so nothing overlaps the board
            overlayManager.dismissBoardHighlight()

            val useDrag = prefs.inputMode == InputMode.DRAG
            val dispatched = executeMoveGesture(
                move = result.bestMove,
                playerColor = playerColor,
                screenRect = screenRect,
                a11y = a11y,
                useDrag = useDrag,
                expectedFocusGen = startFocusGen
            )
            if (dispatched) {
                tracker.notifyOurMoveDispatched(result.bestMove, System.currentTimeMillis())
                delay(240)
            }
        } finally {
            isThinking = false
        }
    }

    private suspend fun executeMoveGesture(
        move: Move,
        playerColor: PieceColor,
        screenRect: BoardRect,
        a11y: AutoChessAccessibilityService,
        useDrag: Boolean,
        expectedFocusGen: Long
    ): Boolean {
        val (fromX, fromY) = screenRect.squareCenter(move.from, playerColor)
        val (toX, toY) = screenRect.squareCenter(move.to, playerColor)

        val ok = if (useDrag) {
            a11y.performDragMove(fromX, fromY, toX, toY, expectedFocusGen = expectedFocusGen)
        } else {
            a11y.performTapMove(fromX, fromY, toX, toY, expectedFocusGen = expectedFocusGen)
        }

        if (!ok) return false

        if (move.promotion != null) {
            delay(240)
            if (!contentVisible || !geometry.transformValid) return false
            val (px, py) = screenRect.promotionTapCenter(move.to, move.promotion, playerColor)
            a11y.tap(px, py, expectedFocusGen = expectedFocusGen)
        }
        return true
    }

    private fun toScreenRect(captureRect: BoardRect, geo: CaptureGeometry): BoardRect? {
        if (!geo.transformValid || geo.captureWidth <= 0 || geo.captureHeight <= 0) return null
        val sx = geo.realWidth.toFloat() / geo.captureWidth.toFloat()
        val sy = geo.realHeight.toFloat() / geo.captureHeight.toFloat()
        if (abs(sx - sy) > 0.05f) {
            Log.w(TAG, "Non-uniform capture scale sx=$sx sy=$sy; refusing coordinate transform")
            return null
        }
        val scale = (sx + sy) * 0.5f
        return BoardRect(
            left = (captureRect.left * sx).roundToInt(),
            top = (captureRect.top * sy).roundToInt(),
            size = (captureRect.size * scale).roundToInt()
        )
    }

    private fun showHudOverlay() {
        overlayManager.showHud(
            onTogglePause = { togglePause() },
            onStop = { mainHandler.post { stopEverythingOnMain() } }
        )
        overlayManager.updateHud(AutoPlayRuntime.state.value)
    }

    private fun togglePause() {
        userPaused = !userPaused
        if (userPaused) {
            engine.stopSearch()
            AutoPlayRuntime.update {
                it.copy(
                    paused = true,
                    statusText = "Paused",
                    detailText = "Tap ▶ to resume",
                    tone = HudTone.PAUSED
                )
            }
        } else {
            AutoPlayRuntime.update {
                it.copy(
                    paused = false,
                    statusText = "Resumed",
                    detailText = "Watching board",
                    tone = HudTone.PLAYING
                )
            }
        }
    }

    private fun stopLoop() {
        loopJob?.cancel()
        loopJob = null
        engine.stopSearch()
        isThinking = false
    }

    private fun releaseProjectionOnMain() {
        activeSessionToken++
        val proj: MediaProjection?
        val cb: MediaProjection.Callback?
        val vd: VirtualDisplay?
        val ir: ImageReader?
        val thread: HandlerThread?
        synchronized(captureLock) {
            proj = mediaProjection
            cb = projectionCallback
            vd = virtualDisplay
            ir = imageReader
            thread = captureThread
            mediaProjection = null
            projectionCallback = null
            virtualDisplay = null
            imageReader = null
            captureThread = null
            captureHandler = null
        }
        cleanupPartialSetup(proj, cb, vd, ir, thread)
    }

    private fun cleanupPartialSetup(
        proj: MediaProjection?,
        cb: MediaProjection.Callback?,
        vd: VirtualDisplay?,
        ir: ImageReader?,
        thread: HandlerThread?
    ) {
        try {
            vd?.release()
        } catch (_: Exception) {
        }
        try {
            ir?.close()
        } catch (_: Exception) {
        }
        try {
            if (proj != null && cb != null) {
                proj.unregisterCallback(cb)
            }
        } catch (_: Exception) {
        }
        try {
            proj?.stop()
        } catch (_: Exception) {
        }
        try {
            thread?.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun stopEverythingOnMain() {
        stopLoop()
        releaseProjectionOnMain()
        overlayManager.dismissAll()
        AutoPlayRuntime.update { AutoPlayUiState() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Auto Chess Active Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when Auto Chess screen capture and engine are active"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP_ALL
        }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_knight_notif)
            .setContentTitle("Auto Chess")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }
}
