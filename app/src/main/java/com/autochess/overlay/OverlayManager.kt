package com.autochess.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.autochess.service.AutoPlayUiState
import com.autochess.service.HudTone
import com.autochess.vision.BoardRect

/**
 * Manages three lightweight WindowManager overlays:
 * 1. The Chess.com launch prompt ("Chess.com opened — Auto-play this game? [Yes] [Not Now]")
 * 2. The compact draggable floating HUD pill while playing (status + Pause/Resume + Stop)
 * 3. A brief non-touchable green outline flashing around the detected 8x8 board on game lock
 */
class OverlayManager(private val context: Context) {

    companion object {
        private const val TAG = "OverlayManager"
    }

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var promptView: View? = null
    private var hudView: View? = null
    private var hudDotView: View? = null
    private var hudStatusText: TextView? = null
    private var hudPauseBtn: TextView? = null
    private var boardHighlightView: View? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isPromptShowing(): Boolean = promptView != null
    fun isHudShowing(): Boolean = hudView != null

    fun showActivatePrompt(
        appName: String,
        onYes: () -> Unit,
        onNo: () -> Unit
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) {
                Log.w(TAG, "Cannot show prompt: SYSTEM_ALERT_WINDOW permission not granted")
                return@post
            }
            dismissPromptInternal()

            val card = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = roundedBg(Color.parseColor("#EE161B22"), dp(18), Color.parseColor("#3858A6FF"), dp(1))
                elevation = dp(10).toFloat()
            }

            val headerRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val iconBadge = TextView(appContext).apply {
                text = "♞"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(Color.parseColor("#58D68D"))
                gravity = Gravity.CENTER
                background = roundedBg(Color.parseColor("#2458D68D"), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    marginEnd = dp(10)
                }
            }

            val titleCol = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val title = TextView(appContext).apply {
                text = "Auto Chess Ready"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                paint.isFakeBoldText = true
            }

            val subtitle = TextView(appContext).apply {
                text = "$appName detected. Play automatically when your game starts?"
                setTextColor(Color.parseColor("#B0BAC6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }

            titleCol.addView(title)
            titleCol.addView(subtitle)
            headerRow.addView(iconBadge)
            headerRow.addView(titleCol)
            card.addView(headerRow)

            val buttonRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(12)
                }
            }

            val noBtn = TextView(appContext).apply {
                text = "Not Now"
                setTextColor(Color.parseColor("#C9D1D9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(9), dp(16), dp(9))
                background = roundedBg(Color.parseColor("#2A313C"), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    dismissPromptInternal()
                    onNo()
                }
            }

            val yesBtn = TextView(appContext).apply {
                text = "Yes, Auto-Play"
                setTextColor(Color.parseColor("#0B1610"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(9), dp(18), dp(9))
                background = roundedBg(Color.parseColor("#4ADE80"), dp(10))
                setOnClickListener {
                    dismissPromptInternal()
                    onYes()
                }
            }

            buttonRow.addView(noBtn)
            buttonRow.addView(yesBtn)
            card.addView(buttonRow)

            val widthPx = (appContext.resources.displayMetrics.widthPixels * 0.90f).toInt()
            val params = WindowManager.LayoutParams(
                widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(48)
            }

            try {
                windowManager.addView(card, params)
                promptView = card
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add prompt overlay", e)
            }
        }
    }

    fun dismissPrompt() {
        mainHandler.post { dismissPromptInternal() }
    }

    private fun dismissPromptInternal() {
        promptView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        promptView = null
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showHud(
        onTogglePause: () -> Unit,
        onStop: () -> Unit
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            if (hudView != null) return@post

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(42)
            }

            val pill = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(6), dp(8), dp(6))
                background = roundedBg(Color.parseColor("#E6141920"), dp(22), Color.parseColor("#44FFFFFF"), dp(1))
                elevation = dp(6).toFloat()
            }

            val dot = View(appContext).apply {
                background = roundedBg(Color.parseColor("#FBBF24"), dp(5))
                layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                    marginEnd = dp(7)
                }
            }

            val statusTv = TextView(appContext).apply {
                text = "Auto Chess • Watching"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                paint.isFakeBoldText = true
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
            }

            val pauseBtn = TextView(appContext).apply {
                text = "❚❚"
                setTextColor(Color.parseColor("#E5E7EB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = roundedBg(Color.parseColor("#2B3340"), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(5)
                }
                setOnClickListener { onTogglePause() }
            }

            val stopBtn = TextView(appContext).apply {
                text = "✕"
                setTextColor(Color.parseColor("#FCA5A5"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = roundedBg(Color.parseColor("#3B1D22"), dp(12))
                setOnClickListener { onStop() }
            }

            // Allow dragging the HUD pill anywhere outside the board
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            pill.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = startX + (event.rawX - touchX).toInt()
                        params.y = startY + (event.rawY - touchY).toInt()
                        try {
                            windowManager.updateViewLayout(pill, params)
                        } catch (_: Exception) {
                        }
                        true
                    }
                    else -> false
                }
            }

            pill.addView(dot)
            pill.addView(statusTv)
            pill.addView(pauseBtn)
            pill.addView(stopBtn)

            try {
                windowManager.addView(pill, params)
                hudView = pill
                hudDotView = dot
                hudStatusText = statusTv
                hudPauseBtn = pauseBtn
            } catch (e: Exception) {
                Log.e(TAG, "Failed to show HUD overlay", e)
            }
        }
    }

    fun updateHud(state: AutoPlayUiState) {
        mainHandler.post {
            val dotColor = when (state.tone) {
                HudTone.IDLE -> Color.parseColor("#9CA3AF")
                HudTone.WATCHING -> Color.parseColor("#FBBF24")
                HudTone.PLAYING -> Color.parseColor("#4ADE80")
                HudTone.THINKING -> Color.parseColor("#60A5FA")
                HudTone.PAUSED -> Color.parseColor("#94A3B8")
                HudTone.FINISHED -> Color.parseColor("#C084FC")
                HudTone.ERROR -> Color.parseColor("#F87171")
            }
            hudDotView?.background = roundedBg(dotColor, dp(5))
            hudStatusText?.text = if (state.detailText.isNotBlank()) {
                "${state.statusText} • ${state.detailText}"
            } else {
                state.statusText
            }
            hudPauseBtn?.text = if (state.paused) "▶" else "❚❚"
        }
    }

    fun hideHud() {
        mainHandler.post {
            hudView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            hudView = null
            hudDotView = null
            hudStatusText = null
            hudPauseBtn = null
        }
    }

    /**
     * Briefly flashes a crisp non-touchable green outline around the detected 8x8 board
     * so the user can visually confirm the lock is pixel-accurate.
     */
    fun flashBoardLock(rect: BoardRect, durationMs: Long = 1300L) {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            dismissBoardHighlightInternal()

            val outlineView = object : View(appContext) {
                private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = Color.parseColor("#CC4ADE80")
                    strokeWidth = dp(3).toFloat()
                }
                override fun onDraw(canvas: Canvas) {
                    val inset = strokePaint.strokeWidth / 2f
                    canvas.drawRect(RectF(inset, inset, width - inset, height - inset), strokePaint)
                }
            }

            // Android 12+ (API 31+) blocks touches passing through TYPE_APPLICATION_OVERLAY windows
            // whose window alpha exceeds InputManager.maximumObscuringOpacityForTouch (typically 0.8f).
            val safePassThroughAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val im = appContext.getSystemService(Context.INPUT_SERVICE) as? InputManager
                val maxOpacity = im?.maximumObscuringOpacityForTouch ?: 0.8f
                (maxOpacity - 0.05f).coerceIn(0.10f, 0.75f)
            } else {
                0.75f
            }

            val params = WindowManager.LayoutParams(
                rect.size,
                rect.size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = rect.left
                y = rect.top
                alpha = safePassThroughAlpha
            }

            try {
                windowManager.addView(outlineView, params)
                boardHighlightView = outlineView
                mainHandler.postDelayed({ dismissBoardHighlightInternal() }, durationMs)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to flash board lock", e)
            }
        }
    }

    fun dismissBoardHighlight() {
        mainHandler.post { dismissBoardHighlightInternal() }
    }

    private fun dismissBoardHighlightInternal() {
        boardHighlightView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        boardHighlightView = null
    }

    fun dismissAll() {
        mainHandler.post {
            dismissPromptInternal()
            dismissBoardHighlightInternal()
            hudView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            hudView = null
            hudDotView = null
            hudStatusText = null
            hudPauseBtn = null
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).toInt()

    private fun roundedBg(fillColor: Int, radiusPx: Int, strokeColor: Int = 0, strokeWidthPx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = radiusPx.toFloat()
            if (strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }
}
