package com.autochess.chess

data class Move(
    val from: Int,
    val to: Int,
    val promotion: PieceType? = null,
    val isCapture: Boolean = false,
    val isEnPassant: Boolean = false,
    val isCastleKingside: Boolean = false,
    val isCastleQueenside: Boolean = false,
    val isDoublePawnPush: Boolean = false
) {
    fun toUci(): String {
        val promo = promotion?.uciChar?.toString() ?: ""
        return "${Square.toAlgebraic(from)}${Square.toAlgebraic(to)}$promo"
    }

    fun toDisplayString(): String {
        val arrow = if (isCapture) "×" else "→"
        val promo = promotion?.let { "=${it.symbol}" } ?: ""
        return "${Square.toAlgebraic(from)}$arrow${Square.toAlgebraic(to)}$promo"
    }

    override fun toString(): String = toUci()
}
