package com.autochess.engine

import com.autochess.chess.ChessGame
import com.autochess.chess.Move

data class EngineResult(
    val bestMove: Move,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val depth: Int = 0,
    val engineName: String = ""
)

interface ChessEngine {
    val name: String
    suspend fun initialize(): Boolean
    suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult?
    fun stopSearch()
    fun shutdown()
}
