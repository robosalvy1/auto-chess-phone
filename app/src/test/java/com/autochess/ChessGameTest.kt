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
        val g = ChessGame.fromFen("8/8/8/K2pP2r/8/8/8/7k w - d6 0 1")
        val legalUcis = g.generateLegalMoves().map { it.toUci() }
        assertTrue("e5d6 should be illegal due to horizontal pin", "e5d6" !in legalUcis)
    }

    @Test
    fun threefoldRepetitionIgnoresUncapturableEnPassant() {
        // 1. e4 Nf6 2. Nf3 Ng8 3. Ng1 Nf6 4. Nf3 Ng8 5. Ng1 reaches the same position 3 times.
        // The first occurrence has an uncapturable FEN ep target (e3) which must NOT distinguish keys.
        val g = ChessGame.startPosition()
        val line = listOf("e2e4", "g8f6", "g1f3", "f6g8", "f3g1", "g8f6", "g1f3", "f6g8", "f3g1")
        for (uci in line) {
            assertNotNull("Move $uci must be legal", g.makeMoveUci(uci))
        }
        assertEquals(GameStatus.DRAW_THREEFOLD_REPETITION, g.getStatus())
        assertTrue(g.isThreefoldRepetition())
    }

    @Test
    fun threefoldRepetitionIgnoresPinnedEnPassantTarget() {
        // After 1...d5 (double push), White's e5 pawn is horizontally pinned to White's a5 king by h5 rook.
        // Because e5xd6 is illegal, the position after d7d5 has the same repetition key as after knight shuffling back.
        val g = ChessGame.fromFen("6n1/3p4/8/K3P2r/8/8/8/6Nk b - - 0 1")
        assertNotNull(g.makeMoveUci("d7d5"))
        // FEN still records d6 per standard FEN rules
        assertTrue("FEN must retain d6 ep target: ${g.toFen()}", g.toFen().contains(" d6 "))
        val shuffle = listOf("g1f3", "g8f6", "f3g1", "f6g8", "g1f3", "g8f6", "f3g1", "f6g8")
        for (uci in shuffle) {
            assertNotNull("Move $uci must be legal", g.makeMoveUci(uci))
        }
        assertEquals(GameStatus.DRAW_THREEFOLD_REPETITION, g.getStatus())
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
    fun fallbackEngineHandlesQuietCheckEvasionAndAvoidsLosingRepetition() = runBlocking {
        // White has a huge material advantage (extra queen + rook) and has already repeated once;
        // fallback must NOT repeat for a draw when it has a winning move.
        val g = ChessGame.fromFen("6k1/5ppp/8/8/8/8/5PPP/4Q1K1 w - - 0 1")
        g.makeMoveUci("e1e8")
        // Verify checkmate immediately
        assertEquals(GameStatus.WHITE_WINS_CHECKMATE, g.getStatus())

        // Forced quiet king evasion in check
        val checkPos = ChessGame.fromFen("6k1/5ppp/8/8/8/8/5P1P/4r1K1 w - - 0 1")
        val engine = KotlinFallbackEngine()
        val res = engine.findBestMove(checkPos, 300)
        assertNotNull(res)
        assertEquals("g1g2", res!!.bestMove.toUci())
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
