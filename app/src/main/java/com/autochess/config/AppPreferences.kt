package com.autochess.config

import android.content.Context
import android.content.SharedPreferences

enum class InputMode(val key: String, val label: String) {
    AUTO("auto", "Auto (Tap + Drag fallback)"),
    TAP_TAP("tap", "Tap-to-Move"),
    DRAG("drag", "Drag Piece");

    companion object {
        fun fromKey(key: String?): InputMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

class AppPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "auto_chess_prefs"
        private const val KEY_MASTER_ENABLED = "master_enabled"
        private const val KEY_ASK_ON_OPEN = "ask_on_open"
        private const val KEY_WATCH_LICHESS = "watch_lichess"
        private const val KEY_THINK_TIME_MS = "think_time_ms"
        private const val KEY_MOVE_DELAY_MS = "move_delay_ms"
        private const val KEY_INPUT_MODE = "input_mode"
        private const val KEY_SHOW_BOARD_LOCK = "show_board_lock"

        const val CHESS_COM_PACKAGE = "com.chess"
        val LICHESS_PACKAGES = setOf(
            "org.lichess.mobileapp",
            "org.lichess.mobileV2"
        )
    }

    var isMasterEnabled: Boolean
        get() = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MASTER_ENABLED, value).apply()

    var askOnChessAppOpen: Boolean
        get() = prefs.getBoolean(KEY_ASK_ON_OPEN, true)
        set(value) = prefs.edit().putBoolean(KEY_ASK_ON_OPEN, value).apply()

    var watchLichess: Boolean
        get() = prefs.getBoolean(KEY_WATCH_LICHESS, true)
        set(value) = prefs.edit().putBoolean(KEY_WATCH_LICHESS, value).apply()

    /** Engine thinking time in ms (default 450ms -> Stockfish 19 ~depth 18-22) */
    var thinkTimeMs: Int
        get() = prefs.getInt(KEY_THINK_TIME_MS, 450)
        set(value) = prefs.edit().putInt(KEY_THINK_TIME_MS, value.coerceIn(100, 3000)).apply()

    /** Brief visual delay before executing our move (ms) */
    var moveDelayMs: Int
        get() = prefs.getInt(KEY_MOVE_DELAY_MS, 250)
        set(value) = prefs.edit().putInt(KEY_MOVE_DELAY_MS, value.coerceIn(50, 1500)).apply()

    var inputMode: InputMode
        get() = InputMode.fromKey(prefs.getString(KEY_INPUT_MODE, InputMode.AUTO.key))
        set(value) = prefs.edit().putString(KEY_INPUT_MODE, value.key).apply()

    var showBoardLockIndicator: Boolean
        get() = prefs.getBoolean(KEY_SHOW_BOARD_LOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_BOARD_LOCK, value).apply()

    fun isWatchedChessPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (packageName == CHESS_COM_PACKAGE) return true
        if (watchLichess && packageName in LICHESS_PACKAGES) return true
        return false
    }

    fun appLabelForPackage(packageName: String?): String = when (packageName) {
        CHESS_COM_PACKAGE -> "Chess.com"
        in LICHESS_PACKAGES -> "Lichess"
        else -> "Chess App"
    }
}
