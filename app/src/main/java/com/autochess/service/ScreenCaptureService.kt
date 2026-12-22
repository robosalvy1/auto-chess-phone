package com.autochess.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.autochess.R
import com.autochess.chess.GameStatus
import com.autochess.chess.Move
import com.autochess.chess.PieceColor
import com.autochess.config.AppPreferences
import com.autochess.config.InputMode
import com.autochess.engine.EngineManager
import com.autochess.overlay.OverlayManager
import com.autochess.ui.MainActivity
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
import kotlin.math.roundToInt

/**
 * Foreground MediaProjection service that captures the screen, runs BoardLocator + GameStateTracker,
 * queries Stockfish 19 (or fallback engine), and dispatches verified moves via AutoChessAccessibilityService.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "auto_chess_channel"
        private const val NOTIFICATION_ID = 4201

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

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var prefs: AppPreferences
    private lateinit var engine: EngineManager
    private lateinit var overlayManager: OverlayManager
    private val tracker = GameStateTracker()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var realWidth: Int = 1080
    private var realHeight: Int = 2400
    private var captureWidth: Int = 540
    private var captureHeight: Int = 1200
    private var densityDpi: Int = 420

    private var loopJob: Job? = null
    private var userPaused: Boolean = false
    private var chessAppForeground: Boolean = true
    private var isThinking: Boolean = false
    private var movesPlayedCount: Int = 0
    private var lastDispatchedMove: Move? = null
    private var lastBoardRectScreen: BoardRect? = null

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        engine = EngineManager(this)
        overlayManager = OverlayManager(this)
        createNotificationChannel()

        // Observe state updates and keep HUD synced
        serviceScope.launch {
            AutoPlayRuntime.state.collect { st ->
                if (overlayManager.isHudShowing()) {
                    overlayManager.updateHud(st)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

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

                if (data != null && setupMediaProjection(resultCode, data)) {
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
                    stopEverything()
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
                    engine.stopSearch()
                } else if (AutoPlayRuntime.state.value.autoPlayActive) {
                    showHudOverlay()
                }
            }

            ACTION_STOP_ALL -> {
                stopEverything()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopLoop()
        releaseProjection()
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

    private fun setupMediaProjection(resultCode: Int, data: Intent): Boolean {
        releaseProjection()
        measureRealDisplay()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            return false
        } ?: return false

        val thread = HandlerThread("AutoChessCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        // Android 14+ REQUIRES registerCallback BEFORE createVirtualDisplay!
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system")
                stopEverything()
            }
        }, handler)

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        val display = projection.createVirtualDisplay(
            "AutoChessVirtualDisplay",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
        Log.i(TAG, "Capture initialized: real=${realWidth}x${realHeight}, capture=${captureWidth}x${captureHeight}")
        return true
    }

    private fun measureRealDisplay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            realWidth = bounds.width()
            realHeight = bounds.height()
            densityDpi = resources.displayMetrics.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            realWidth = dm.widthPixels
            realHeight = dm.heightPixels
            densityDpi = dm.densityDpi
        }

        // Downscale by 2x for large phone screens (gives ~540px wide, 4x faster vision with crisp accuracy)
        val scale = if (realWidth >= 900) 2 else 1
        captureWidth = (realWidth / scale).coerceAtLeast(360)
        captureHeight = (realHeight / scale).coerceAtLeast(640)
    }

    private fun captureFrame(): PixelBuffer? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.w(TAG, "acquireLatestImage error", e)
            return null
        } ?: return null

        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val paddedWidth = captureWidth + rowPadding / pixelStride

            val bitmap = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)

            val pixels = IntArray(captureWidth * captureHeight)
            bitmap.getPixels(pixels, 0, captureWidth, 0, 0, captureWidth, captureHeight)
            bitmap.recycle()
            return PixelBuffer(captureWidth, captureHeight, pixels)
        } catch (e: Exception) {
            Log.w(TAG, "Failed converting frame", e)
            return null
        } finally {
            image.close()
        }
    }

    private fun beginAutoPlayLoop() {
        stopLoop()
        tracker.reset()
        userPaused = false
        chessAppForeground = true
        isThinking = false
        movesPlayedCount = 0
        lastDispatchedMove = null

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
                if (userPaused || !chessAppForeground) {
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

                val frame = captureFrame()
                if (frame == null) {
                    delay(140)
                    continue
                }

                val event = tracker.onFrame(frame, System.currentTimeMillis())
                handleTrackerEvent(event, a11y)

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

    private suspend fun handleTrackerEvent(event: TrackerEvent, a11y: AutoChessAccessibilityService) {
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
                val screenRect = toScreenRect(event.rect)
                lastBoardRectScreen = screenRect
                if (prefs.showBoardLockIndicator) {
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
                val screenRect = toScreenRect(event.rect)
                lastBoardRectScreen = screenRect
                movesPlayedCount = 0
                if (prefs.showBoardLockIndicator) {
                    overlayManager.flashBoardLock(screenRect, 1200L)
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
                val screenRect = toScreenRect(event.rect)
                lastBoardRectScreen = screenRect
                computeAndExecuteMove(event.game, event.playerColor, screenRect, a11y)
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
                val screenRect = lastBoardRectScreen ?: tracker.boardRect?.let { toScreenRect(it) } ?: return
                Log.w(TAG, "Move ${event.move} did not land yet — retry #${event.attempt}")
                // On retry >= 2 in AUTO mode, switch from tap-tap to drag automatically!
                val forceDrag = (prefs.inputMode == InputMode.AUTO && event.attempt >= 2) ||
                    prefs.inputMode == InputMode.DRAG
                executeMoveGesture(event.move, tracker.playerColor, screenRect, a11y, forceDrag)
            }

            is TrackerEvent.OpponentMoved -> {
                val sideLabel = if (tracker.playerColor == PieceColor.WHITE) "White" else "Black"
                AutoPlayRuntime.update {
                    it.copy(
                        statusText = "$sideLabel",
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

            is TrackerEvent.Waiting -> Unit
        }
    }

    private suspend fun computeAndExecuteMove(
        gameSnapshot: com.autochess.chess.ChessGame,
        playerColor: PieceColor,
        screenRect: BoardRect,
        a11y: AutoChessAccessibilityService
    ) {
        isThinking = true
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

            // Re-check pause & foreground safety before touching the screen!
            if (userPaused || !chessAppForeground || !a11y.isChessAppInForeground()) {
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

            if (userPaused || !chessAppForeground || !a11y.isChessAppInForeground()) {
                return
            }

            val useDrag = prefs.inputMode == InputMode.DRAG
            val dispatched = executeMoveGesture(result.bestMove, playerColor, screenRect, a11y, useDrag)
            if (dispatched) {
                lastDispatchedMove = result.bestMove
                tracker.notifyOurMoveDispatched(result.bestMove, System.currentTimeMillis())
                // Allow brief animation time before verification starts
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
        useDrag: Boolean
    ): Boolean {
        val (fromX, fromY) = screenRect.squareCenter(move.from, playerColor)
        val (toX, toY) = screenRect.squareCenter(move.to, playerColor)

        val ok = if (useDrag) {
            a11y.performDragMove(fromX, fromY, toX, toY)
        } else {
            a11y.performTapMove(fromX, fromY, toX, toY)
        }

        if (!ok) return false

        // Handle Chess.com vertical pawn promotion menu if this move promotes a pawn
        if (move.promotion != null) {
            delay(240)
            val (px, py) = screenRect.promotionTapCenter(move.to, move.promotion, playerColor)
            a11y.tap(px, py)
        }
        return true
    }

    private fun toScreenRect(captureRect: BoardRect): BoardRect {
        val sx = realWidth.toFloat() / captureWidth.toFloat()
        val sy = realHeight.toFloat() / captureHeight.toFloat()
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
            onStop = { stopEverything() }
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

    private fun releaseProjection() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        captureThread = null
        captureHandler = null
    }

    private fun stopEverything() {
        stopLoop()
        releaseProjection()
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
