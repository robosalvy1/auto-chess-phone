package com.autochess.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class HudTone {
    IDLE,
    WATCHING,
    PLAYING,
    THINKING,
    PAUSED,
    FINISHED,
    ERROR
}

data class AutoPlayUiState(
    val captureReady: Boolean = false,
    val autoPlayActive: Boolean = false,
    val paused: Boolean = false,
    val statusText: String = "Idle",
    val detailText: String = "",
    val tone: HudTone = HudTone.IDLE,
    val engineName: String = "Stockfish 19",
    val movesPlayed: Int = 0
)

/**
 * Shared live runtime state across AccessibilityService, ScreenCaptureService, OverlayManager, and MainActivity.
 */
object AutoPlayRuntime {
    private val _state = MutableStateFlow(AutoPlayUiState())
    val state: StateFlow<AutoPlayUiState> = _state.asStateFlow()

    @Volatile
    var isAwaitingProjectionConsent: Boolean = false

    @Volatile
    var currentForegroundPackage: String? = null

    fun update(transform: (AutoPlayUiState) -> AutoPlayUiState) {
        _state.value = transform(_state.value)
    }
}
