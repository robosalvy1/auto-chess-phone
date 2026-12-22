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
            // Re-check whether a system shade/IME/dialog just opened or closed over Chess.com
            val obscuredNow = hasObscuringSystemOrImeWindow()
            if (obscuredNow != systemOverlayObscuring) {
                systemOverlayObscuring = obscuredNow
                focusGenerationCounter.incrementAndGet()
            }
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return

        // Handle transient system UI (Quick Settings, notification shade, permission dialog, keyboard):
        // Do NOT reset the user's Chess.com session visit, BUT DO immediately block gestures!
        if (pkg in TRANSIENT_OVERLAY_PACKAGES) {
            systemOverlayObscuring = true
            focusGenerationCounter.incrementAndGet()
            return
        }

        // Do not treat our own transparent MediaProjection dialog as leaving Chess.com,
        // but DO mark gestures blocked while the consent dialog is visible.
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
            systemOverlayObscuring = hasObscuringSystemOrImeWindow()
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
     * - No System UI shade (Quick Settings / Notifications / Permission dialog) or IME is open
     * - Interactive window inspection confirms no active/focused system or foreign app window
     */
    fun isChessAppInForeground(): Boolean {
        if (!inChessAppSession || systemOverlayObscuring) return false
        if (AutoPlayRuntime.isAwaitingProjectionConsent) return false
        val pkg = AutoPlayRuntime.currentForegroundPackage
        if (!prefs.isWatchedChessPackage(pkg)) return false
        if (hasObscuringSystemOrImeWindow()) return false
        return true
    }

    private fun hasObscuringSystemOrImeWindow(): Boolean {
        val winList = try {
            windows
        } catch (_: Exception) {
            return false
        } ?: return false

        var focusedNonChess = false
        for (w in winList) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> return true
                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    // Quick Settings, notification shade, volume/power menus, or permission dialogs
                    // report TYPE_SYSTEM with focus or active state.
                    if (w.isFocused || w.isActive) return true
                }
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (w.isFocused && w.isActive) {
                        val titlePkg = w.root?.packageName?.toString()
                        if (titlePkg != null && titlePkg != packageName && !prefs.isWatchedChessPackage(titlePkg)) {
                            focusedNonChess = true
                        }
                    }
                }
            }
        }
        return focusedNonChess
    }

    /**
     * Dispatches a single tap at (x, y). Always verifies a chess app is actively focused and
     * (when provided) matches [expectedFocusGen] so focus changes during search abort dispatch.
     */
    suspend fun tap(
        x: Float,
        y: Float,
        durationMs: Long = 45L,
        expectedFocusGen: Long? = null
    ): Boolean {
        if (!isChessAppInForeground()) {
            Log.w(TAG, "Refusing tap: chess app not safely in foreground (${AutoPlayRuntime.currentForegroundPackage})")
            return false
        }
        if (expectedFocusGen != null && focusGenerationCounter.get() != expectedFocusGen) {
            Log.w(TAG, "Refusing tap: window focus changed during move preparation")
            return false
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    /**
     * Performs a tap-from then tap-to chess move, re-verifying focus before BOTH taps.
     */
    suspend fun performTapMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        betweenTapDelayMs: Long = 110L,
        expectedFocusGen: Long? = null
    ): Boolean {
        if (!tap(fromX, fromY, expectedFocusGen = expectedFocusGen)) return false
        delay(betweenTapDelayMs)
        return tap(toX, toY, expectedFocusGen = expectedFocusGen)
    }

    /**
     * Performs a smooth drag move from (fromX, fromY) to (toX, toY).
     */
    suspend fun performDragMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        durationMs: Long = 220L,
        expectedFocusGen: Long? = null
    ): Boolean {
        if (!isChessAppInForeground()) {
            Log.w(TAG, "Refusing drag: chess app not safely in foreground (${AutoPlayRuntime.currentForegroundPackage})")
            return false
        }
        if (expectedFocusGen != null && focusGenerationCounter.get() != expectedFocusGen) {
            Log.w(TAG, "Refusing drag: window focus changed during move preparation")
            return false
        }
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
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
