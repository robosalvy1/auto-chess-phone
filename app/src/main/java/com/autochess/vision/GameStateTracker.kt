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
    data class OurMoveNeedsRetry(val move: Move, val attempt: Int, val rect: BoardRect) : TrackerEvent()
    data class GameEnded(val status: GameStatus, val reason: String) : TrackerEvent()
    object BoardObstructed : TrackerEvent()
    object ResyncRequired : TrackerEvent()
    object Waiting : TrackerEvent()
}

/**
 * Bulletproof chessboard vision state machine.
 *
 * Tracks the game from Move 0 (or 1-2 plies after Move 0 if White already opened before activation),
 * self-calibrates White/Black luminance threshold + all 12 piece templates from the starting squares,
 * preserves live games across rotation/resize board relocations, waits for animation stability,
 * verifies every move (including promoted piece identity) against strict legal transitions, and
 * enforces monotonic hard confirmation deadlines that always take precedence over retries.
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
    private var relocatingLiveGame: Boolean = false

    // Pending move confirmation (ours) using strictly monotonic timestamps
    private var pendingOurMove: Move? = null
    private var pendingOurMoveFirstDispatchedMs: Long = 0L
    private var pendingOurMoveLastAttemptMs: Long = 0L
    private var pendingOurMoveRetries: Int = 0

    // Opponent move debouncing
    private var candidateOpponentMove: Move? = null
    private var candidateOpponentHits: Int = 0
    private var opponentMismatchStreak: Int = 0

    companion object {
        private const val STABILITY_DIFF_THRESHOLD = 3.2f
        private const val OUR_MOVE_RETRY_TIMEOUT_MS = 1400L
        const val OUR_MOVE_HARD_TIMEOUT_MS = 4500L
        private const val MAX_OBSTRUCTED_FRAMES = 6

        fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L
    }

    fun reset() {
        phase = Phase.SEARCHING_BOARD
        boardRect = null
        game = ChessGame.startPosition()
        pieceTemplates.clear()
        lastFrame = null
        stableFrameCount = 0
        obstructedCount = 0
        relocatingLiveGame = false
        clearPendingOurMove()
        candidateOpponentMove = null
        candidateOpponentHits = 0
        opponentMismatchStreak = 0
    }

    /**
     * Invalidates only the screen board rectangle (e.g. after device rotation or display resize)
     * while preserving an active mid-game [ChessGame] so auto-play resumes cleanly once the board
     * is reacquired at its new coordinates.
     */
    fun invalidateBoardGeometryForRelocation() {
        val hadLiveGame = phase == Phase.OUR_TURN ||
            phase == Phase.CONFIRMING_OUR_MOVE ||
            phase == Phase.OPPONENT_TURN
        boardRect = null
        lastFrame = null
        stableFrameCount = 0
        obstructedCount = 0
        clearPendingOurMove()
        candidateOpponentMove = null
        candidateOpponentHits = 0
        // Preserve relocatingLiveGame across back-to-back invalidations (e.g., rotation + content resize)
        relocatingLiveGame = relocatingLiveGame || hadLiveGame
        phase = Phase.SEARCHING_BOARD
    }

    /**
     * Returns true if no confirmation is active or the pending confirmation has reached
     * its monotonic hard deadline. Used by retry stroke guards to prevent late taps.
     */
    fun isPendingConfirmationExpired(nowMs: Long = monotonicNowMs()): Boolean {
        if (phase != Phase.CONFIRMING_OUR_MOVE || pendingOurMove == null) return true
        return (nowMs - pendingOurMoveFirstDispatchedMs) >= OUR_MOVE_HARD_TIMEOUT_MS
    }

    private fun clearPendingOurMove() {
        pendingOurMove = null
        pendingOurMoveFirstDispatchedMs = 0L
        pendingOurMoveLastAttemptMs = 0L
        pendingOurMoveRetries = 0
    }

    /**
     * Called by the controller right after AccessibilityService taps/drags [move] on screen.
     */
    fun notifyOurMoveDispatched(move: Move, nowMs: Long = monotonicNowMs()) {
        pendingOurMove = move
        pendingOurMoveFirstDispatchedMs = nowMs
        pendingOurMoveLastAttemptMs = nowMs
        pendingOurMoveRetries = 0
        phase = Phase.CONFIRMING_OUR_MOVE
        candidateOpponentMove = null
        candidateOpponentHits = 0
        lastFrame = null
        stableFrameCount = 0
    }

    /**
     * Pre-dispatch verification helper: confirms on a fresh frame right before touching the screen
     * that the board is still unobstructed at [boardRect] and still matches [expectedGame].
     */
    fun verifyReadyForDispatch(frame: PixelBuffer, expectedGame: ChessGame): BoardRect? {
        val rect = boardRect ?: return null
        val ver = BoardLocator.verifyBoard(frame, rect)
        if (!ver.isValid) return null
        val observations = SquareAnalyzer.analyzeBoard(frame, rect)
        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        val mismatches = countMismatches(chessObs, expectedGame.occupancyMap())
        return if (mismatches == 0) rect else null
    }

    /**
     * Checks after tapping (from, to) on a pawn promotion whether the promotion already completed
     * automatically on screen (e.g. Chess.com auto-queen), including when the opponent has already
     * played an immediate legal reply (e.g. `g7g8q h8g8`).
     */
    fun isPromotionAlreadyCompleted(frame: PixelBuffer, move: Move): Boolean {
        val rect = boardRect ?: return false
        val expected = game.copy().apply { makeMove(move) }
        val observations = SquareAnalyzer.analyzeBoard(frame, rect)
        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        if (countMismatches(chessObs, expected.occupancyMap()) == 0) return true
        // Also recognize auto-completed promotion followed immediately by a legal opponent reply
        if (expected.getStatus() == GameStatus.IN_PROGRESS) {
            if (matchBestLegalMove(expected, observations, chessObs) != null) return true
        }
        return false
    }

    /**
     * Checks whether a promotion picker overlay is visually present over the promotion file.
     * Requires genuine visual change (occupancy change or board-background disruption by the picker
     * card) on the promotion square AND at least 3 of the 4 vertical picker slots (with slots 0 and 1
     * both non-empty/covered), preventing false positives from completed promotions or unchanged pieces.
     */
    fun isPromotionPickerLikelyVisible(frame: PixelBuffer, move: Move): Boolean {
        val rect = boardRect ?: return false
        if (isPromotionAlreadyCompleted(frame, move)) return false

        val ver = BoardLocator.verifyBoard(frame, rect)
        val observations = SquareAnalyzer.analyzeBoard(frame, rect)
        val (toRow, toCol) = rect.chessSquareToScreenCell(move.to, playerColor)
        val dir = if (toRow == 0) 1 else -1

        var promotionSquareChanged = false
        var changedAlongFile = 0
        var coveredPickerSlots = 0
        for (offset in 0..3) {
            val r = (toRow + offset * dir).coerceIn(0, 7)
            val sq = rect.screenCellToChessSquare(r, toCol, playerColor)
            val expectedBefore = when {
                Piece.isWhite(game.board[sq]) -> SquareObservation.OCC_WHITE
                Piece.isBlack(game.board[sq]) -> SquareObservation.OCC_BLACK
                else -> SquareObservation.OCC_EMPTY
            }
            val obs = observations[r * 8 + toCol]
            val occChanged = obs.classifyOccupancy(whiteLumThreshold) != expectedBefore
            val expectedBg = if (((r + toCol) and 1) == 0) ver.lightColor else ver.darkColor
            val bgDisrupted = ver.contrast >= 20f && PixelBuffer.colorDist(obs.localBg, expectedBg) > 36f
            if (occChanged || bgDisrupted) {
                changedAlongFile++
                if (offset == 0) promotionSquareChanged = true
            }
            if (obs.occupied || bgDisrupted) {
                coveredPickerSlots++
            } else if (offset <= 1) {
                // On a live vertical promotion picker, neither the promotion square (offset 0)
                // nor the adjacent second option slot (offset 1) is an empty bare board square.
                return false
            }
        }
        return promotionSquareChanged && changedAlongFile >= 2 && coveredPickerSlots >= 3
    }

    /**
     * Processes a newly captured screen frame using a monotonic timestamp [nowMs].
     */
    fun onFrame(frame: PixelBuffer, nowMs: Long = monotonicNowMs()): TrackerEvent {
        // 0. Check hard confirmation expiry BEFORE any early return (stability/obstruction)
        // so continuously changing frames can NEVER bypass the confirmation deadline!
        if (phase == Phase.CONFIRMING_OUR_MOVE && pendingOurMove != null) {
            val elapsed = nowMs - pendingOurMoveFirstDispatchedMs
            if (elapsed >= OUR_MOVE_HARD_TIMEOUT_MS) {
                return expirePendingConfirmation(frame)
            }
        }

        // 1. Locate or verify the 8x8 chessboard
        var rect = boardRect
        if (rect == null) {
            val located = BoardLocator.locateBoard(frame) ?: return TrackerEvent.SearchingForBoard
            boardRect = located.rect
            rect = located.rect
            lastFrame = frame
            stableFrameCount = 0
            obstructedCount = 0
            if (relocatingLiveGame) {
                relocatingLiveGame = false
                phase = if (game.sideToMove == playerColor) Phase.OUR_TURN else Phase.OPPONENT_TURN
                return TrackerEvent.Waiting
            }
            phase = Phase.WAITING_GAME_START
            return TrackerEvent.BoardFoundWaitingForGame(rect)
        }

        val ver = BoardLocator.verifyBoard(frame, rect)
        if (!ver.isValid) {
            obstructedCount++
            lastFrame = frame
            stableFrameCount = 0
            if (obstructedCount >= MAX_OBSTRUCTED_FRAMES) {
                val relocated = BoardLocator.locateBoard(frame)
                if (relocated != null) {
                    boardRect = relocated.rect
                    obstructedCount = 0
                    rect = relocated.rect
                } else {
                    if (phase != Phase.WAITING_GAME_START && phase != Phase.GAME_OVER) {
                        phase = Phase.GAME_OVER
                        clearPendingOurMove()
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

        if (stableFrameCount < 1) {
            return TrackerEvent.Waiting
        }

        val observations = SquareAnalyzer.analyzeBoard(frame, rect)

        // 3. Handle current phase
        return when (phase) {
            Phase.SEARCHING_BOARD -> TrackerEvent.SearchingForBoard
            Phase.WAITING_GAME_START, Phase.GAME_OVER ->
                tryDetectNewGameStart(observations, rect, allowTwoPly = true)
            Phase.OUR_TURN -> handleOurTurnCheck(observations, rect)
            Phase.CONFIRMING_OUR_MOVE -> handleConfirmingOurMove(observations, rect, nowMs)
            Phase.OPPONENT_TURN -> handleOpponentTurn(observations, rect)
        }
    }

    private fun expirePendingConfirmation(frame: PixelBuffer): TrackerEvent {
        val rect = boardRect
        val move = pendingOurMove
        clearPendingOurMove()

        if (rect != null && BoardLocator.verifyBoard(frame, rect).isValid) {
            val observations = SquareAnalyzer.analyzeBoard(frame, rect)
            val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)

            // Last-chance check if our move (alone OR followed by an immediate opponent reply) landed
            if (move != null) {
                val expectedAfterOurs = game.copy().apply { makeMove(move) }
                if (countMismatches(chessObs, expectedAfterOurs.occupancyMap()) == 0) {
                    val actualMove = resolveObservedPromotion(move, game, observations)
                    game.makeMove(actualMove)
                    val status = game.getStatus()
                    if (status != GameStatus.IN_PROGRESS) {
                        phase = Phase.GAME_OVER
                        return TrackerEvent.GameEnded(status, status.name)
                    }
                    phase = Phase.OPPONENT_TURN
                    return TrackerEvent.OurMoveConfirmed(actualMove, game)
                }

                val actualMoveForReply = resolveObservedPromotion(move, game, observations)
                val afterResolved = game.copy().apply { makeMove(actualMoveForReply) }
                if (afterResolved.getStatus() == GameStatus.IN_PROGRESS) {
                    val quickReply = matchBestLegalMove(afterResolved, observations, chessObs)
                    if (quickReply != null) {
                        game.makeMove(actualMoveForReply)
                        game.makeMove(quickReply)
                        val status = game.getStatus()
                        if (status != GameStatus.IN_PROGRESS) {
                            phase = Phase.GAME_OVER
                            return TrackerEvent.GameEnded(status, status.name)
                        }
                        phase = Phase.OUR_TURN
                        return TrackerEvent.OpponentMoved(quickReply, game)
                    }
                }
            }

            val beforeMismatches = countMismatches(chessObs, game.occupancyMap())
            if (beforeMismatches <= 1) {
                phase = Phase.OUR_TURN
                return TrackerEvent.ResyncRequired
            }

            val observedAlt = matchBestLegalMove(game, observations, chessObs)
            if (observedAlt != null) {
                game.makeMove(observedAlt)
                val status = game.getStatus()
                if (status != GameStatus.IN_PROGRESS) {
                    phase = Phase.GAME_OVER
                    return TrackerEvent.GameEnded(status, status.name)
                }
                phase = Phase.OPPONENT_TURN
                return TrackerEvent.OurMoveConfirmed(observedAlt, game)
            }

            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        phase = Phase.WAITING_GAME_START
        return TrackerEvent.ResyncRequired
    }

    private fun tryDetectNewGameStart(
        observations: Array<SquareObservation>,
        rect: BoardRect,
        allowTwoPly: Boolean
    ): TrackerEvent {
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

        if (topOcc < 14 || botOcc < 14 || midOcc > 2) {
            return TrackerEvent.Waiting
        }

        topLums.sort()
        botLums.sort()
        val topMedianLum = topLums[topLums.size / 2]
        val botMedianLum = botLums[botLums.size / 2]
        if (abs(botMedianLum - topMedianLum) < 25f) {
            return TrackerEvent.Waiting
        }

        val detectedPlayerColor = if (botMedianLum > topMedianLum) PieceColor.WHITE else PieceColor.BLACK
        val threshold = (topMedianLum + botMedianLum) / 2f
        val chessObs = mapObservationsToChessSquares(observations, detectedPlayerColor, threshold)

        val freshGame = ChessGame.startPosition()
        if (countMismatches(chessObs, freshGame.occupancyMap()) == 0) {
            commitNewGame(freshGame, detectedPlayerColor, threshold, observations, rect)
            val isOurs = freshGame.sideToMove == detectedPlayerColor
            return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, emptyList())
        }

        val onePlyMatch = findMatchingStartSequence(freshGame, chessObs, maxDepth = 1)
        if (onePlyMatch != null) {
            val g = ChessGame.startPosition()
            onePlyMatch.forEach { g.makeMove(it) }
            commitNewGame(g, detectedPlayerColor, threshold, observations, rect)
            val isOurs = g.sideToMove == detectedPlayerColor
            return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, onePlyMatch)
        }

        if (allowTwoPly) {
            val twoPlyMatch = findMatchingStartSequence(freshGame, chessObs, maxDepth = 2)
            if (twoPlyMatch != null) {
                val g = ChessGame.startPosition()
                twoPlyMatch.forEach { g.makeMove(it) }
                commitNewGame(g, detectedPlayerColor, threshold, observations, rect)
                val isOurs = g.sideToMove == detectedPlayerColor
                return TrackerEvent.GameStarted(rect, detectedPlayerColor, isOurs, twoPlyMatch)
            }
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
        relocatingLiveGame = false
        clearPendingOurMove()
        candidateOpponentMove = null
        candidateOpponentHits = 0
        opponentMismatchStreak = 0
        captureTemplatesFromBoard(newGame, observations, color, rect)

        phase = if (newGame.sideToMove == color) Phase.OUR_TURN else Phase.OPPONENT_TURN
    }

    private fun captureTemplatesFromBoard(
        g: ChessGame,
        observations: Array<SquareObservation>,
        color: PieceColor,
        rect: BoardRect
    ) {
        pieceTemplates.clear()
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
        val status = game.getStatus()
        if (status != GameStatus.IN_PROGRESS) {
            phase = Phase.GAME_OVER
            return TrackerEvent.GameEnded(status, status.name)
        }

        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        val currentMismatches = countMismatches(chessObs, game.occupancyMap())
        if (currentMismatches == 0) {
            return TrackerEvent.ReadyForEngineMove(game.copy(), playerColor, rect)
        }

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

        if (game.moveHistory.size >= 1 && currentMismatches >= 2) {
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        return TrackerEvent.Waiting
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
            val actualMove = resolveObservedPromotion(move, game, observations)
            game.makeMove(actualMove)
            clearPendingOurMove()
            opponentMismatchStreak = 0
            val status = game.getStatus()
            if (status != GameStatus.IN_PROGRESS) {
                phase = Phase.GAME_OVER
                return TrackerEvent.GameEnded(status, status.name)
            }
            phase = Phase.OPPONENT_TURN
            return TrackerEvent.OurMoveConfirmed(actualMove, game)
        }

        // 2. Did our move land AND the opponent immediately premoved/replied before our next capture?
        val actualMoveForReply = resolveObservedPromotion(move, game, observations)
        val afterResolved = game.copy().apply { makeMove(actualMoveForReply) }
        if (afterResolved.getStatus() == GameStatus.IN_PROGRESS) {
            val quickReply = matchBestLegalMove(afterResolved, observations, chessObs)
            if (quickReply != null) {
                game.makeMove(actualMoveForReply)
                game.makeMove(quickReply)
                clearPendingOurMove()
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

        val beforeMismatches = countMismatches(chessObs, game.occupancyMap())

        // 3. Did a DIFFERENT legal move happen on our turn?
        if (beforeMismatches >= 2) {
            val observedAlternative = matchBestLegalMove(game, observations, chessObs)
            if (observedAlternative != null) {
                game.makeMove(observedAlternative)
                clearPendingOurMove()
                opponentMismatchStreak = 0
                val status = game.getStatus()
                if (status != GameStatus.IN_PROGRESS) {
                    phase = Phase.GAME_OVER
                    return TrackerEvent.GameEnded(status, status.name)
                }
                phase = Phase.OPPONENT_TURN
                return TrackerEvent.OurMoveConfirmed(observedAlternative, game)
            }
        }

        // 4. Hard expiry ALWAYS takes precedence over retries!
        if ((nowMs - pendingOurMoveFirstDispatchedMs) >= OUR_MOVE_HARD_TIMEOUT_MS) {
            clearPendingOurMove()
            if (beforeMismatches <= 1) {
                phase = Phase.OUR_TURN
                return TrackerEvent.ResyncRequired
            }
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
            phase = Phase.WAITING_GAME_START
            return TrackerEvent.ResyncRequired
        }

        // 5. Retry if board is still identical to pre-move and retry interval elapsed
        if (beforeMismatches <= 1 && (nowMs - pendingOurMoveLastAttemptMs) >= OUR_MOVE_RETRY_TIMEOUT_MS) {
            pendingOurMoveRetries++
            if (pendingOurMoveRetries <= 3) {
                pendingOurMoveLastAttemptMs = nowMs
                return TrackerEvent.OurMoveNeedsRetry(move, pendingOurMoveRetries, rect)
            }
        }

        return TrackerEvent.Waiting
    }

    private fun resolveObservedPromotion(
        dispatchedMove: Move,
        baseGame: ChessGame,
        observations: Array<SquareObservation>
    ): Move {
        if (dispatchedMove.promotion == null) return dispatchedMove
        val promoSiblings = baseGame.generateLegalMoves().filter {
            it.from == dispatchedMove.from && it.to == dispatchedMove.to && it.promotion != null
        }
        if (promoSiblings.size <= 1) return dispatchedMove
        return disambiguatePromotion(promoSiblings, baseGame.sideToMove, observations)
    }

    private fun handleOpponentTurn(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent {
        val chessObs = mapObservationsToChessSquares(observations, playerColor, whiteLumThreshold)
        val unchangedMismatches = countMismatches(chessObs, game.occupancyMap())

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

        opponentMismatchStreak++
        if (game.moveHistory.size >= 1 && unchangedMismatches >= 2) {
            val startCheck = tryCheckFreshReset(observations, rect)
            if (startCheck != null) return startCheck
        }

        return TrackerEvent.Waiting
    }

    private fun tryCheckFreshReset(observations: Array<SquareObservation>, rect: BoardRect): TrackerEvent? {
        val prevPhase = phase
        val res = tryDetectNewGameStart(observations, rect, allowTwoPly = false)
        return if (res is TrackerEvent.GameStarted) {
            res
        } else {
            phase = prevPhase
            null
        }
    }

    private fun matchBestLegalMove(
        baseGame: ChessGame,
        observations: Array<SquareObservation>,
        chessObs: IntArray
    ): Move? {
        val legalMoves = baseGame.generateLegalMoves()
        if (legalMoves.isEmpty()) return null

        val unchangedMismatches = countMismatches(chessObs, baseGame.occupancyMap())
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

        val accepted = when {
            bestMismatches == 0 && secondBestMismatches >= 1 && unchangedMismatches >= 1 -> true
            bestMismatches == 1 && unchangedMismatches >= 3 && secondBestMismatches >= 3 -> true
            else -> false
        }
        if (!accepted) return null

        if (winners.size == 1) return winners[0]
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
            val prior = if (pt == PieceType.QUEEN) 0.02f else 0f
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
