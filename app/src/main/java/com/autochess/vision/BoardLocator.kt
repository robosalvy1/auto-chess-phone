package com.autochess.vision

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

data class BoardVerification(
    val isValid: Boolean,
    val matchingSquares: Int,
    val lightColor: Int,
    val darkColor: Int,
    val contrast: Float,
    val edgeScore: Float
)

data class LocatedBoard(
    val rect: BoardRect,
    val verification: BoardVerification
)

/**
 * Automatically locates an 8x8 chessboard on any Android screen resolution and chess theme
 * (Chess.com, Lichess, etc.) using 8x8 checkerboard perimeter color consistency + grid-line edges.
 * Also acts as a strict guard against game-over popups/modals covering the board.
 */
object BoardLocator {

    private const val MIN_SQUARE_COLOR_DIST = 20f
    private const val COLOR_MATCH_TOLERANCE = 32f
    private const val MIN_VALID_MATCHING_SQUARES = 52
    private const val MIN_LOCATE_MATCHING_SQUARES = 56

    /**
     * Verifies whether [rect] currently contains an unobstructed 8x8 chessboard.
     * Takes ~1ms; safe to run on every frame.
     */
    fun verifyBoard(frame: PixelBuffer, rect: BoardRect): BoardVerification {
        if (rect.size < 160 ||
            rect.left < 0 || rect.top < 0 ||
            rect.right > frame.width || rect.bottom > frame.height
        ) {
            return BoardVerification(false, 0, 0, 0, 0f, 0f)
        }

        val lightSamples = IntArray(32)
        val darkSamples = IntArray(32)
        val squareBgs = IntArray(64)
        var li = 0
        var di = 0

        for (r in 0..7) {
            for (c in 0..7) {
                val bg = sampleSafeSquareBorderColor(frame, rect, r, c)
                squareBgs[r * 8 + c] = bg
                if (((r + c) and 1) == 0) {
                    lightSamples[li++] = bg
                } else {
                    darkSamples[di++] = bg
                }
            }
        }

        val lightColor = PixelBuffer.medianRgb(lightSamples, li)
        val darkColor = PixelBuffer.medianRgb(darkSamples, di)
        val contrast = PixelBuffer.colorDist(lightColor, darkColor)
        if (contrast < MIN_SQUARE_COLOR_DIST) {
            return BoardVerification(false, 0, lightColor, darkColor, contrast, 0f)
        }

        // Require adaptive tolerance scaled slightly with theme contrast
        val tol = (contrast * 0.42f).coerceIn(20f, COLOR_MATCH_TOLERANCE)

        var matches = 0
        var centerMatches = 0
        for (r in 0..7) {
            for (c in 0..7) {
                val bg = squareBgs[r * 8 + c]
                val expected = if (((r + c) and 1) == 0) lightColor else darkColor
                val dist = PixelBuffer.colorDist(bg, expected)
                if (dist <= tol) {
                    matches++
                    if (r in 2..5 && c in 2..5) centerMatches++
                }
            }
        }

        // Also check internal grid transitions across the 7 vertical & 7 horizontal internal boundaries
        val edgeScore = computeGridTransitionScore(frame, rect)

        // Center 4x4 check catches modal game-over popups ("You Won!", "Rematch") that cover the middle
        val isValid = matches >= MIN_VALID_MATCHING_SQUARES &&
            centerMatches >= 11 &&
            edgeScore >= 12f

        return BoardVerification(
            isValid = isValid,
            matchingSquares = matches,
            lightColor = lightColor,
            darkColor = darkColor,
            contrast = contrast,
            edgeScore = edgeScore
        )
    }

    /**
     * Scans the full screenshot to locate the 8x8 chessboard down to pixel accuracy.
     */
    fun locateBoard(frame: PixelBuffer): LocatedBoard? {
        val minDim = min(frame.width, frame.height)
        if (minDim < 200) return null

        // Build candidate (left, size) pairs covering:
        // 1. Full-width edge-to-edge (Chess.com portrait default: left=0, size=width)
        // 2. Centered boards with margins from 1% to 15% on each side
        val xCandidates = mutableListOf<Pair<Int, Int>>()
        xCandidates.add(Pair(0, minDim))
        for (pct in 1..15) {
            val margin = (minDim * pct / 100f).roundToInt()
            val sz = minDim - 2 * margin
            if (sz >= 200) {
                val left = (frame.width - sz) / 2
                xCandidates.add(Pair(left, sz))
            }
        }

        // Also detect sharp vertical board bounds from horizontal gradient peaks
        val detectedX = detectHorizontalSpanByEdges(frame)
        if (detectedX != null) {
            xCandidates.add(0, detectedX)
        }

        var bestRect: BoardRect? = null
        var bestScore = -1f
        var bestVerification: BoardVerification? = null

        for ((candLeft, candSize) in xCandidates) {
            val maxTop = frame.height - candSize
            if (maxTop < 0) continue

            // Coarse scan of `top` using fast 1D horizontal comb filter + checkerboard verification
            val step = (candSize / 48).coerceAtLeast(4)
            var top = 0
            while (top <= maxTop) {
                val rect = BoardRect(candLeft, top, candSize)
                val quickEdge = computeQuickHorizontalEdge(frame, rect)
                if (quickEdge >= 10f) {
                    val ver = verifyBoard(frame, rect)
                    if (ver.matchingSquares >= MIN_LOCATE_MATCHING_SQUARES && ver.contrast >= MIN_SQUARE_COLOR_DIST) {
                        val score = ver.matchingSquares * 10f + ver.edgeScore * 2f + ver.contrast * 0.2f
                        if (score > bestScore) {
                            bestScore = score
                            bestRect = rect
                            bestVerification = ver
                        }
                    }
                }
                top += step
            }

            // If we already found a rock-solid full-width match (60+ squares), refine immediately
            if (bestVerification != null && bestVerification.matchingSquares >= 61 && bestVerification.edgeScore >= 25f) {
                break
            }
        }

        val coarse = bestRect ?: return null
        return refineBoardRect(frame, coarse)
    }

    /**
     * Fine-tunes (left, top, size) to lock directly onto the internal 8x8 grid lines.
     */
    private fun refineBoardRect(frame: PixelBuffer, initial: BoardRect): LocatedBoard? {
        var best = initial
        var bestVer = verifyBoard(frame, best)
        var bestScore = scoreForRefinement(frame, best, bestVer)

        // Refine top first (+/- 14px in 1px steps)
        val baseTop = best.top
        for (dt in -14..14) {
            val t = (baseTop + dt).coerceIn(0, frame.height - best.size)
            val r = BoardRect(best.left, t, best.size)
            val v = verifyBoard(frame, r)
            val s = scoreForRefinement(frame, r, v)
            if (s > bestScore) {
                bestScore = s
                best = r
                bestVer = v
            }
        }

        // Refine left and size (+/- 10px in 2px steps, then 1px)
        val baseLeft = best.left
        val baseSize = best.size
        for (dl in -10..10 step 2) {
            for (ds in -10..10 step 2) {
                val l = (baseLeft + dl).coerceAtLeast(0)
                val sz = (baseSize + ds).coerceAtLeast(180)
                if (l + sz > frame.width || best.top + sz > frame.height) continue
                val r = BoardRect(l, best.top, sz)
                val v = verifyBoard(frame, r)
                val s = scoreForRefinement(frame, r, v)
                if (s > bestScore) {
                    bestScore = s
                    best = r
                    bestVer = v
                }
            }
        }

        // Final 1px polish on left, top, size
        val pLeft = best.left
        val pTop = best.top
        val pSize = best.size
        for (dt in -2..2) {
            for (dl in -2..2) {
                for (ds in -2..2) {
                    val l = (pLeft + dl).coerceAtLeast(0)
                    val t = (pTop + dt).coerceAtLeast(0)
                    val sz = (pSize + ds).coerceAtLeast(180)
                    if (l + sz > frame.width || t + sz > frame.height) continue
                    val r = BoardRect(l, t, sz)
                    val v = verifyBoard(frame, r)
                    val s = scoreForRefinement(frame, r, v)
                    if (s > bestScore) {
                        bestScore = s
                        best = r
                        bestVer = v
                    }
                }
            }
        }

        return if (bestVer.isValid) LocatedBoard(best, bestVer) else null
    }

    private fun scoreForRefinement(frame: PixelBuffer, rect: BoardRect, ver: BoardVerification): Float {
        if (!ver.isValid) return -1f
        val sharpEdge = computeSharpGridBoundaryEnergy(frame, rect)
        return ver.matchingSquares * 12f + sharpEdge * 4f + ver.edgeScore * 2f
    }

    /**
     * Samples 5 safe perimeter points on square (row, col) that avoid rank/file labels
     * (top-left of col 0 & bottom-right of row 7) AND avoid chess pieces (inner core).
     */
    fun sampleSafeSquareBorderColor(frame: PixelBuffer, rect: BoardRect, row: Int, col: Int): Int {
        val sq = rect.squareSize
        val x0 = rect.left + col * sq
        val y0 = rect.top + row * sq

        val samples = IntArray(5)
        // Top-center, bottom-center, left-center, right-center, top-right
        samples[0] = frame.getPixel((x0 + sq * 0.50f).roundToInt(), (y0 + sq * 0.05f).roundToInt())
        samples[1] = frame.getPixel((x0 + sq * 0.50f).roundToInt(), (y0 + sq * 0.95f).roundToInt())
        samples[2] = frame.getPixel((x0 + sq * 0.05f).roundToInt(), (y0 + sq * 0.50f).roundToInt())
        samples[3] = frame.getPixel((x0 + sq * 0.95f).roundToInt(), (y0 + sq * 0.50f).roundToInt())
        samples[4] = frame.getPixel((x0 + sq * 0.88f).roundToInt(), (y0 + sq * 0.12f).roundToInt())
        return PixelBuffer.medianRgb(samples, 5)
    }

    /**
     * Fast check: do the 7 internal horizontal boundaries have strong color transitions across them?
     */
    private fun computeQuickHorizontalEdge(frame: PixelBuffer, rect: BoardRect): Float {
        val sq = rect.squareSize
        var sum = 0f
        var count = 0
        for (line in 1..7) {
            val y = (rect.top + line * sq).roundToInt()
            val yAbove = (y - 3).coerceAtLeast(0)
            val yBelow = (y + 3).coerceAtMost(frame.height - 1)
            for (c in 0..7) {
                val x = (rect.left + (c + 0.5f) * sq).roundToInt()
                sum += PixelBuffer.colorDist(frame.getPixel(x, yAbove), frame.getPixel(x, yBelow))
                count++
            }
        }
        return if (count == 0) 0f else sum / count
    }

    /**
     * Measures color jump across the 7 internal horizontal & 7 internal vertical grid lines
     * specifically near square borders (where pieces do not obscure the checkerboard step).
     */
    private fun computeGridTransitionScore(frame: PixelBuffer, rect: BoardRect): Float {
        val sq = rect.squareSize
        var sum = 0f
        var count = 0

        // Horizontal internal lines (between row r-1 and row r), sampled at col + 0.5 (top/bottom edge)
        for (line in 1..7) {
            val y = (rect.top + line * sq).roundToInt()
            val y1 = (y - 3).coerceAtLeast(0)
            val y2 = (y + 3).coerceAtMost(frame.height - 1)
            for (c in 0..7) {
                val x = (rect.left + (c + 0.5f) * sq).roundToInt()
                sum += PixelBuffer.colorDist(frame.getPixel(x, y1), frame.getPixel(x, y2))
                count++
            }
        }

        // Vertical internal lines (between col c-1 and col c), sampled at row + 0.5 (left/right edge)
        for (line in 1..7) {
            val x = (rect.left + line * sq).roundToInt()
            val x1 = (x - 3).coerceAtLeast(0)
            val x2 = (x + 3).coerceAtMost(frame.width - 1)
            for (r in 0..7) {
                val y = (rect.top + (r + 0.5f) * sq).roundToInt()
                sum += PixelBuffer.colorDist(frame.getPixel(x1, y), frame.getPixel(x2, y))
                count++
            }
        }

        return if (count == 0) 0f else sum / count
    }

    /**
     * Sharpness at exact 1px boundary (+/- 1px across the grid line minus flat interior diff).
     * Maximized precisely when (left, top, size) aligns with the exact pixel seams of the 8x8 grid.
     */
    private fun computeSharpGridBoundaryEnergy(frame: PixelBuffer, rect: BoardRect): Float {
        val sq = rect.squareSize
        var sum = 0f
        var count = 0

        for (line in 1..7) {
            val y = (rect.top + line * sq).roundToInt()
            val yUp = (y - 1).coerceAtLeast(0)
            val yDn = (y + 1).coerceAtMost(frame.height - 1)
            val yIn1 = (y - 4).coerceAtLeast(0)
            val yIn2 = (y + 4).coerceAtMost(frame.height - 1)
            for (c in 0..7) {
                val x = (rect.left + (c + 0.5f) * sq).roundToInt()
                val seam = PixelBuffer.colorDist(frame.getPixel(x, yUp), frame.getPixel(x, yDn))
                val flatPenalty = PixelBuffer.colorDist(frame.getPixel(x, yUp), frame.getPixel(x, yIn1)) +
                    PixelBuffer.colorDist(frame.getPixel(x, yDn), frame.getPixel(x, yIn2))
                sum += seam - 0.5f * flatPenalty
                count++
            }
        }

        for (line in 1..7) {
            val x = (rect.left + line * sq).roundToInt()
            val xL = (x - 1).coerceAtLeast(0)
            val xR = (x + 1).coerceAtMost(frame.width - 1)
            val xIn1 = (x - 4).coerceAtLeast(0)
            val xIn2 = (x + 4).coerceAtMost(frame.width - 1)
            for (r in 0..7) {
                val y = (rect.top + (r + 0.5f) * sq).roundToInt()
                val seam = PixelBuffer.colorDist(frame.getPixel(xL, y), frame.getPixel(xR, y))
                val flatPenalty = PixelBuffer.colorDist(frame.getPixel(xL, y), frame.getPixel(xIn1, y)) +
                    PixelBuffer.colorDist(frame.getPixel(xR, y), frame.getPixel(xIn2, y))
                sum += seam - 0.5f * flatPenalty
                count++
            }
        }

        return if (count == 0) 0f else sum / count
    }

    /**
     * Optional helper: detects horizontal board boundaries using 1D vertical edge energy
     * in the central band of the screen (helps if board has uneven padding).
     */
    private fun detectHorizontalSpanByEdges(frame: PixelBuffer): Pair<Int, Int>? {
        val yStart = (frame.height * 0.22f).roundToInt()
        val yEnd = (frame.height * 0.78f).roundToInt()
        if (yEnd <= yStart + 50) return null

        val gx = FloatArray(frame.width)
        for (x in 1 until frame.width - 1) {
            var acc = 0f
            var y = yStart
            var n = 0
            while (y < yEnd) {
                acc += PixelBuffer.colorDist(frame.getPixel(x - 1, y), frame.getPixel(x + 1, y))
                n++
                y += 8
            }
            gx[x] = if (n > 0) acc / n else 0f
        }

        // Look for 7 equally spaced peaks
        var bestLeft = -1
        var bestSize = -1
        var bestComb = 0f
        val minSize = (min(frame.width, frame.height) * 0.65f).roundToInt()
        val maxSize = min(frame.width, frame.height)
        val sizeStep = 8

        var sz = maxSize
        while (sz >= minSize) {
            val maxLeft = frame.width - sz
            var l = 0
            while (l <= maxLeft) {
                var comb = 0f
                for (k in 1..7) {
                    val x = (l + k * sz / 8f).roundToInt().coerceIn(1, frame.width - 2)
                    comb += maxOf(gx[x - 1], gx[x], gx[x + 1])
                }
                if (comb > bestComb) {
                    bestComb = comb
                    bestLeft = l
                    bestSize = sz
                }
                l += 4
            }
            sz -= sizeStep
        }

        return if (bestLeft >= 0 && bestComb > 80f) Pair(bestLeft, bestSize) else null
    }
}
