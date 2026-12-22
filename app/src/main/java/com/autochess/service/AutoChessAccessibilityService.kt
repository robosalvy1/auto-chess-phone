package com.autochess.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.autochess.config.AppPreferences
import com.autochess.overlay.OverlayManager
import com.autochess.ui.ProjectionPermissionActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong

/**
 * Watches for Chess.com (and optionally Lichess) opening on the user's phone,
 * pops up the "Play this game automatically?" overlay prompt, and dispatches
 * strictly focus-verified board touch gestures when auto-play is active.
 */
class AutoChessAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AutoChessA11y"

        @Volatile
        var instance: AutoChessAccessibilityService? = null
            private set

        private val TRANSIENT_OVERLAY_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.sec.android.inputmethod",
            "android"
        )
    }

    private lateinit var prefs: AppPreferences
    lateinit var overlayManager: OverlayManager
        private set

    private var inChessAppSession = false
    @Volatile
    private var systemOverlayObscuring = false
    private var dismissedForCurrentVisit = false
    private val focusGenerationCounter = AtomicLong(0L)

    val focusGeneration: Long get() = focusGenerationCounter.get()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = AppPreferences(this)
        overlayManager = OverlayManager(this)
        Log.i(TAG, "AutoChessAccessibilityService connected")
    }

    override fun onDestroy() {
        overlayManager.dismissAll()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        Log.w(TAG, "AutoChessAccessibilityService interrupted")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val chessVerified = isWatchedChessWindowPositivelyActive()
            val obscuredNow = !chessVerified
            if (obscuredNow != systemOverlayObscuring) {
                systemOverlayObscuring = obscuredNow
                focusGenerationCounter.incrementAndGet()
            }
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return

        // Transient system UI (Quick Settings, notification shade, permission dialog, IME):
        // Keep the user's Chess.com session visit intact, but immediately block gestures!
        if (pkg in TRANSIENT_OVERLAY_PACKAGES) {
            systemOverlayObscuring = true
            focusGenerationCounter.incrementAndGet()
            return
        }

        if (pkg == packageName && AutoPlayRuntime.isAwaitingProjectionConsent) {
            systemOverlayObscuring = true
            focusGenerationCounter.incrementAndGet()
            return
        }

        AutoPlayRuntime.currentForegroundPackage = pkg
        val isChess = prefs.isWatchedChessPackage(pkg)

        if (isChess) {
            val justEntered = !inChessAppSession
            inChessAppSession = true
            systemOverlayObscuring = !isWatchedChessWindowPositivelyActive()
            focusGenerationCounter.incrementAndGet()

            if (justEntered) {
                onEnteredChessApp(pkg)
            }
        } else {
            focusGenerationCounter.incrementAndGet()
            if (inChessAppSession) {
                inChessAppSession = false
                systemOverlayObscuring = false
                dismissedForCurrentVisit = false
                onLeftChessApp()
            }
        }
    }

    private fun onEnteredChessApp(pkg: String) {
        if (!prefs.isMasterEnabled) return

        val state = AutoPlayRuntime.state.value
        if (state.autoPlayActive) {
            ScreenCaptureService.setAppInForeground(this, true)
            return
        }

        if (dismissedForCurrentVisit) return

        if (prefs.askOnChessAppOpen) {
            val appLabel = prefs.appLabelForPackage(pkg)
            overlayManager.showActivatePrompt(
                appName = appLabel,
                onYes = { activateAutoPlayFromOverlay() },
                onNo = { dismissedForCurrentVisit = true }
            )
        } else if (state.captureReady) {
            activateAutoPlayFromOverlay()
        }
    }

    private fun onLeftChessApp() {
        overlayManager.dismissPrompt()
        if (AutoPlayRuntime.state.value.autoPlayActive) {
            ScreenCaptureService.setAppInForeground(this, false)
        }
    }

    fun activateAutoPlayFromOverlay() {
        val state = AutoPlayRuntime.state.value
        if (state.captureReady) {
            ScreenCaptureService.startAutoPlay(this)
        } else {
            AutoPlayRuntime.isAwaitingProjectionConsent = true
            val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ProjectionPermissionActivity.EXTRA_START_AUTO_PLAY, true)
            }
            startActivity(intent)
        }
    }

    /**
     * Strict gesture safety check:
     * - Chess app session is active and foreground package is a watched chess app
     * - Interactive window lookup succeeds AND positively identifies a watched chess app window
     * - No active/focused System UI shade, dialog, IME, or foreign application window is present
     * - An empty or failed window lookup blocks gesture dispatch (fail-closed)
     */
    fun isChessAppInForeground(): Boolean {
        if (!inChessAppSession || systemOverlayObscuring) return false
        if (AutoPlayRuntime.isAwaitingProjectionConsent) return false
        val pkg = AutoPlayRuntime.currentForegroundPackage
        if (!prefs.isWatchedChessPackage(pkg)) return false
        return isWatchedChessWindowPositivelyActive()
    }

    private fun isWatchedChessWindowPositivelyActive(): Boolean {
        val winList = try {
            windows
        } catch (e: Exception) {
            Log.w(TAG, "Interactive windows lookup failed; failing closed", e)
            return false
        }
        if (winList.isNullOrEmpty()) return false

        var chessWindowActive = false
        for (w in winList) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> return false
                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    if (w.isFocused || w.isActive) return false
                }
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    val root = try {
                        w.root
                    } catch (_: Exception) {
                        null
                    }
                    val winPkg = try {
                        root?.packageName?.toString()
                    } finally {
                        try {
                            @Suppress("DEPRECATION")
                            root?.recycle()
                        } catch (_: Exception) {
                        }
                    }

                    if (w.isFocused || w.isActive) {
                        // Unknown active/focused application window (null root or exception) -> fail closed!
                        if (winPkg == null) return false
                        if (prefs.isWatchedChessPackage(winPkg)) {
                            chessWindowActive = true
                        } else if (winPkg != packageName) {
                            return false
                        }
                    }
                }
            }
        }
        return chessWindowActive
    }

    /**
     * Dispatches a single tap at (x, y). Always verifies a chess app is positively active,
     * matches [expectedFocusGen], and passes [preStrokeGuard] right before injecting touch.
     */
    suspend fun tap(
        x: Float,
        y: Float,
        durationMs: Long = 45L,
        expectedFocusGen: Long? = null,
        preStrokeGuard: (() -> Boolean)? = null
    ): Boolean {
        if (!canDispatchNow(expectedFocusGen, preStrokeGuard)) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    /**
     * Performs a tap-from then tap-to chess move, re-verifying focus, pause, session,
     * and capture geometry immediately before BOTH taps.
     */
    suspend fun performTapMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        betweenTapDelayMs: Long = 110L,
        expectedFocusGen: Long? = null,
        preStrokeGuard: (() -> Boolean)? = null
    ): Boolean {
        if (!tap(fromX, fromY, expectedFocusGen = expectedFocusGen, preStrokeGuard = preStrokeGuard)) {
            return false
        }
        delay(betweenTapDelayMs)
        return tap(toX, toY, expectedFocusGen = expectedFocusGen, preStrokeGuard = preStrokeGuard)
    }

    /**
     * Performs a smooth drag move from (fromX, fromY) to (toX, toY).
     */
    suspend fun performDragMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        durationMs: Long = 220L,
        expectedFocusGen: Long? = null,
        preStrokeGuard: (() -> Boolean)? = null
    ): Boolean {
        if (!canDispatchNow(expectedFocusGen, preStrokeGuard)) return false
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    private fun canDispatchNow(expectedFocusGen: Long?, preStrokeGuard: (() -> Boolean)?): Boolean {
        if (!isChessAppInForeground()) {
            Log.w(TAG, "Refusing gesture: chess window not positively active (${AutoPlayRuntime.currentForegroundPackage})")
            return false
        }
        if (expectedFocusGen != null && focusGenerationCounter.get() != expectedFocusGen) {
            Log.w(TAG, "Refusing gesture: window focus changed during move preparation")
            return false
        }
        if (preStrokeGuard != null && !preStrokeGuard()) {
            Log.w(TAG, "Refusing gesture: pre-stroke guard failed (paused/resized/session changed)")
            return false
        }
        return true
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val started = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null
        )
        if (!started) return false
        return deferred.await()
    }
}
