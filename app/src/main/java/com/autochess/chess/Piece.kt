package com.autochess.chess

enum class PieceColor {
    WHITE,
    BLACK;

    fun opposite(): PieceColor = if (this == WHITE) BLACK else WHITE
}

enum class PieceType(val uciChar: Char, val symbol: Char, val valueCp: Int) {
    PAWN('p', 'P', 100),
    KNIGHT('n', 'N', 320),
    BISHOP('b', 'B', 330),
    ROOK('r', 'R', 500),
    QUEEN('q', 'Q', 900),
    KING('k', 'K', 20000);

    companion object {
        fun fromChar(c: Char): PieceType? = when (c.lowercaseChar()) {
            'p' -> PAWN
            'n' -> KNIGHT
            'b' -> BISHOP
            'r' -> ROOK
            'q' -> QUEEN
            'k' -> KING
            else -> null
        }
    }
}

/**
 * Piece encoding stored in board[0..63]:
 * 0 = EMPTY
 * 1..6 = White Pawn, Knight, Bishop, Rook, Queen, King
 * 7..12 = Black Pawn, Knight, Bishop, Rook, Queen, King
 */
object Piece {
    const val EMPTY = 0
    const val WP = 1
    const val WN = 2
    const val WB = 3
    const val WR = 4
    const val WQ = 5
    const val WK = 6
    const val BP = 7
    const val BN = 8
    const val BB = 9
    const val BR = 10
    const val BQ = 11
    const val BK = 12

    fun of(color: PieceColor, type: PieceType): Int {
        val base = when (type) {
            PieceType.PAWN -> 1
            PieceType.KNIGHT -> 2
            PieceType.BISHOP -> 3
            PieceType.ROOK -> 4
            PieceType.QUEEN -> 5
            PieceType.KING -> 6
        }
        return if (color == PieceColor.WHITE) base else base + 6
    }

    fun isWhite(piece: Int): Boolean = piece in WP..WK
    fun isBlack(piece: Int): Boolean = piece in BP..BK
    fun isColor(piece: Int, color: PieceColor): Boolean =
        if (color == PieceColor.WHITE) isWhite(piece) else isBlack(piece)

    fun colorOf(piece: Int): PieceColor? = when {
        isWhite(piece) -> PieceColor.WHITE
        isBlack(piece) -> PieceColor.BLACK
        else -> null
    }

    fun typeOf(piece: Int): PieceType? = when (piece) {
        WP, BP -> PieceType.PAWN
        WN, BN -> PieceType.KNIGHT
        WB, BB -> PieceType.BISHOP
        WR, BR -> PieceType.ROOK
        WQ, BQ -> PieceType.QUEEN
        WK, BK -> PieceType.KING
        else -> null
    }

    fun toFenChar(piece: Int): Char = when (piece) {
        WP -> 'P'
        WN -> 'N'
        WB -> 'B'
        WR -> 'R'
        WQ -> 'Q'
        WK -> 'K'
        BP -> 'p'
        BN -> 'n'
        BB -> 'b'
        BR -> 'r'
        BQ -> 'q'
        BK -> 'k'
        else -> '.'
    }

    fun fromFenChar(c: Char): Int = when (c) {
        'P' -> WP
        'N' -> WN
        'B' -> WB
        'R' -> WR
        'Q' -> WQ
        'K' -> WK
        'p' -> BP
        'n' -> BN
        'b' -> BB
        'r' -> BR
        'q' -> BQ
        'k' -> BK
        else -> EMPTY
    }
}

/**
 * Square indexing:
 * sq = rank * 8 + file
 * rank 0 = Chess rank '1' (White's back rank)
 * rank 7 = Chess rank '8' (Black's back rank)
 * file 0 = 'a', file 7 = 'h'
 */
object Square {
    fun of(file: Int, rank: Int): Int = rank * 8 + file
    fun fileOf(sq: Int): Int = sq and 7
    fun rankOf(sq: Int): Int = sq ushr 3

    fun toAlgebraic(sq: Int): String {
        val f = ('a'.code + fileOf(sq)).toChar()
        val r = ('1'.code + rankOf(sq)).toChar()
        return "$f$r"
    }

    fun fromAlgebraic(str: String): Int {
        require(str.length == 2) { "Invalid square: $str" }
        val file = str[0] - 'a'
        val rank = str[1] - '1'
        require(file in 0..7 && rank in 0..7) { "Square out of bounds: $str" }
        return of(file, rank)
    }

    const val A1 = 0
    const val B1 = 1
    const val C1 = 2
    const val D1 = 3
    const val E1 = 4
    const val F1 = 5
    const val G1 = 6
    const val H1 = 7

    const val A8 = 56
    const val B8 = 57
    const val C8 = 58
    const val D8 = 59
    const val E8 = 60
    const val F8 = 61
    const val G8 = 62
    const val H8 = 63
}
