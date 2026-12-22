package com.autochess.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.autochess.config.AppPreferences
import com.autochess.overlay.OverlayManager
import com.autochess.ui.ProjectionPermissionActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/**
 * Watches for Chess.com (and optionally Lichess) opening on the user's phone,
 * pops up the "Play this game automatically?" overlay prompt, and dispatches
 * verified board touch gestures when auto-play is active.
 */
class AutoChessAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AutoChessA11y"

        @Volatile
        var instance: AutoChessAccessibilityService? = null
            private set

        private val TRANSIENT_SYSTEM_PACKAGES = setOf(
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

    private var inChessApp = false
    private var dismissedForCurrentVisit = false
    private var lastChessPackage: String? = null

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
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg in TRANSIENT_SYSTEM_PACKAGES) return

        // Do not treat our own transparent MediaProjection permission dialog as "leaving Chess.com"
        if (pkg == packageName && AutoPlayRuntime.isAwaitingProjectionConsent) {
            return
        }

        AutoPlayRuntime.currentForegroundPackage = pkg
        val isChess = prefs.isWatchedChessPackage(pkg)

        if (isChess) {
            lastChessPackage = pkg
            val justEntered = !inChessApp
            inChessApp = true

            if (justEntered) {
                onEnteredChessApp(pkg)
            }
        } else {
            if (inChessApp) {
                inChessApp = false
                dismissedForCurrentVisit = false
                onLeftChessApp()
            }
        }
    }

    private fun onEnteredChessApp(pkg: String) {
        if (!prefs.isMasterEnabled) return

        val state = AutoPlayRuntime.state.value
        if (state.autoPlayActive) {
            // Auto-play was already active and auto-paused when user briefly switched apps -> resume!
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
            // User turned off "Ask on open" and already pre-armed capture -> start immediately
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

    fun isChessAppInForeground(): Boolean {
        val pkg = AutoPlayRuntime.currentForegroundPackage
        return inChessApp && prefs.isWatchedChessPackage(pkg)
    }

    /**
     * Dispatches a single tap at (x, y). Always verifies a chess app is in foreground first.
     */
    suspend fun tap(x: Float, y: Float, durationMs: Long = 45L): Boolean {
        if (!isChessAppInForeground()) {
            Log.w(TAG, "Refusing tap: chess app not in foreground (${AutoPlayRuntime.currentForegroundPackage})")
            return false
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    /**
     * Performs a reliable tap-from then tap-to chess move.
     */
    suspend fun performTapMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        betweenTapDelayMs: Long = 110L
    ): Boolean {
        if (!tap(fromX, fromY)) return false
        delay(betweenTapDelayMs)
        return tap(toX, toY)
    }

    /**
     * Performs a smooth drag move from (fromX, fromY) to (toX, toY).
     */
    suspend fun performDragMove(
        fromX: Float, fromY: Float,
        toX: Float, toY: Float,
        durationMs: Long = 220L
    ): Boolean {
        if (!isChessAppInForeground()) {
            Log.w(TAG, "Refusing drag: chess app not in foreground (${AutoPlayRuntime.currentForegroundPackage})")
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
