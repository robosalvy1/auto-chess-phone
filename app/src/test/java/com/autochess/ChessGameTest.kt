package com.autochess

import com.autochess.chess.ChessGame
import com.autochess.chess.GameStatus
import com.autochess.engine.KotlinFallbackEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChessGameTest {

    private fun perft(game: ChessGame, depth: Int): Long {
        if (depth == 0) return 1L
        val moves = game.generateLegalMoves()
        if (depth == 1) return moves.size.toLong()
        var nodes = 0L
        for (m in moves) {
            val next = game.copy()
            next.makeMove(m)
            nodes += perft(next, depth - 1)
        }
        return nodes
    }

    @Test
    fun perftStartPositionDepth1To4() {
        val g = ChessGame.startPosition()
        assertEquals(20L, perft(g, 1))
        assertEquals(400L, perft(g, 2))
        assertEquals(8902L, perft(g, 3))
        assertEquals(197281L, perft(g, 4))
    }

    @Test
    fun perftKiwipeteTorturePositionDepth1To3() {
        val g = ChessGame.fromFen("r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1")
        assertEquals(48L, perft(g, 1))
        assertEquals(2039L, perft(g, 2))
        assertEquals(97862L, perft(g, 3))
    }

    @Test
    fun enPassantHorizontalPinIsIllegal() {
        // White king on a5, Black rook on h5, White pawn on d5, Black pawn just pushed e7-e5.
        // Capturing dxe6 en passant would remove BOTH d5 and e5 pawns, exposing a5 king to h5 rook!
        val g = ChessGame.fromFen("8/8/8/K2pP2r/8/8/8/7k w - d6 0 1")
        val legalUcis = g.generateLegalMoves().map { it.toUci() }
        assertTrue("e5d6 should be illegal due to horizontal pin", "e5d6" !in legalUcis)
    }

    @Test
    fun scholarsMateDetectionAndFallbackEngineFindsMate() = runBlocking {
        val g = ChessGame.fromFen("r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4")
        val engine = KotlinFallbackEngine()
        val result = engine.findBestMove(g, 400)
        assertNotNull(result)
        assertEquals("h5f7", result!!.bestMove.toUci())

        g.makeMove(result.bestMove)
        assertEquals(GameStatus.WHITE_WINS_CHECKMATE, g.getStatus())
    }

    @Test
    fun fenRoundtripAndCastlingAndEnPassant() {
        val g = ChessGame.startPosition()
        val line = listOf("e2e4", "c7c5", "g1f3", "d7d6", "f1b5", "c8d7", "e1g1")
        for (uci in line) {
            assertNotNull("Move $uci must be legal", g.makeMoveUci(uci))
        }
        val fen = g.toFen()
        val reloaded = ChessGame.fromFen(fen)
        assertEquals(fen, reloaded.toFen())
    }
}
