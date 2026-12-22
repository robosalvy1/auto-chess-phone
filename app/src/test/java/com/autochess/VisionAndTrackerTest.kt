package com.autochess

import com.autochess.chess.ChessGame
import com.autochess.chess.Piece
import com.autochess.chess.PieceColor
import com.autochess.chess.PieceType
import com.autochess.chess.Square
import com.autochess.vision.BoardLocator
import com.autochess.vision.BoardRect
import com.autochess.vision.GameStateTracker
import com.autochess.vision.PixelBuffer
import com.autochess.vision.SquareAnalyzer
import com.autochess.vision.TrackerEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VisionAndTrackerTest {

    private data class BoardTheme(
        val lightRgb: Int,
        val darkRgb: Int,
        val hlLightRgb: Int,
        val hlDarkRgb: Int
    )

    private val chessComGreen = BoardTheme(
        lightRgb = PixelBuffer.rgb(238, 238, 210),
        darkRgb = PixelBuffer.rgb(118, 150, 86),
        hlLightRgb = PixelBuffer.rgb(246, 246, 105),
        hlDarkRgb = PixelBuffer.rgb(186, 202, 43)
    )

    private val chessComWood = BoardTheme(
        lightRgb = PixelBuffer.rgb(240, 217, 181),
        darkRgb = PixelBuffer.rgb(181, 136, 99),
        hlLightRgb = PixelBuffer.rgb(247, 236, 116),
        hlDarkRgb = PixelBuffer.rgb(218, 195, 75)
    )

    private val chessComIce = BoardTheme(
        lightRgb = PixelBuffer.rgb(222, 227, 230),
        darkRgb = PixelBuffer.rgb(140, 162, 173),
        hlLightRgb = PixelBuffer.rgb(180, 220, 245),
        hlDarkRgb = PixelBuffer.rgb(120, 175, 215)
    )

    private fun renderPhoneScreen(
        game: ChessGame,
        playerColor: PieceColor,
        theme: BoardTheme = chessComGreen,
        boardLeft: Int = 0,
        boardTop: Int = 310,
        boardSize: Int = 540,
        highlightedSquares: Set<Int> = emptySet(),
        legalDotSquares: Set<Int> = emptySet(),
        drawGameOverPopup: Boolean = false
    ): PixelBuffer {
        val w = 540
        val h = 1200
        val pixels = IntArray(w * h) { PixelBuffer.rgb(48, 46, 43) }

        fillRect(pixels, w, h, 0, boardTop - 60, w, 52, PixelBuffer.rgb(38, 36, 33))
        fillRect(pixels, w, h, 0, boardTop + boardSize + 8, w, 52, PixelBuffer.rgb(38, 36, 33))

        val rect = BoardRect(boardLeft, boardTop, boardSize)
        for (r in 0..7) {
            for (c in 0..7) {
                val bounds = rect.cellBounds(r, c)
                val sq = rect.screenCellToChessSquare(r, c, playerColor)
                val isLight = ((r + c) and 1) == 0
                val isHl = sq in highlightedSquares
                val bg = when {
                    isHl && isLight -> theme.hlLightRgb
                    isHl && !isLight -> theme.hlDarkRgb
                    isLight -> theme.lightRgb
                    else -> theme.darkRgb
                }
                fillRect(pixels, w, h, bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1], bg)

                if (c == 0) {
                    fillRect(pixels, w, h, bounds[0] + 3, bounds[1] + 3, 6, 9, if (isLight) theme.darkRgb else theme.lightRgb)
                }
                if (r == 7) {
                    fillRect(pixels, w, h, bounds[2] - 9, bounds[3] - 11, 6, 8, if (isLight) theme.darkRgb else theme.lightRgb)
                }

                val piece = game.board[sq]
                if (piece == Piece.EMPTY && sq in legalDotSquares) {
                    val cx = (bounds[0] + bounds[2]) / 2
                    val cy = (bounds[1] + bounds[3]) / 2
                    val rad = ((bounds[2] - bounds[0]) * 0.13f).toInt()
                    drawCircle(pixels, w, h, cx, cy, rad, PixelBuffer.rgb(100, 110, 95))
                } else if (piece != Piece.EMPTY) {
                    drawPieceSilhouette(pixels, w, h, bounds[0], bounds[1], bounds[2] - bounds[0], piece)
                }
            }
        }

        if (drawGameOverPopup) {
            fillRect(pixels, w, h, 80, boardTop + 110, 380, 320, PixelBuffer.rgb(34, 34, 34))
            fillRect(pixels, w, h, 110, boardTop + 340, 320, 56, PixelBuffer.rgb(129, 182, 76))
        }

        return PixelBuffer(w, h, pixels)
    }

    private fun drawPieceSilhouette(pixels: IntArray, w: Int, h: Int, x0: Int, y0: Int, sz: Int, piece: Int) {
        val isWhite = Piece.isWhite(piece)
        val fill = if (isWhite) PixelBuffer.rgb(248, 248, 245) else PixelBuffer.rgb(42, 40, 38)
        val outline = if (isWhite) PixelBuffer.rgb(32, 32, 32) else PixelBuffer.rgb(18, 18, 18)

        val cx = x0 + sz / 2
        val baseY = y0 + (sz * 0.80f).toInt()
        val topY = y0 + (sz * 0.20f).toInt()

        fillOutlinedRect(pixels, w, h, x0 + (sz * 0.24f).toInt(), baseY - (sz * 0.12f).toInt(), (sz * 0.52f).toInt(), (sz * 0.14f).toInt(), fill, outline)

        when (Piece.typeOf(piece)) {
            PieceType.PAWN -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.12f).toInt(), y0 + (sz * 0.44f).toInt(), (sz * 0.24f).toInt(), (sz * 0.26f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx, y0 + (sz * 0.36f).toInt(), (sz * 0.14f).toInt(), fill, outline)
            }
            PieceType.ROOK -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.18f).toInt(), y0 + (sz * 0.34f).toInt(), (sz * 0.36f).toInt(), (sz * 0.36f).toInt(), fill, outline)
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.24f).toInt(), topY, (sz * 0.48f).toInt(), (sz * 0.15f).toInt(), fill, outline)
            }
            PieceType.KNIGHT -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.10f).toInt(), y0 + (sz * 0.34f).toInt(), (sz * 0.28f).toInt(), (sz * 0.36f).toInt(), fill, outline)
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.28f).toInt(), y0 + (sz * 0.22f).toInt(), (sz * 0.40f).toInt(), (sz * 0.20f).toInt(), fill, outline)
            }
            PieceType.BISHOP -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.14f).toInt(), y0 + (sz * 0.38f).toInt(), (sz * 0.28f).toInt(), (sz * 0.32f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx, y0 + (sz * 0.28f).toInt(), (sz * 0.13f).toInt(), fill, outline)
            }
            PieceType.QUEEN -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.20f).toInt(), y0 + (sz * 0.36f).toInt(), (sz * 0.40f).toInt(), (sz * 0.34f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx - (sz * 0.22f).toInt(), topY + 4, (sz * 0.08f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx, topY, (sz * 0.09f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx + (sz * 0.22f).toInt(), topY + 4, (sz * 0.08f).toInt(), fill, outline)
            }
            PieceType.KING -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.22f).toInt(), y0 + (sz * 0.34f).toInt(), (sz * 0.44f).toInt(), (sz * 0.36f).toInt(), fill, outline)
                fillOutlinedRect(pixels, w, h, cx - 3, topY - 2, 7, (sz * 0.18f).toInt(), fill, outline)
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.11f).toInt(), topY + 2, (sz * 0.22f).toInt(), 6, fill, outline)
            }
            null -> Unit
        }
    }

    private fun fillRect(pixels: IntArray, w: Int, h: Int, x: Int, y: Int, rw: Int, rh: Int, color: Int) {
        val x1 = x.coerceIn(0, w)
        val y1 = y.coerceIn(0, h)
        val x2 = (x + rw).coerceIn(0, w)
        val y2 = (y + rh).coerceIn(0, h)
        for (py in y1 until y2) {
            val row = py * w
            for (px in x1 until x2) {
                pixels[row + px] = color
            }
        }
    }

    private fun fillOutlinedRect(pixels: IntArray, w: Int, h: Int, x: Int, y: Int, rw: Int, rh: Int, fill: Int, outline: Int) {
        fillRect(pixels, w, h, x - 2, y - 2, rw + 4, rh + 4, outline)
        fillRect(pixels, w, h, x, y, rw, rh, fill)
    }

    private fun drawCircle(pixels: IntArray, w: Int, h: Int, cx: Int, cy: Int, rad: Int, color: Int) {
        val r2 = rad * rad
        for (dy in -rad..rad) {
            val py = cy + dy
            if (py !in 0 until h) continue
            for (dx in -rad..rad) {
                val px = cx + dx
                if (px !in 0 until w) continue
                if (dx * dx + dy * dy <= r2) {
                    pixels[py * w + px] = color
                }
            }
        }
    }

    private fun drawOutlinedCircle(pixels: IntArray, w: Int, h: Int, cx: Int, cy: Int, rad: Int, fill: Int, outline: Int) {
        drawCircle(pixels, w, h, cx, cy, rad + 2, outline)
        drawCircle(pixels, w, h, cx, cy, rad, fill)
    }

    @Test
    fun boardLocatorFindsBoardAcrossAllThemesAndInsetLayouts() {
        val start = ChessGame.startPosition()
        for (theme in listOf(chessComGreen, chessComWood, chessComIce)) {
            val frame = renderPhoneScreen(start, PieceColor.WHITE, theme = theme, boardLeft = 0, boardTop = 310, boardSize = 540)
            val located = BoardLocator.locateBoard(frame)
            assertNotNull("Must locate board for theme $theme", located)
            assertTrue("left off: ${located!!.rect.left}", abs(located.rect.left - 0) <= 2)
            assertTrue("top off: ${located.rect.top}", abs(located.rect.top - 310) <= 2)
            assertTrue("size off: ${located.rect.size}", abs(located.rect.size - 540) <= 3)
        }

        val insetFrame = renderPhoneScreen(start, PieceColor.BLACK, theme = chessComWood, boardLeft = 22, boardTop = 280, boardSize = 496)
        val locatedInset = BoardLocator.locateBoard(insetFrame)
        assertNotNull(locatedInset)
        assertTrue(abs(locatedInset!!.rect.left - 22) <= 3)
        assertTrue(abs(locatedInset.rect.top - 280) <= 3)
        assertTrue(abs(locatedInset.rect.size - 496) <= 4)
    }

    @Test
    fun legalMoveHintDotsAreNotMistakenForPieces() {
        val g = ChessGame.startPosition()
        val frame = renderPhoneScreen(
            g,
            PieceColor.WHITE,
            legalDotSquares = setOf(Square.fromAlgebraic("e3"), Square.fromAlgebraic("e4"))
        )
        val rect = BoardRect(0, 310, 540)
        val obs = SquareAnalyzer.analyzeBoard(frame, rect)
        val (e3r, e3c) = rect.chessSquareToScreenCell(Square.fromAlgebraic("e3"), PieceColor.WHITE)
        val (e4r, e4c) = rect.chessSquareToScreenCell(Square.fromAlgebraic("e4"), PieceColor.WHITE)
        assertFalse("Legal dot on e3 must NOT register as occupied", obs[e3r * 8 + e3c].occupied)
        assertFalse("Legal dot on e4 must NOT register as occupied", obs[e4r * 8 + e4c].occupied)
    }

    @Test
    fun fullGameTrackingWaitsForReadyForEngineMoveAfter1e4e5AndHandlesCastlingAndPopup() {
        val tracker = GameStateTracker()
        val realBoard = ChessGame.startPosition()

        val f0 = renderPhoneScreen(realBoard, PieceColor.WHITE)
        assertTrue(tracker.onFrame(f0, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        val evStart = tracker.onFrame(f0, 1200L)
        assertTrue("Expected GameStarted, got $evStart", evStart is TrackerEvent.GameStarted)
        assertEquals(PieceColor.WHITE, (evStart as TrackerEvent.GameStarted).playerColor)

        val script = listOf(
            "e2e4", "e7e5",
            "g1f3", "b8c6",
            "f1c4", "g8f6",
            "e1g1", "f8e7"
        )

        var timeMs = 2000L
        var lastFrom = -1
        var lastTo = -1

        for ((idx, uci) in script.withIndex()) {
            val isOurMove = (idx % 2 == 0)
            val move = realBoard.findLegalMoveByUci(uci)!!
            if (isOurMove) {
                // Explicitly wait for ReadyForEngineMove before dispatching (catches 1. e4 e5 reset stall!)
                val preFrame = renderPhoneScreen(
                    realBoard,
                    PieceColor.WHITE,
                    highlightedSquares = if (lastFrom >= 0) setOf(lastFrom, lastTo) else emptySet()
                )
                val readyEv = tracker.onFrame(preFrame, timeMs)
                assertTrue(
                    "Expected ReadyForEngineMove before $uci (ply $idx), got $readyEv",
                    readyEv is TrackerEvent.ReadyForEngineMove
                )

                tracker.notifyOurMoveDispatched(move, timeMs + 100)
                realBoard.makeMove(move)
                lastFrom = move.from
                lastTo = move.to
                val f = renderPhoneScreen(realBoard, PieceColor.WHITE, highlightedSquares = setOf(lastFrom, lastTo))
                tracker.onFrame(f, timeMs + 300)
                val confirm = tracker.onFrame(f, timeMs + 500)
                assertTrue("Expected OurMoveConfirmed for $uci, got $confirm", confirm is TrackerEvent.OurMoveConfirmed)
                assertEquals(uci, (confirm as TrackerEvent.OurMoveConfirmed).move.toUci())
            } else {
                realBoard.makeMove(move)
                lastFrom = move.from
                lastTo = move.to
                val f = renderPhoneScreen(realBoard, PieceColor.WHITE, highlightedSquares = setOf(lastFrom, lastTo))
                var detected: TrackerEvent? = null
                for (step in 1..4) {
                    val ev = tracker.onFrame(f, timeMs + step * 180L)
                    if (ev is TrackerEvent.OpponentMoved) {
                        detected = ev
                        break
                    }
                }
                assertNotNull("Must detect opponent move $uci", detected)
                assertEquals(uci, (detected as TrackerEvent.OpponentMoved).move.toUci())
            }
            timeMs += 1000L
        }

        assertEquals(realBoard.toFen(), tracker.game.toFen())

        val popupFrame = renderPhoneScreen(realBoard, PieceColor.WHITE, drawGameOverPopup = true)
        var sawObstructed = false
        for (i in 1..8) {
            val ev = tracker.onFrame(popupFrame, timeMs + i * 200L)
            if (ev is TrackerEvent.BoardObstructed) {
                sawObstructed = true
                break
            }
        }
        assertTrue("Game-over popup must trigger BoardObstructed guard", sawObstructed)
    }

    @Test
    fun playingAsBlackWhenWhiteAlreadyOpenedFirstMove() {
        val tracker = GameStateTracker()
        val realBoard = ChessGame.startPosition()
        realBoard.makeMoveUci("e2e4")

        val frame = renderPhoneScreen(
            realBoard,
            PieceColor.BLACK,
            highlightedSquares = setOf(Square.fromAlgebraic("e2"), Square.fromAlgebraic("e4"))
        )
        assertTrue(tracker.onFrame(frame, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        val started = tracker.onFrame(frame, 1200L)
        assertTrue("Must auto-sync 1-ply into game as Black, got $started", started is TrackerEvent.GameStarted)
        val gs = started as TrackerEvent.GameStarted
        assertEquals(PieceColor.BLACK, gs.playerColor)
        assertTrue("Must immediately be Black's (our) turn!", gs.isOurTurn)
        assertEquals(listOf("e2e4"), gs.initialMoves.map { it.toUci() })
    }

    @Test
    fun confirmationReconcilesAlternativeLegalMoveInsteadOfStalling() {
        val tracker = GameStateTracker()
        val start = ChessGame.startPosition()
        val f0 = renderPhoneScreen(start, PieceColor.WHITE)
        assertTrue(tracker.onFrame(f0, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(f0, 1200L) is TrackerEvent.GameStarted)

        // Dispatch e2e4, but screen shows d2d4 actually happened (e.g. user played manually)
        val dispatched = start.findLegalMoveByUci("e2e4")!!
        tracker.notifyOurMoveDispatched(dispatched, 1500L)

        val actualBoard = ChessGame.startPosition().apply { makeMoveUci("d2d4") }
        val fActual = renderPhoneScreen(actualBoard, PieceColor.WHITE)
        tracker.onFrame(fActual, 1700L)
        val ev = tracker.onFrame(fActual, 1900L)
        assertTrue("Should reconcile actual legal move d2d4 instead of stalling, got $ev", ev is TrackerEvent.OurMoveConfirmed)
        assertEquals("d2d4", (ev as TrackerEvent.OurMoveConfirmed).move.toUci())
        assertEquals(actualBoard.toFen(), tracker.game.toFen())
    }

    @Test
    fun confirmationVerifiesObservedPromotionPieceType() {
        val tracker = GameStateTracker()
        val game = ChessGame.startPosition()
        val fStart = renderPhoneScreen(game, PieceColor.WHITE)
        assertTrue(tracker.onFrame(fStart, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(fStart, 1200L) is TrackerEvent.GameStarted)

        // Advance a short legal sequence that reaches a White pawn promotion on g8:
        // 1. f4 g5 2. fxg5 h6 3. gxh6 Bg7 4. hxg7 Nf6 (empties g8) 5. g8=Q/N
        val prep = listOf("f2f4", "g7g5", "f4g5", "h7h6", "g5h6", "f8g7", "h6g7", "g8f6")
        var t = 2000L
        for ((i, uci) in prep.withIndex()) {
            val m = game.findLegalMoveByUci(uci)!!
            if (i % 2 == 0) {
                tracker.notifyOurMoveDispatched(m, t)
                game.makeMove(m)
                val f = renderPhoneScreen(game, PieceColor.WHITE)
                tracker.onFrame(f, t + 200)
                assertTrue(tracker.onFrame(f, t + 400) is TrackerEvent.OurMoveConfirmed)
            } else {
                game.makeMove(m)
                val f = renderPhoneScreen(game, PieceColor.WHITE)
                var gotOpp = false
                for (step in 1..4) {
                    if (tracker.onFrame(f, t + step * 180L) is TrackerEvent.OpponentMoved) {
                        gotOpp = true
                        break
                    }
                }
                assertTrue("Expected opponent move $uci", gotOpp)
            }
            t += 1000L
        }

        // Now dispatch knight underpromotion g7g8n, but simulate Chess.com auto-queening to g7g8q!
        val requestedKnight = game.findLegalMoveByUci("g7g8n")!!
        tracker.notifyOurMoveDispatched(requestedKnight, t)

        val autoQueened = game.copy().apply { makeMoveUci("g7g8q") }
        val fAutoQueen = renderPhoneScreen(autoQueened, PieceColor.WHITE)
        tracker.onFrame(fAutoQueen, t + 200)
        val confirm = tracker.onFrame(fAutoQueen, t + 400)
        assertTrue("Expected OurMoveConfirmed, got $confirm", confirm is TrackerEvent.OurMoveConfirmed)
        assertEquals(
            "Must record actual observed Queen (g7g8q), not requested Knight!",
            "g7g8q",
            (confirm as TrackerEvent.OurMoveConfirmed).move.toUci()
        )
        assertEquals(Piece.WQ, tracker.game.board[Square.fromAlgebraic("g8")])
    }

    @Test
    fun relocationPreservesLiveGamePastOpening() {
        val tracker = GameStateTracker()
        val realBoard = ChessGame.startPosition()

        val f0 = renderPhoneScreen(realBoard, PieceColor.WHITE, boardLeft = 0, boardTop = 310, boardSize = 540)
        assertTrue(tracker.onFrame(f0, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(f0, 1200L) is TrackerEvent.GameStarted)

        // Play 1. e4 e5 2. Nf3 (3 plies — past startup 2-ply recognition!)
        val e4 = realBoard.findLegalMoveByUci("e2e4")!!
        tracker.notifyOurMoveDispatched(e4, 1500L)
        realBoard.makeMove(e4)
        val f1 = renderPhoneScreen(realBoard, PieceColor.WHITE)
        tracker.onFrame(f1, 1700L)
        assertTrue(tracker.onFrame(f1, 1900L) is TrackerEvent.OurMoveConfirmed)

        realBoard.makeMoveUci("e7e5")
        val f2 = renderPhoneScreen(realBoard, PieceColor.WHITE)
        var gotE5 = false
        for (s in 1..4) {
            if (tracker.onFrame(f2, 2000L + s * 180L) is TrackerEvent.OpponentMoved) {
                gotE5 = true
                break
            }
        }
        assertTrue(gotE5)

        val nf3 = realBoard.findLegalMoveByUci("g1f3")!!
        tracker.notifyOurMoveDispatched(nf3, 3000L)
        realBoard.makeMove(nf3)
        val f3 = renderPhoneScreen(realBoard, PieceColor.WHITE)
        tracker.onFrame(f3, 3200L)
        assertTrue(tracker.onFrame(f3, 3400L) is TrackerEvent.OurMoveConfirmed)

        // Now simulate back-to-back invalidations (e.g. onConfigurationChanged followed by onCapturedContentResize)
        tracker.invalidateBoardGeometryForRelocation()
        tracker.invalidateBoardGeometryForRelocation()
        assertEquals(GameStateTracker.Phase.SEARCHING_BOARD, tracker.phase)

        // Opponent plays 2...Nc6 on the relocated board (shifted inset geometry)
        realBoard.makeMoveUci("b8c6")
        val relocatedFrame = renderPhoneScreen(
            realBoard, PieceColor.WHITE, boardLeft = 22, boardTop = 260, boardSize = 496
        )
        // Reacquires board while preserving live game
        tracker.onFrame(relocatedFrame, 4000L)
        assertEquals(GameStateTracker.Phase.OPPONENT_TURN, tracker.phase)

        // Detects 2...Nc6 seamlessly on the relocated board!
        var detectedNc6: TrackerEvent? = null
        for (s in 1..4) {
            val ev = tracker.onFrame(relocatedFrame, 4200L + s * 180L)
            if (ev is TrackerEvent.OpponentMoved) {
                detectedNc6 = ev
                break
            }
        }
        assertNotNull("Must detect 2...Nc6 after relocation", detectedNc6)
        assertEquals("b8c6", (detectedNc6 as TrackerEvent.OpponentMoved).move.toUci())
        assertEquals(realBoard.toFen(), tracker.game.toFen())
    }

    @Test
    fun confirmationHardDeadlineExpiresEvenUnderContinuouslyChangingFrames() {
        val tracker = GameStateTracker()
        val start = ChessGame.startPosition()
        val f0 = renderPhoneScreen(start, PieceColor.WHITE)
        assertTrue(tracker.onFrame(f0, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(f0, 1200L) is TrackerEvent.GameStarted)

        val e4 = start.findLegalMoveByUci("e2e4")!!
        tracker.notifyOurMoveDispatched(e4, 2000L)

        // Alternate slightly different frames (simulating continuous animation / clock blink / jitter)
        // so stability never settles; once past OUR_MOVE_HARD_TIMEOUT_MS, expiry MUST fire instead of hanging or retrying!
        val fAlt = renderPhoneScreen(start, PieceColor.WHITE, theme = chessComWood)
        var t = 2200L
        var expired: TrackerEvent? = null
        for (i in 0..30) {
            val frame = if (i % 2 == 0) f0 else fAlt
            val ev = tracker.onFrame(frame, t)
            if (ev is TrackerEvent.ResyncRequired) {
                expired = ev
                break
            }
            assertFalse("Must not emit retry past hard deadline", ev is TrackerEvent.OurMoveNeedsRetry && (t - 2000L) >= GameStateTracker.OUR_MOVE_HARD_TIMEOUT_MS)
            t += 200L
        }
        assertNotNull("Hard confirmation deadline must expire even under unstable frames", expired)
    }

    @Test
    fun unchangedBoardWithPiecesOnPromotionFileDoesNotTriggerPicker() {
        val tracker = GameStateTracker()
        val game = ChessGame.startPosition()
        val fStart = renderPhoneScreen(game, PieceColor.WHITE)
        assertTrue(tracker.onFrame(fStart, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(fStart, 1200L) is TrackerEvent.GameStarted)

        // Reach a position with White pawn on g7 and a piece on g5 (two occupied squares on g-file)
        // 1. f4 g5 2. fxg5 h6 3. gxh6 Bg7 4. hxg7 Nf6 5. Nf3 Ng4 -> still g7 occupied + g4/g5?
        // Simpler: 1. f4 g5 2. fxg5 h6 3. gxh6 Bg7 4. hxg7 Nf6 -> White pawn on g7, wait: put Black piece on g5 via 1. f4 g5 2. fxg5 Nh6 3. gxh6 Bg7 4. hxg7 e6 5. e4 Qg5 (g5 occupied by Queen, g7 by Pawn!)
        val prep = listOf("f2f4", "g7g5", "f4g5", "g8h6", "g5h6", "f8g7", "h6g7", "e7e6", "e2e4", "d8g5")
        var t = 2000L
        for ((i, uci) in prep.withIndex()) {
            val m = game.findLegalMoveByUci(uci)!!
            if (i % 2 == 0) {
                tracker.notifyOurMoveDispatched(m, t)
                game.makeMove(m)
                val f = renderPhoneScreen(game, PieceColor.WHITE)
                tracker.onFrame(f, t + 200)
                assertTrue(tracker.onFrame(f, t + 400) is TrackerEvent.OurMoveConfirmed)
            } else {
                game.makeMove(m)
                val f = renderPhoneScreen(game, PieceColor.WHITE)
                var gotOpp = false
                for (step in 1..4) {
                    if (tracker.onFrame(f, t + step * 180L) is TrackerEvent.OpponentMoved) {
                        gotOpp = true
                        break
                    }
                }
                assertTrue("Expected opponent move $uci", gotOpp)
            }
            t += 1000L
        }

        // Unchanged board (g7 has White pawn, g5 has Black Queen — 2 occupied squares on g-file, NO picker open!)
        val unchangedFrame = renderPhoneScreen(game, PieceColor.WHITE)
        val promoMove = game.findLegalMoveByUci("g7g8q")!!
        assertFalse(
            "Unchanged board with pieces on g7 and g5 must NOT be mistaken for a promotion picker",
            tracker.isPromotionPickerLikelyVisible(unchangedFrame, promoMove)
        )

        // Completed auto-queen immediately recaptured by Black's rook (`g7g8q h8g8`):
        // Must report completed=true and picker=false so no extra board tap is emitted!
        val afterPromoAndRecapture = game.copy().apply {
            makeMoveUci("g7g8q")
            makeMoveUci("h8g8")
        }
        val recaptureFrame = renderPhoneScreen(afterPromoAndRecapture, PieceColor.WHITE)
        assertTrue(
            "g7g8q followed immediately by h8g8 must count as completed promotion",
            tracker.isPromotionAlreadyCompleted(recaptureFrame, promoMove)
        )
        assertFalse(
            "g7g8q followed immediately by h8g8 must NOT trigger promotion picker tap",
            tracker.isPromotionPickerLikelyVisible(recaptureFrame, promoMove)
        )
    }

    @Test
    fun hardDeadlineExpiryStillRecoversMovePlusQuickReply() {
        val tracker = GameStateTracker()
        val game = ChessGame.startPosition()
        val fStart = renderPhoneScreen(game, PieceColor.WHITE)
        assertTrue(tracker.onFrame(fStart, 1000L) is TrackerEvent.BoardFoundWaitingForGame)
        assertTrue(tracker.onFrame(fStart, 1200L) is TrackerEvent.GameStarted)

        val e4 = game.findLegalMoveByUci("e2e4")!!
        tracker.notifyOurMoveDispatched(e4, 2000L)

        // Both our move (e2e4) AND Black's instant reply (e7e5) landed by the time the post-deadline frame arrives
        val afterBoth = game.copy().apply {
            makeMoveUci("e2e4")
            makeMoveUci("e7e5")
        }
        val postDeadlineFrame = renderPhoneScreen(afterBoth, PieceColor.WHITE)
        val ev = tracker.onFrame(postDeadlineFrame, 2000L + GameStateTracker.OUR_MOVE_HARD_TIMEOUT_MS + 100L)
        assertTrue("Post-deadline expiry must recover our move + quick reply, got $ev", ev is TrackerEvent.OpponentMoved)
        assertEquals("e7e5", (ev as TrackerEvent.OpponentMoved).move.toUci())
        assertEquals(afterBoth.toFen(), tracker.game.toFen())
        assertEquals(GameStateTracker.Phase.OUR_TURN, tracker.phase)
    }
}
