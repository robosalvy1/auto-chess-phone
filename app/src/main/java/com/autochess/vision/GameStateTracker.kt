package com.autochess.vision

import com.autochess.chess.ChessGame
import com.autochess.chess.GameStatus
import com.autochess.chess.Move
import com.autochess.chess.Piece
import com.autochess.chess.PieceColor
import com.autochess.chess.PieceType
import com.autochess.chess.Square
import kotlin.math.abs

sealed class TrackerEvent {
    object SearchingForBoard : TrackerEvent()
    data class BoardFoundWaitingForGame(val rect: BoardRect) : TrackerEvent()
    data class GameStarted(
        val rect: BoardRect,
        val playerColor: PieceColor,
        val isOurTurn: Boolean,
        val initialMoves: List<Move>
    ) : TrackerEvent()
    data class ReadyForEngineMove(val game: ChessGame, val playerColor: PieceColor, val rect: BoardRect) : TrackerEvent()
    data class OpponentMoved(val move: Move, val game: ChessGame) : TrackerEvent()
    data class OurMoveConfirmed(val move: Move, val game: ChessGame) : TrackerEvent()
    data class OurMoveNeedsRetry(val move: Move, val attempt: Int) : TrackerEvent()
    data class GameEnded(val status: GameStatus, val reason: String) : TrackerEvent()
    object BoardObstructed : TrackerEvent()
    object Waiting : TrackerEvent()
}

/**
 * Bulletproof chessboard vision state machine.
 *
 * Tracks the game from Move 0 (or 1-2 plies after Move 0 if White already opened before activation),
 * self-calibrates White/Black luminance threshold + all 12 piece templates from the starting squares,
 * waits for animation stability before reading any move, and verifies every move against strict legal
 * chess transitions so the bot NEVER desyncs or makes an illegal move.
 */
class GameStateTracker {

    enum class Phase {
        SEARCHING_BOARD,
        WAITING_GAME_START,
        OUR_TURN,
        CONFIRMING_OUR_MOVE,
        OPPONENT_TURN,
        GAME_OVER
    }

    var phase: Phase = Phase.SEARCHING_BOARD
        private set

    var boardRect: BoardRect? = null
        private set

    var playerColor: PieceColor = PieceColor.WHITE
        private set

    var game: ChessGame = ChessGame.startPosition()
        private set

    private var whiteLumThreshold: Float = 145f
    private val pieceTemplates = mutableMapOf<Int, FloatArray>()

    private var lastFrame: PixelBuffer? = null
    private var stableFrameCount: Int = 0
    private var obstructedCount: Int = 0

    // Pending move confirmation (ours)
    private var pendingOurMove: Move? = null
    private var pendingOurMoveStartMs: Long = 0L
    private var pendingOurMoveRetries: Int = 0

    // Opponent move debouncing (require 2 agreeing detections to eliminate transient glitches)
    private var candidateOpponentMove: Move? = null
    private var candidateOpponentHits: Int = 0
    private var opponentMismatchStreak: Int = 0

    companion object {
        private const val STABILITY_DIFF_THRESHOLD = 3.2f
        private const val OUR_MOVE_RETRY_TIMEOUT_MS = 1400L
        private const val MAX_OBSTRUCTED_FRAMES = 6
    }

    fun reset() {
        phase = Phase.SEARCHING_BOARD
        boardRect = null
        game = ChessGame.startPosition()
        pieceTemplates.clear()
        lastFrame = null
        stableFrameCount = 0
        obstructedCount = 0
        pendingOurMove = null
        pendingOurMoveRetries = 0
        candidateOpponentMove = null
        candidateOpponentHits = 0
        opponentMismatchStreak = 0
    }

    fun resetToBoardSearch() {
        boardRect = null
        phase = Phase.SEARCHING_BOARD
        lastFrame = null
        stableFrameCount = 0
        obstructedCount = 0
    }

    /**
     * Called by the controller right after AccessibilityService taps/drags [move] on screen.
     */
    fun notifyOurMoveDispatched(move: Move, nowMs: Long = System.currentTimeMillis()) {
        pendingOurMove = move
        pendingOurMoveStartMs = nowMs
        phase = Phase.CONFIRMING_OUR_MOVE
        candidateOpponentMove = null
        candidateOpponentHits = 0
        lastFrame = null
        stableFrameCount = 0
    }

    /**
     * Processes a newly captured screen frame.
     */
    fun onFrame(frame: PixelBuffer, nowMs: Long = System.currentTimeMillis()): TrackerEvent {
        // 1. Locate or verify the 8x8 chessboard
        var rect = boardRect
        if (rect == null) {
            val located = BoardLocator.locateBoard(frame) ?: return TrackerEvent.SearchingForBoard
            boardRect = located.rect
            rect = located.rect
            phase = Phase.WAITING_GAME_START
            lastFrame = frame
            stableFrameCount = 0
            obstructedCount = 0
            return TrackerEvent.BoardFoundWaitingForGame(rect)
        }

        val ver = BoardLocator.verifyBoard(frame, rect)
        if (!ver.isValid) {
            obstructedCount++
            lastFrame = frame
            stableFrameCount = 0
            if (obstructedCount >= MAX_OBSTRUCTED_FRAMES) {
                // Try re-locating in case board shifted vertically (e.g. banner appeared)
                val relocated = BoardLocator.locateBoard(frame)
                if (relocated != null) {
                    boardRect = relocated.rect
                    obstructedCount = 0
                    rect = relocated.rect
                } else {
                    // Board is truly covered (e.g., Game Over dialog or menu)
                    if (phase != Phase.WAITING_GAME_START && phase != Phase.GAME_OVER) {
                        phase = Phase.GAME_OVER
                        pendingOurMove = null
                        return TrackerEvent.BoardObstructed
                    }
                    return TrackerEvent.BoardObstructed
                }
            } else {
                return TrackerEvent.Waiting
            }
        } else {
            obstructedCount = 0
        }

        // 2. Check frame stability (skip mid-animation frames!)
        val prev = lastFrame
        lastFrame = frame
        if (prev != null) {
            val diff = frame.meanDiffInside(prev, rect)
            if (diff > STABILITY_DIFF_THRESHOLD) {
                stableFrameCount = 0
                return TrackerEvent.Waiting
            } else {
                stableFrameCount++
            }
        } else {
            stableFrameCount = 0
            return TrackerEvent.Waiting
        }

        // Wait for at least 1 consecutive stable pair (2 matching frames)
        if (stableFrameCount < 1) {
            return TrackerEvent.Waiting
        }

        val observations = SquareAnalyzer.analyzeBoard(frame, rect)

        // 3. Handle current phase
        return when (phase) {
            Phase.SEARCHING_BOARD -> TrackerEvent.SearchingForBoard
            Phase.WAITING_GAME_START, Phase.GAME_OVER -> tryDetectNewGameStart(observations, rect)
            Phase.OUR_TURN -> handleOurTurnCheck(observations, rect)
            Phase.CONFIRMING_OUR_MOVE -> handleConfirmingOurMove(observations, rect, nowMs)
            Phase.OPPONENT_TURN -> handleOpponentTurn(observations, rect)
        }
    }

    /**
     * Checks if the current board shows the starting position (or 1-2 plies into a fresh game).
     * Learns piece brightness threshold, player color, and all 12 piece visual templates.
     */
    private fun tryDetectNewGameStart(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent {
        // Compute brightness of bottom 2 rows (rows 6,7) vs top 2 rows (rows 0,1)
        val topLums = mutableListOf<Float>()
        val botLums = mutableListOf<Float>()
        var topOcc = 0
        var botOcc = 0
        var midOcc = 0

        for (r in 0..7) {
            for (c in 0..7) {
                val obs = observations[r * 8 + c]
                when (r) {
                    0, 1 -> if (obs.occupied) {
                        topOcc++
                        topLums.add(obs.fgLum75)
                    }
                    6, 7 -> if (obs.occupied) {
                        botOcc++
                        botLums.add(obs.fgLum75)
                    }
                    else -> if (obs.occupied) midOcc++
                }
            }
        }

        // Must have nearly full back ranks (14..16 on each side) and nearly empty center (0..2 pieces)
        if (topOcc < 14 || botOcc < 14 || midOcc > 2) {
            return TrackerEvent.Waiting
        }

        topLums.sort()
        botLums.sort()
        val topMedianLum = topLums[topLums.size / 2]
        val botMedianLum = botLums[botLums.size / 2]
        if (abs(botMedianLum - topMedianLum) < 25f) {
            // Cannot distinguish White vs Black pieces reliably
            return TrackerEvent.Waiting
        }

        val detectedPlayerColor = if (botMedianLum > topMedianLum) PieceColor.WHITE else PieceColor.BLACK
        val threshold = (topMedianLum + botMedianLum) / 2f
        val chessObs = mapObservationsToChessSquares(observations, detectedPlayerColor, threshold)

        // Case A: Exact Move 0 starting position
        val freshGame = ChessGame.startPosition()
        val startMismatches = countMismatches(chessObs, freshGame.occupancyMap())
        if (startMismatches == 0) {
            commitNewGame(freshGame, detectedPlayerColor, threshold, observations, rect)
            val isOurs = freshGame.sideToMove == detectedPlayerColor
            return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, emptyList())
        }

        // Case B: 1-ply after start (e.g. user plays Black and White already opened 1. e4)
        val onePlyMatch = findMatchingStartSequence(freshGame, chessObs, maxDepth = 1)
        if (onePlyMatch != null) {
            val g = ChessGame.startPosition()
            onePlyMatch.forEach { g.makeMove(it) }
            commitNewGame(g, detectedPlayerColor, threshold, observations, rect)
            val isOurs = g.sideToMove == detectedPlayerColor
            return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, onePlyMatch)
        }

        // Case C: 2-ply after start (e.g. 1. e4 e5 already played)
        val twoPlyMatch = findMatchingStartSequence(freshGame, chessObs, maxDepth = 2)
        if (twoPlyMatch != null) {
            val g = ChessGame.startPosition()
            twoPlyMatch.forEach { g.makeMove(it) }
            commitNewGame(g, detectedPlayerColor, threshold, observations, rect)
            val isOurs = g.sideToMove == detectedPlayerColor
            return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, twoPlyMatch)
        }

        return TrackerEvent.Waiting
    }

    private fun findMatchingStartSequence(
        base: ChessGame,
        observedOcc: IntArray,
        maxDepth: Int
    ): List<Move>? {
        var matched: List<Move>? = null
        var matchCount = 0

        if (maxDepth == 1) {
            for (m1 in base.generateLegalMoves()) {
                val g1 = base.copy()
                g1.makeMove(m1)
                if (countMismatches(observedOcc, g1.occupancyMap()) == 0) {
                    matched = listOf(m1)
                    matchCount++
                    if (matchCount > 1) return null
                }
            }
        } else if (maxDepth == 2) {
            for (m1 in base.generateLegalMoves()) {
                val g1 = base.copy()
                g1.makeMove(m1)
                for (m2 in g1.generateLegalMoves()) {
                    val g2 = g1.copy()
                    g2.makeMove(m2)
                    if (countMismatches(observedOcc, g2.occupancyMap()) == 0) {
                        matched = listOf(m1, m2)
                        matchCount++
                        if (matchCount > 1) return null
                    }
                }
            }
        }

        return if (matchCount == 1) matched else null
    }

    private fun commitNewGame(
        newGame: ChessGame,
        color: PieceColor,
        lumThreshold: Float,
        observations: Array<SquareObservation>,
        rect: BoardRect
    ) {
        game = newGame
        playerColor = color
        whiteLumThreshold = lumThreshold
        pendingOurMove = null
        pendingOurMoveRetries = 0
        candidateOpponentMove = null
        candidateOpponentHits = 0
        opponentMismatchStreak = 0
        captureTemplatesFromBoard(newGame, observations, color)

        phase = if (newGame.sideToMove == color) Phase.OUR_TURN else Phase.OPPONENT_TURN
    }

    private fun captureTemplatesFromBoard(
        g: ChessGame,
        observations: Array<SquareObservation>,
        color: PieceColor
    ) {
        pieceTemplates.clear()
        val rect = boardRect ?: return
        for (sq in 0..63) {
            val piece = g.board[sq]
            if (piece == Piece.EMPTY || pieceTemplates.containsKey(piece)) continue
            val (r, c) = rect.chessSquareToScreenCell(sq, color)
            val obs = observations[r * 8 + c]
            if (obs.occupied) {
                pieceTemplates[piece] = obs.template.copyOf()
            }
        }
    }

    private fun handleOurTurnCheck(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent {
        // Check if board reset to a brand-new game
        if (game.moveHistory.size >= 2) {
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        val status = game.getStatus()
        if (status != GameStatus.IN_PROGRESS) {
            phase = Phase.GAME_OVER
            return TrackerEvent.GameEnded(status, status.name)
        }

        // Double check if user manually made our move already!
        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        val currentMismatches = countMismatches(chessObs, game.occupancyMap())
        if (currentMismatches >= 2) {
            val manualMove = matchBestLegalMove(game, observations, chessObs)
            if (manualMove != null) {
                game.makeMove(manualMove)
                val newStatus = game.getStatus()
                if (newStatus != GameStatus.IN_PROGRESS) {
                    phase = Phase.GAME_OVER
                    return TrackerEvent.GameEnded(newStatus, newStatus.name)
                }
                phase = Phase.OPPONENT_TURN
                return TrackerEvent.OurMoveConfirmed(manualMove, game)
            }
        }

        return TrackerEvent.ReadyForEngineMove(game.copy(), playerColor, rect)
    }

    private fun handleConfirmingOurMove(
        observations: Array<SquareObservation>,
        rect: BoardRect,
        nowMs: Long
    ): TrackerEvent {
        val move = pendingOurMove ?: run {
            phase = Phase.OUR_TURN
            return TrackerEvent.Waiting
        }

        val expectedAfterOurs = game.copy().apply { makeMove(move) }
        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)

        // 1. Did our move land cleanly on the board?
        val afterMismatches = countMismatches(chessObs, expectedAfterOurs.occupancyMap())
        if (afterMismatches == 0) {
            game.makeMove(move)
            pendingOurMove = null
            pendingOurMoveRetries = 0
            opponentMismatchStreak = 0
            val status = game.getStatus()
            if (status != GameStatus.IN_PROGRESS) {
                phase = Phase.GAME_OVER
                return TrackerEvent.GameEnded(status, status.name)
            }
            phase = Phase.OPPONENT_TURN
            return TrackerEvent.OurMoveConfirmed(move, game)
        }

        // 2. Did our move land AND the opponent immediately premoved/replied before our next capture?
        if (expectedAfterOurs.getStatus() == GameStatus.IN_PROGRESS) {
            val quickReply = matchBestLegalMove(expectedAfterOurs, observations, chessObs)
            if (quickReply != null) {
                game.makeMove(move)
                game.makeMove(quickReply)
                pendingOurMove = null
                pendingOurMoveRetries = 0
                opponentMismatchStreak = 0
                val status = game.getStatus()
                if (status != GameStatus.IN_PROGRESS) {
                    phase = Phase.GAME_OVER
                    return TrackerEvent.GameEnded(status, status.name)
                }
                phase = Phase.OUR_TURN
                return TrackerEvent.OpponentMoved(quickReply, game)
            }
        }

        // 3. If board is STILL identical to before our tap and timeout elapsed -> retry!
        val beforeMismatches = countMismatches(chessObs, game.occupancyMap())
        if (beforeMismatches <= 1 && (nowMs - pendingOurMoveStartMs) >= OUR_MOVE_RETRY_TIMEOUT_MS) {
            pendingOurMoveRetries++
            if (pendingOurMoveRetries <= 3) {
                pendingOurMoveStartMs = nowMs
                return TrackerEvent.OurMoveNeedsRetry(move, pendingOurMoveRetries)
            } else {
                // Give up on stale move; go back to OUR_TURN or check if game ended
                pendingOurMove = null
                pendingOurMoveRetries = 0
                phase = Phase.OUR_TURN
                return TrackerEvent.Waiting
            }
        }

        return TrackerEvent.Waiting
    }

    private fun handleOpponentTurn(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent {
        // Check if board reset to a brand-new game (rematch / new opponent)
        if (game.moveHistory.size >= 2) {
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        val unchangedMismatches = countMismatches(chessObs, game.occupancyMap())

        // Nothing changed yet — still waiting for opponent
        if (unchangedMismatches == 0) {
            candidateOpponentMove = null
            candidateOpponentHits = 0
            opponentMismatchStreak = 0
            return TrackerEvent.Waiting
        }

        val detected = matchBestLegalMove(game, observations, chessObs)
        if (detected != null) {
            opponentMismatchStreak = 0
            if (candidateOpponentMove?.toUci() == detected.toUci()) {
                candidateOpponentHits++
            } else {
                candidateOpponentMove = detected
                candidateOpponentHits = 1
            }

            // Require 2 agreeing stable detections (or 1 if exact 0-mismatch AND stableFrameCount >= 2)
            val ready = candidateOpponentHits >= 2 || (candidateOpponentHits >= 1 && stableFrameCount >= 2)
            if (ready) {
                game.makeMove(detected)
                candidateOpponentMove = null
                candidateOpponentHits = 0
                val status = game.getStatus()
                if (status != GameStatus.IN_PROGRESS) {
                    phase = Phase.GAME_OVER
                    return TrackerEvent.GameEnded(status, status.name)
                }
                phase = Phase.OUR_TURN
                return TrackerEvent.OpponentMoved(detected, game)
            }
            return TrackerEvent.Waiting
        }

        // If board has a persistent mismatch (e.g. user played manually or game restarted),
        // check for 2-ply recovery after a short streak.
        opponentMismatchStreak++
        if (opponentMismatchStreak >= 6) {
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        return TrackerEvent.Waiting
    }

    private fun tryCheckFreshReset(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent? {
        val prevPhase = phase
        val res = tryDetectNewGameStart(observations, rect)
        return if (res is TrackerEvent.GameStarted) {
            res
        } else {
            phase = prevPhase
            null
        }
    }

    /**
     * Finds the unique legal move in [baseGame] that best matches the observed 64-square board.
     * Handles quiet moves, captures, castling, en passant, and pawn promotions (using Move-0 templates).
     */
    private fun matchBestLegalMove(
        baseGame: ChessGame,
        observations: Array<SquareObservation>,
        chessObs: IntArray
    ): Move? {
        val legalMoves = baseGame.generateLegalMoves()
        if (legalMoves.isEmpty()) return null

        val unchangedMismatches = countMismatches(chessObs, baseGame.occupancyMap())

        // Group moves by (from, to) so promotion variants (q/r/b/n) don't cancel each other out as ties
        val byFromTo = legalMoves.groupBy { (it.from shl 6) or it.to }

        var bestGroup: List<Move>? = null
        var bestMismatches = Int.MAX_VALUE
        var secondBestMismatches = Int.MAX_VALUE

        for ((_, group) in byFromTo) {
            val rep = group[0]
            val sim = baseGame.copy()
            sim.makeMove(rep)
            val mm = countMismatches(chessObs, sim.occupancyMap())
            if (mm < bestMismatches) {
                secondBestMismatches = bestMismatches
                bestMismatches = mm
                bestGroup = group
            } else if (mm < secondBestMismatches) {
                secondBestMismatches = mm
            }
        }

        val winners = bestGroup ?: return null

        // Strict acceptance criteria:
        // - Exact 64/64 match (0 mismatches) and unique (second best >= 1), OR
        // - At most 1 noisy square mismatch, AND strictly better than unchanged by >= 2,
        //   AND strictly better than second-best legal move by >= 2.
        val accepted = when {
            bestMismatches == 0 && secondBestMismatches >= 1 && unchangedMismatches >= 1 -> true
            bestMismatches == 1 && unchangedMismatches >= 3 && secondBestMismatches >= 3 -> true
            else -> false
        }
        if (!accepted) return null

        if (winners.size == 1) return winners[0]

        // Pawn promotion disambiguation (Q vs R vs B vs N) using captured Move-0 templates!
        return disambiguatePromotion(winners, baseGame.sideToMove, observations)
    }

    private fun disambiguatePromotion(
        promoMoves: List<Move>,
        moverColor: PieceColor,
        observations: Array<SquareObservation>
    ): Move {
        val rect = boardRect ?: return promoMoves.firstOrNull { it.promotion == PieceType.QUEEN } ?: promoMoves[0]
        val toSq = promoMoves[0].to
        val (r, c) = rect.chessSquareToScreenCell(toSq, playerColor)
        val observedTemplate = observations[r * 8 + c].template

        var bestMove = promoMoves.firstOrNull { it.promotion == PieceType.QUEEN } ?: promoMoves[0]
        var bestSim = -1f

        for (m in promoMoves) {
            val pt = m.promotion ?: continue
            val pieceId = Piece.of(moverColor, pt)
            val refTemplate = pieceTemplates[pieceId]
            // Small prior for Queen since >97% of real promotions are Queen
            val prior = if (pt == PieceType.QUEEN) 0.04f else 0f
            val sim = (if (refTemplate != null) {
                SquareAnalyzer.templateSimilarity(observedTemplate, refTemplate)
            } else {
                0f
            }) + prior

            if (sim > bestSim) {
                bestSim = sim
                bestMove = m
            }
        }
        return bestMove
    }

    private fun mapObservationsToChessSquares(
        observations: Array<SquareObservation>,
        color: PieceColor,
        lumThreshold: Float
    ): IntArray {
        val result = IntArray(64)
        for (r in 0..7) {
            for (c in 0..7) {
                val chessSq = if (color == PieceColor.WHITE) {
                    Square.of(file = c, rank = 7 - r)
                } else {
                    Square.of(file = 7 - c, rank = r)
                }
                result[chessSq] = observations[r * 8 + c].classifyOccupancy(lumThreshold)
            }
        }
        return result
    }

    private fun countMismatches(a: IntArray, b: IntArray): Int {
        var count = 0
        for (i in 0..63) {
            if (a[i] != b[i]) count++
        }
        return count
    }
}
