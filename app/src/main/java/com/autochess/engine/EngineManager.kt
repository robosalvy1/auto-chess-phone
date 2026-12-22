package com.autochess.engine

import android.content.Context
import android.util.Log
import com.autochess.chess.ChessGame

/**
 * Selects Stockfish 19 (native ARM64 binary) whenever available,
 * seamlessly falling back to KotlinFallbackEngine if Stockfish cannot run on the device ABI.
 */
class EngineManager(context: Context) : ChessEngine {
    companion object {
        private const val TAG = "EngineManager"
    }

    private val stockfish = StockfishUciEngine(context.applicationContext)
    private val fallback = KotlinFallbackEngine()
    private var active: ChessEngine = fallback

    override val name: String get() = active.name

    override suspend fun initialize(): Boolean {
        if (stockfish.isAvailable() && stockfish.initialize()) {
            active = stockfish
            Log.i(TAG, "Using native engine: ${stockfish.name}")
            return true
        }
        Log.w(TAG, "Native Stockfish unavailable on this ABI, using ${fallback.name}")
        active = fallback
        return fallback.initialize()
    }

    override suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult? {
        val result = active.findBestMove(game, moveTimeMs)
        if (result != null) return result

        // If Stockfish failed mid-game, automatically recover with fallback so we NEVER freeze
        if (active === stockfish) {
            Log.w(TAG, "Stockfish returned null; retrying with fallback engine")
            return fallback.findBestMove(game, moveTimeMs.coerceAtMost(800))
        }
        return null
    }

    override fun stopSearch() {
        stockfish.stopSearch()
        fallback.stopSearch()
    }

    override fun shutdown() {
        stockfish.shutdown()
        fallback.shutdown()
    }
}
