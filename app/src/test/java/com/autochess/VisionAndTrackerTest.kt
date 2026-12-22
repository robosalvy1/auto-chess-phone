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

    /**
     * Renders a realistic 540x1200 Chess.com-style phone screenshot with UI chrome, board,
     * pieces (with dark outlines on White pieces!), move highlights, legal-move dots, and optional popup.
     */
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
        val pixels = IntArray(w * h) { PixelBuffer.rgb(48, 46, 43) } // Chess.com dark charcoal bg

        // Draw top & bottom player bars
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

                // Draw rank/file coordinate label in top-left of col 0 & bottom-right of row 7
                if (c == 0) {
                    fillRect(pixels, w, h, bounds[0] + 3, bounds[1] + 3, 6, 9, if (isLight) theme.darkRgb else theme.lightRgb)
                }
                if (r == 7) {
                    fillRect(pixels, w, h, bounds[2] - 9, bounds[3] - 11, 6, 8, if (isLight) theme.darkRgb else theme.lightRgb)
                }

                // Draw legal-move hint dot if requested on an empty square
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
            // Modal "You Won! / Rematch" dialog covering center of the board
            fillRect(pixels, w, h, 80, boardTop + 110, 380, 320, PixelBuffer.rgb(34, 34, 34))
            fillRect(pixels, w, h, 110, boardTop + 340, 320, 56, PixelBuffer.rgb(129, 182, 76))
        }

        return PixelBuffer(w, h, pixels)
    }

    private fun drawPieceSilhouette(pixels: IntArray, w: Int, h: Int, x0: Int, y0: Int, sz: Int, piece: Int) {
        val isWhite = Piece.isWhite(piece)
        val fill = if (isWhite) PixelBuffer.rgb(248, 248, 245) else PixelBuffer.rgb(42, 40, 38)
        val outline = if (isWhite) PixelBuffer.rgb(32, 32, 32) else PixelBuffer.rgb(18, 18, 18)

        // Distinct recognizable shapes per PieceType so promotion template matching is also tested!
        val cx = x0 + sz / 2
        val baseY = y0 + (sz * 0.80f).toInt()
        val topY = y0 + (sz * 0.20f).toInt()

        // Base pedestal (all pieces)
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
                // Asymmetric horse head leaning left
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.10f).toInt(), y0 + (sz * 0.34f).toInt(), (sz * 0.28f).toInt(), (sz * 0.36f).toInt(), fill, outline)
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.28f).toInt(), y0 + (sz * 0.22f).toInt(), (sz * 0.40f).toInt(), (sz * 0.20f).toInt(), fill, outline)
            }
            PieceType.BISHOP -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.14f).toInt(), y0 + (sz * 0.38f).toInt(), (sz * 0.28f).toInt(), (sz * 0.32f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx, y0 + (sz * 0.28f).toInt(), (sz * 0.13f).toInt(), fill, outline)
            }
            PieceType.QUEEN -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.20f).toInt(), y0 + (sz * 0.36f).toInt(), (sz * 0.40f).toInt(), (sz * 0.34f).toInt(), fill, outline)
                // Wide crown spikes
                drawOutlinedCircle(pixels, w, h, cx - (sz * 0.22f).toInt(), topY + 4, (sz * 0.08f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx, topY, (sz * 0.09f).toInt(), fill, outline)
                drawOutlinedCircle(pixels, w, h, cx + (sz * 0.22f).toInt(), topY + 4, (sz * 0.08f).toInt(), fill, outline)
            }
            PieceType.KING -> {
                fillOutlinedRect(pixels, w, h, cx - (sz * 0.22f).toInt(), y0 + (sz * 0.34f).toInt(), (sz * 0.44f).toInt(), (sz * 0.36f).toInt(), fill, outline)
                // Cross on top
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

        // Inset board (e.g. padded board on tablet or Lichess)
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
    fun fullGameTrackingWithHighlightsCastlingAndPopupGuard() {
        val tracker = GameStateTracker()
        val realBoard = ChessGame.startPosition()

        // Frame 1: locate board
        val f0 = renderPhoneScreen(realBoard, PieceColor.WHITE)
        val ev1 = tracker.onFrame(f0, 1000L)
        assertTrue(ev1 is TrackerEvent.BoardFoundWaitingForGame)

        // Frame 2: stable starting position -> GameStarted as WHITE, our turn
        val ev2 = tracker.onFrame(f0, 1200L)
        assertTrue("Expected GameStarted, got $ev2", ev2 is TrackerEvent.GameStarted)
        assertEquals(PieceColor.WHITE, (ev2 as TrackerEvent.GameStarted).playerColor)
        assertTrue(ev2.isOurTurn)

        // Frame 3: ReadyForEngineMove
        val ev3 = tracker.onFrame(f0, 1400L)
        assertTrue(ev3 is TrackerEvent.ReadyForEngineMove)

        // Play White's moves & opponent Black's replies including highlights + kingside castling!
        val script = listOf(
            "e2e4", "e7e5",
            "g1f3", "b8c6",
            "f1c4", "g8f6",
            "e1g1", "f8e7" // White castles kingside!
        )

        var timeMs = 2000L
        var lastFrom = -1
        var lastTo = -1

        for ((idx, uci) in script.withIndex()) {
            val isOurMove = (idx % 2 == 0)
            val move = realBoard.findLegalMoveByUci(uci)!!
            if (isOurMove) {
                tracker.notifyOurMoveDispatched(move, timeMs)
                realBoard.makeMove(move)
                lastFrom = move.from
                lastTo = move.to
                val f = renderPhoneScreen(realBoard, PieceColor.WHITE, highlightedSquares = setOf(lastFrom, lastTo))
                // First frame after dispatch sets prev, second confirms stability
                tracker.onFrame(f, timeMs + 200)
                val confirm = tracker.onFrame(f, timeMs + 400)
                assertTrue("Expected OurMoveConfirmed for $uci, got $confirm", confirm is TrackerEvent.OurMoveConfirmed)
                assertEquals(uci, (confirm as TrackerEvent.OurMoveConfirmed).move.toUci())
            } else {
                realBoard.makeMove(move)
                lastFrom = move.from
                lastTo = move.to
                val f = renderPhoneScreen(realBoard, PieceColor.WHITE, highlightedSquares = setOf(lastFrom, lastTo))
                // Need stable frames + debouncing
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

        // Verify internal FEN matches realBoard FEN 100%!
        assertEquals(realBoard.toFen(), tracker.game.toFen())

        // Now simulate Game Over popup appearing over the middle of the board!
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
        // White already played 1. e4 BEFORE user tapped "Yes, Auto-Play"!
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
}
