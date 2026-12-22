package com.autochess.vision

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Per-square visual analysis result, invariant to move highlights (yellow/green/red).
 */
data class SquareObservation(
    val row: Int,
    val col: Int,
    val localBg: Int,
    val fgRatio: Float,
    val fgVerticalSpan: Float,
    val fgHorizontalSpan: Float,
    val fgLum75: Float,
    val fgLumMean: Float,
    val occupied: Boolean,
    val template: FloatArray
) {
    /**
     * Classifies this square as:
     * 0 = EMPTY, 1 = WHITE piece, 2 = BLACK piece
     */
    fun classifyOccupancy(whiteLumThreshold: Float): Int {
        if (!occupied) return OCC_EMPTY
        return if (fgLum75 >= whiteLumThreshold) OCC_WHITE else OCC_BLACK
    }

    /**
     * Confidence in 0..1 for the occupancy/color classification.
     */
    fun confidence(whiteLumThreshold: Float): Float {
        return if (!occupied) {
            ((OCC_FG_RATIO_MIN - fgRatio) / OCC_FG_RATIO_MIN).coerceIn(0.1f, 1.0f)
        } else {
            val occConf = ((fgRatio - OCC_FG_RATIO_MIN) / 0.12f).coerceIn(0.2f, 1.0f)
            val colorMargin = abs(fgLum75 - whiteLumThreshold)
            val colorConf = (colorMargin / 35f).coerceIn(0.15f, 1.0f)
            (occConf * 0.5f + colorConf * 0.5f)
        }
    }

    companion object {
        const val OCC_EMPTY = 0
        const val OCC_WHITE = 1
        const val OCC_BLACK = 2
        const val OCC_FG_RATIO_MIN = 0.135f
        const val TEMPLATE_GRID = 12
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SquareObservation) return false
        return row == other.row && col == other.col && occupied == other.occupied && fgLum75 == other.fgLum75
    }

    override fun hashCode(): Int = (row * 8 + col) * 31 + occupied.hashCode()
}

/**
 * Analyzes all 64 squares of a detected chessboard using per-square border background subtraction.
 *
 * Key invariants that prevent vision mistakes:
 * 1. Background RGB is sampled per-square along safe outer perimeter strips, so yellow last-move
 *    highlights, red check highlights, and green premove highlights are automatically cancelled out.
 * 2. Legal-move hint dots (small circles in center of empty squares) are rejected via minimum
 *    foreground area AND vertical/horizontal span checks.
 * 3. Piece color (White vs Black) uses the 75th-percentile luminance of foreground pixels,
 *    ignoring dark borders/outlines drawn around White pieces on Chess.com themes.
 */
object SquareAnalyzer {

    private const val GRID = SquareObservation.TEMPLATE_GRID
    private const val FG_COLOR_DIST_THRESHOLD = 26f

    fun analyzeBoard(frame: PixelBuffer, rect: BoardRect): Array<SquareObservation> {
        return Array(64) { idx ->
            val row = idx / 8
            val col = idx % 8
            analyzeSquare(frame, rect, row, col)
        }
    }

    fun analyzeSquare(frame: PixelBuffer, rect: BoardRect, row: Int, col: Int): SquareObservation {
        val sq = rect.squareSize
        val x0 = rect.left + col * sq
        val y0 = rect.top + row * sq

        // Sample 8 safe perimeter pixels to get THIS square's exact background (even if highlighted!)
        val bgSamples = IntArray(8)
        bgSamples[0] = frame.getPixel((x0 + sq * 0.50f).roundToInt(), (y0 + sq * 0.04f).roundToInt())
        bgSamples[1] = frame.getPixel((x0 + sq * 0.50f).roundToInt(), (y0 + sq * 0.96f).roundToInt())
        bgSamples[2] = frame.getPixel((x0 + sq * 0.04f).roundToInt(), (y0 + sq * 0.50f).roundToInt())
        bgSamples[3] = frame.getPixel((x0 + sq * 0.96f).roundToInt(), (y0 + sq * 0.50f).roundToInt())
        bgSamples[4] = frame.getPixel((x0 + sq * 0.88f).roundToInt(), (y0 + sq * 0.08f).roundToInt())
        bgSamples[5] = frame.getPixel((x0 + sq * 0.92f).roundToInt(), (y0 + sq * 0.14f).roundToInt())
        bgSamples[6] = frame.getPixel((x0 + sq * 0.12f).roundToInt(), (y0 + sq * 0.92f).roundToInt())
        bgSamples[7] = frame.getPixel((x0 + sq * 0.30f).roundToInt(), (y0 + sq * 0.04f).roundToInt())
        val localBg = PixelBuffer.medianRgb(bgSamples, 8)

        // Scan inner piece core: X in [15%, 85%], Y in [12%, 88%] on a 12x12 grid
        val total = GRID * GRID
        val template = FloatArray(total)
        val fgLumas = FloatArray(total)
        var fgCount = 0
        var minFgX = GRID
        var maxFgX = -1
        var minFgY = GRID
        var maxFgY = -1
        var fgLumSum = 0f

        for (gy in 0 until GRID) {
            val py = (y0 + sq * (0.12f + 0.76f * (gy + 0.5f) / GRID)).roundToInt()
            for (gx in 0 until GRID) {
                val px = (x0 + sq * (0.15f + 0.70f * (gx + 0.5f) / GRID)).roundToInt()
                val pixel = frame.getPixel(px, py)
                val dist = PixelBuffer.colorDist(pixel, localBg)
                val idx = gy * GRID + gx
                if (dist > FG_COLOR_DIST_THRESHOLD) {
                    val lum = PixelBuffer.luma(pixel)
                    fgLumas[fgCount++] = lum
                    fgLumSum += lum
                    if (gx < minFgX) minFgX = gx
                    if (gx > maxFgX) maxFgX = gx
                    if (gy < minFgY) minFgY = gy
                    if (gy > maxFgY) maxFgY = gy
                    template[idx] = 0.25f + 0.75f * (lum / 255f)
                } else {
                    template[idx] = 0f
                }
            }
        }

        val fgRatio = fgCount.toFloat() / total
        val vSpan = if (fgCount > 0) (maxFgY - minFgY + 1).toFloat() / GRID else 0f
        val hSpan = if (fgCount > 0) (maxFgX - minFgX + 1).toFloat() / GRID else 0f

        // Compute 75th-percentile foreground luminance (robust against black outlines on White pieces)
        val fgLum75: Float
        val fgLumMean: Float
        if (fgCount > 0) {
            fgLumas.sort(0, fgCount)
            val idx75 = ((fgCount - 1) * 0.75f).roundToInt().coerceIn(0, fgCount - 1)
            fgLum75 = fgLumas[idx75]
            fgLumMean = fgLumSum / fgCount
        } else {
            fgLum75 = 0f
            fgLumMean = 0f
        }

        // A real chess piece fills >= 13.5% of the core AND spans >= 38% vertically & >= 25% horizontally.
        // Chess.com's legal-move gray dot is small (~4-8% area, ~25% span) so it is cleanly rejected.
        val occupied = fgRatio >= SquareObservation.OCC_FG_RATIO_MIN &&
            vSpan >= 0.38f &&
            hSpan >= 0.25f

        return SquareObservation(
            row = row,
            col = col,
            localBg = localBg,
            fgRatio = fgRatio,
            fgVerticalSpan = vSpan,
            fgHorizontalSpan = hSpan,
            fgLum75 = fgLum75,
            fgLumMean = fgLumMean,
            occupied = occupied,
            template = template
        )
    }

    /**
     * Cosine similarity between two normalized 12x12 foreground piece templates (0..1).
     * Used to identify promoted pieces (Q vs N vs R vs B) using templates captured at Move 0.
     */
    fun templateSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom < 1e-5f) 0f else (dot / denom)
    }
}
