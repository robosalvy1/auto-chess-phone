package com.autochess.vision

import com.autochess.chess.PieceColor
import com.autochess.chess.PieceType
import com.autochess.chess.Square
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure JVM/Android-compatible ARGB pixel buffer for fast, testable board vision.
 */
class PixelBuffer(
    val width: Int,
    val height: Int,
    val pixels: IntArray
) {
    init {
        require(pixels.size >= width * height) {
            "Pixel array too small: ${pixels.size} < ${width * height}"
        }
    }

    fun getPixel(x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return pixels[cy * width + cx]
    }

    /**
     * Computes average per-channel absolute difference between two frames inside a board rect.
     * Used to ensure piece-slide animations have finished before reading a move.
     */
    fun meanDiffInside(other: PixelBuffer, rect: BoardRect, step: Int = 8): Float {
        if (width != other.width || height != other.height) return 255f
        val xEnd = (rect.left + rect.size).coerceAtMost(width - 1)
        val yEnd = (rect.top + rect.size).coerceAtMost(height - 1)
        val xStart = rect.left.coerceAtLeast(0)
        val yStart = rect.top.coerceAtLeast(0)
        if (xEnd <= xStart || yEnd <= yStart) return 255f

        var sum = 0L
        var count = 0
        var y = yStart
        while (y < yEnd) {
            val rowOff = y * width
            var x = xStart
            while (x < xEnd) {
                val p1 = pixels[rowOff + x]
                val p2 = other.pixels[rowOff + x]
                sum += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                sum += abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                sum += abs((p1 and 0xFF) - (p2 and 0xFF))
                count += 3
                x += step
            }
            y += step
        }
        return if (count == 0) 255f else sum.toFloat() / count
    }

    companion object {
        fun r(argb: Int): Int = (argb shr 16) and 0xFF
        fun g(argb: Int): Int = (argb shr 8) and 0xFF
        fun b(argb: Int): Int = argb and 0xFF

        fun rgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        fun luma(argb: Int): Float {
            val rv = (argb shr 16) and 0xFF
            val gv = (argb shr 8) and 0xFF
            val bv = argb and 0xFF
            return 0.299f * rv + 0.587f * gv + 0.114f * bv
        }

        fun colorDist(c1: Int, c2: Int): Float {
            val dr = r(c1) - r(c2)
            val dg = g(c1) - g(c2)
            val db = b(c1) - b(c2)
            return sqrt((dr * dr + dg * dg + db * db).toFloat())
        }

        fun medianRgb(samples: IntArray, count: Int = samples.size): Int {
            if (count <= 0) return 0
            val rs = IntArray(count)
            val gs = IntArray(count)
            val bs = IntArray(count)
            for (i in 0 until count) {
                val c = samples[i]
                rs[i] = r(c)
                gs[i] = g(c)
                bs[i] = b(c)
            }
            rs.sort()
            gs.sort()
            bs.sort()
            val mid = count / 2
            return rgb(rs[mid], gs[mid], bs[mid])
        }
    }
}

/**
 * Screen coordinates of the detected 8x8 chessboard.
 */
data class BoardRect(
    val left: Int,
    val top: Int,
    val size: Int
) {
    val right: Int get() = left + size
    val bottom: Int get() = top + size
    val squareSize: Float get() = size / 8f

    /**
     * Converts a visual grid cell (row 0 = top row on screen, col 0 = left col on screen)
     * into a Chess square index (0..63) depending on which color is at the bottom of the screen.
     */
    fun screenCellToChessSquare(row: Int, col: Int, playerColor: PieceColor): Int {
        return if (playerColor == PieceColor.WHITE) {
            Square.of(file = col, rank = 7 - row)
        } else {
            Square.of(file = 7 - col, rank = row)
        }
    }

    /**
     * Converts a Chess square index (0..63) into visual grid (row, col).
     */
    fun chessSquareToScreenCell(chessSquare: Int, playerColor: PieceColor): Pair<Int, Int> {
        val file = Square.fileOf(chessSquare)
        val rank = Square.rankOf(chessSquare)
        return if (playerColor == PieceColor.WHITE) {
            Pair(7 - rank, file)
        } else {
            Pair(rank, 7 - file)
        }
    }

    /**
     * Exact screen (x, y) center to tap for a given Chess square.
     */
    fun squareCenter(chessSquare: Int, playerColor: PieceColor): Pair<Float, Float> {
        val (row, col) = chessSquareToScreenCell(chessSquare, playerColor)
        val x = left + (col + 0.5f) * squareSize
        val y = top + (row + 0.5f) * squareSize
        return Pair(x, y)
    }

    /**
     * Screen (x, y) to tap inside Chess.com's vertical pawn promotion menu.
     * On Chess.com Android, promoting on rank 8 (top row = 0) opens a vertical popup going downward:
     * row 0 = Queen, row 1 = Knight, row 2 = Rook, row 3 = Bishop.
     */
    fun promotionTapCenter(toSquare: Int, promotion: PieceType, playerColor: PieceColor): Pair<Float, Float> {
        val (row, col) = chessSquareToScreenCell(toSquare, playerColor)
        val offset = when (promotion) {
            PieceType.QUEEN -> 0
            PieceType.KNIGHT -> 1
            PieceType.ROOK -> 2
            PieceType.BISHOP -> 3
            else -> 0
        }
        val targetRow = if (row == 0) (row + offset).coerceIn(0, 7) else (row - offset).coerceIn(0, 7)
        val x = left + (col + 0.5f) * squareSize
        val y = top + (targetRow + 0.5f) * squareSize
        return Pair(x, y)
    }

    fun cellBounds(row: Int, col: Int): IntArray {
        val x0 = (left + col * squareSize).roundToInt()
        val y0 = (top + row * squareSize).roundToInt()
        val x1 = (left + (col + 1) * squareSize).roundToInt()
        val y1 = (top + (row + 1) * squareSize).roundToInt()
        return intArrayOf(x0, y0, x1, y1)
    }
}
