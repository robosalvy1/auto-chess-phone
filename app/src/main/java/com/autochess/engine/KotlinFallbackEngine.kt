package com.autochess.engine

import com.autochess.chess.ChessGame
import com.autochess.chess.Move
import com.autochess.chess.Piece
import com.autochess.chess.PieceColor
import com.autochess.chess.PieceType
import com.autochess.chess.Square
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Pure-Kotlin iterative-deepening Alpha-Beta + Quiescence + PeSTO-style PST chess engine.
 * Used as an automatic zero-dependency fallback on non-arm64 devices / emulators and in JVM tests.
 */
class KotlinFallbackEngine : ChessEngine {
    override val name: String = "Built-in AlphaBeta Engine"

    private val stopFlag = AtomicBoolean(false)
    private var deadlineMs: Long = 0L
    private var nodes: Long = 0L

    companion object {
        private const val INF = 1_000_000
        private const val MATE_SCORE = 900_000

        // Middlegame Piece-Square Tables (from White's perspective: index 0 = a8 .. 63 = h1)
        private val PAWN_PST = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            50, 50, 50, 50, 50, 50, 50, 50,
            10, 10, 20, 30, 30, 20, 10, 10,
            5, 5, 10, 27, 27, 10, 5, 5,
            0, 0, 0, 24, 24, 0, 0, 0,
            5, -5, -10, 0, 0, -10, -5, 5,
            5, 10, 10, -20, -20, 10, 10, 5,
            0, 0, 0, 0, 0, 0, 0, 0
        )

        private val KNIGHT_PST = intArrayOf(
            -50, -40, -30, -30, -30, -30, -40, -50,
            -40, -20, 0, 0, 0, 0, -20, -40,
            -30, 0, 10, 15, 15, 10, 0, -30,
            -30, 5, 15, 20, 20, 15, 5, -30,
            -30, 0, 15, 20, 20, 15, 0, -30,
            -30, 5, 10, 15, 15, 10, 5, -30,
            -40, -20, 0, 5, 5, 0, -20, -40,
            -50, -40, -30, -30, -30, -30, -40, -50
        )

        private val BISHOP_PST = intArrayOf(
            -20, -10, -10, -10, -10, -10, -10, -20,
            -10, 0, 0, 0, 0, 0, 0, -10,
            -10, 0, 8, 12, 12, 8, 0, -10,
            -10, 6, 8, 12, 12, 8, 6, -10,
            -10, 0, 12, 12, 12, 12, 0, -10,
            -10, 10, 10, 10, 10, 10, 10, -10,
            -10, 6, 0, 0, 0, 0, 6, -10,
            -20, -10, -10, -10, -10, -10, -10, -20
        )

        private val ROOK_PST = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            5, 12, 12, 12, 12, 12, 12, 5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            0, 0, 0, 6, 6, 0, 0, 0
        )

        private val QUEEN_PST = intArrayOf(
            -20, -10, -10, -5, -5, -10, -10, -20,
            -10, 0, 0, 0, 0, 0, 0, -10,
            -10, 0, 5, 5, 5, 5, 0, -10,
            -5, 0, 5, 5, 5, 5, 0, -5,
            0, 0, 5, 5, 5, 5, 0, -5,
            -10, 5, 5, 5, 5, 5, 0, -10,
            -10, 0, 5, 0, 0, 0, 0, -10,
            -20, -10, -10, -5, -5, -10, -10, -20
        )

        private val KING_MG_PST = intArrayOf(
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -20, -30, -30, -40, -40, -30, -30, -20,
            -10, -20, -20, -20, -20, -20, -20, -10,
            20, 20, 0, 0, 0, 0, 20, 20,
            20, 30, 10, 0, 0, 10, 30, 20
        )

        private val KING_EG_PST = intArrayOf(
            -50, -40, -30, -20, -20, -30, -40, -50,
            -30, -20, -10, 0, 0, -10, -20, -30,
            -30, -10, 20, 30, 30, 20, -10, -30,
            -30, -10, 30, 40, 40, 30, -10, -30,
            -30, -10, 30, 40, 40, 30, -10, -30,
            -30, -10, 20, 30, 30, 20, -10, -30,
            -30, -30, 0, 0, 0, 0, -30, -30,
            -50, -30, -30, -30, -30, -30, -30, -50
        )
    }

    override suspend fun initialize(): Boolean = true

    override suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult? =
        withContext(Dispatchers.Default) {
            val legalMoves = game.generateLegalMoves()
            if (legalMoves.isEmpty()) return@withContext null
            if (legalMoves.size == 1) {
                return@withContext EngineResult(
                    bestMove = legalMoves[0],
                    scoreCp = 0,
                    depth = 1,
                    engineName = name
                )
            }

            stopFlag.set(false)
            deadlineMs = System.currentTimeMillis() + moveTimeMs.coerceIn(100, 10_000)
            nodes = 0L

            var bestMove = legalMoves[0]
            var bestScore = 0
            var completedDepth = 0

            val rootKey = game.positionKey()
            for (depth in 1..7) {
                var iterBest: Move? = null
                var iterBestScore = -INF
                var alpha = -INF
                val beta = INF

                val ordered = orderMoves(game, legalMoves, bestMove)
                for (move in ordered) {
                    val child = game.copy()
                    child.makeMove(move)
                    val searchPath = HashSet<String>(16).apply { add(rootKey) }
                    val score = -negamax(child, depth - 1, -beta, -alpha, 1, searchPath)
                    if (isTimeUp()) break
                    if (score > iterBestScore) {
                        iterBestScore = score
                        iterBest = move
                    }
                    if (score > alpha) alpha = score
                }

                if (isTimeUp()) break
                if (iterBest != null) {
                    bestMove = iterBest
                    bestScore = iterBestScore
                    completedDepth = depth
                    if (bestScore > MATE_SCORE - 100) break
                }
            }

            val mateIn = if (kotlin.math.abs(bestScore) > MATE_SCORE - 200) {
                val plies = MATE_SCORE - kotlin.math.abs(bestScore)
                val full = (plies + 1) / 2
                if (bestScore > 0) full else -full
            } else null

            EngineResult(
                bestMove = bestMove,
                scoreCp = if (mateIn == null) bestScore else null,
                mateIn = mateIn,
                depth = max(1, completedDepth),
                engineName = name
            )
        }

    override fun stopSearch() {
        stopFlag.set(true)
    }

    override fun shutdown() {
        stopFlag.set(true)
    }

    private fun isTimeUp(): Boolean {
        if (stopFlag.get()) return true
        if ((nodes and 511L) == 0L && System.currentTimeMillis() >= deadlineMs) {
            stopFlag.set(true)
            return true
        }
        return false
    }

    private fun negamax(
        game: ChessGame,
        depth: Int,
        alphaInit: Int,
        beta: Int,
        ply: Int,
        searchPathKeys: MutableSet<String>
    ): Int {
        nodes++
        if (isTimeUp()) return 0

        val legal = game.generateLegalMoves()
        if (legal.isEmpty()) {
            return if (game.isInCheck(game.sideToMove)) -MATE_SCORE + ply else 0
        }
        if (game.halfMoveClock >= 100) return 0
        val key = game.positionKey()
        // Game-history threefold repetition OR an in-search cycle along the current search branch
        if (ply > 0 && (game.isThreefoldRepetition() || key in searchPathKeys)) return 0

        if (depth <= 0) {
            return quiescence(game, alphaInit, beta, ply, 0, searchPathKeys)
        }

        searchPathKeys.add(key)
        var alpha = alphaInit
        try {
            val ordered = orderMoves(game, legal, null)
            for (move in ordered) {
                val child = game.copy()
                child.makeMove(move)
                val score = -negamax(child, depth - 1, -beta, -alpha, ply + 1, searchPathKeys)
                if (isTimeUp()) return 0
                if (score >= beta) return beta
                if (score > alpha) alpha = score
            }
        } finally {
            searchPathKeys.remove(key)
        }
        return alpha
    }

    private fun quiescence(
        game: ChessGame,
        alphaInit: Int,
        beta: Int,
        ply: Int,
        qPly: Int,
        searchPathKeys: MutableSet<String>
    ): Int {
        nodes++
        if (isTimeUp()) return 0

        val key = game.positionKey()
        if (game.halfMoveClock >= 100 || (ply > 0 && (game.isThreefoldRepetition() || key in searchPathKeys))) {
            return 0
        }

        val legal = game.generateLegalMoves()
        val inCheck = game.isInCheck(game.sideToMove)
        if (legal.isEmpty()) {
            return if (inCheck) -MATE_SCORE + ply else 0
        }

        var alpha = alphaInit
        if (!inCheck) {
            val standPat = evaluate(game)
            if (standPat >= beta) return beta
            alpha = max(alpha, standPat)
            if (qPly >= 4) return alpha
        } else if (qPly >= 6) {
            return evaluate(game)
        }

        searchPathKeys.add(key)
        try {
            // When in check, search ALL legal evasions (including quiet king/block moves);
            // otherwise search only captures and promotions.
            val candidates = if (inCheck) legal else legal.filter { it.isCapture || it.promotion != null }
            val ordered = orderMoves(game, candidates, null)
            for (move in ordered) {
                val child = game.copy()
                child.makeMove(move)
                val score = -quiescence(child, -beta, -alpha, ply + 1, qPly + 1, searchPathKeys)
                if (isTimeUp()) return 0
                if (score >= beta) return beta
                if (score > alpha) alpha = score
            }
        } finally {
            searchPathKeys.remove(key)
        }
        return alpha
    }

    private fun orderMoves(game: ChessGame, moves: List<Move>, pvMove: Move?): List<Move> {
        return moves.sortedByDescending { m ->
            when {
                pvMove != null && m.from == pvMove.from && m.to == pvMove.to && m.promotion == pvMove.promotion -> 100_000
                m.promotion != null -> 50_000 + m.promotion.valueCp
                m.isCapture -> {
                    val victim = Piece.typeOf(game.board[m.to])?.valueCp ?: 100
                    val attacker = Piece.typeOf(game.board[m.from])?.valueCp ?: 100
                    20_000 + victim * 10 - attacker
                }
                m.isCastleKingside || m.isCastleQueenside -> 1_000
                else -> 0
            }
        }
    }

    private fun evaluate(game: ChessGame): Int {
        var score = 0
        var nonPawnMaterial = 0
        val board = game.board

        for (sq in 0..63) {
            val p = board[sq]
            if (p == Piece.EMPTY) continue
            val t = Piece.typeOf(p) ?: continue
            if (t != PieceType.PAWN && t != PieceType.KING) {
                nonPawnMaterial += t.valueCp
            }
        }
        val isEndgame = nonPawnMaterial <= 2600

        for (sq in 0..63) {
            val p = board[sq]
            if (p == Piece.EMPTY) continue
            val isW = Piece.isWhite(p)
            val file = Square.fileOf(sq)
            val rank = Square.rankOf(sq)
            // PST row 0 = rank 8 for White, rank 1 for Black
            val pstIdx = if (isW) (7 - rank) * 8 + file else rank * 8 + file

            val valAndPst = when (Piece.typeOf(p)) {
                PieceType.PAWN -> 100 + PAWN_PST[pstIdx]
                PieceType.KNIGHT -> 320 + KNIGHT_PST[pstIdx]
                PieceType.BISHOP -> 335 + BISHOP_PST[pstIdx]
                PieceType.ROOK -> 500 + ROOK_PST[pstIdx]
                PieceType.QUEEN -> 900 + QUEEN_PST[pstIdx]
                PieceType.KING -> if (isEndgame) KING_EG_PST[pstIdx] else KING_MG_PST[pstIdx]
                null -> 0
            }
            score += if (isW) valAndPst else -valAndPst
        }

        return if (game.sideToMove == PieceColor.WHITE) score else -score
    }
}
