package com.duckchess.live.vision

import android.graphics.Bitmap
import android.graphics.Rect
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-scale 8x8 digital chessboard locator using integral-image checkerboard
 * parity separation + 7 internal grid-line harmonics + full-res 1D edge snapping.
 *
 * Explicitly supports full-width mobile boards (x0 = 0, size = screenWidth),
 * low-luma-contrast Blue/Icy color themes, fast cached-region scroll invalidation,
 * and center Game-Over modal occlusion detection.
 */
object BoardDetector {
    data class DetectedRegion(
        val left: Int,
        val top: Int,
        val size: Int,
        val confidence: Float
    ) {
        fun toRect(): Rect = Rect(left, top, left + size, top + size)
    }

    private val TILE_SAMPLE_OFFSETS = floatArrayOf(0.18f, 0.31f, 0.44f, 0.56f, 0.69f, 0.82f)
    private val STRIP_NEAR_OFFSETS = floatArrayOf(0.09f, 0.17f)
    private val STRIP_FAR_OFFSETS = floatArrayOf(0.83f, 0.91f)
    private val STRIP_CROSS_OFFSETS = floatArrayOf(0.24f, 0.41f, 0.59f, 0.76f)

    fun locateBoard(bitmap: Bitmap): DetectedRegion? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return locateBoard(pixels, w, h)
    }

    fun locateBoard(pixels: IntArray, origW: Int, origH: Int): DetectedRegion? {
        if (origW < 160 || origH < 160 || pixels.size < origW * origH) return null

        val maxDim = max(origW, origH)
        val scale = min(1f, 224f / maxDim)
        val sw: Int
        val sh: Int
        val sPixels: IntArray
        if (scale < 1f) {
            sw = max(44, (origW * scale).roundToInt())
            sh = max(44, (origH * scale).roundToInt())
            sPixels = resizeBox(pixels, origW, origH, sw, sh)
        } else {
            sw = origW
            sh = origH
            sPixels = pixels
        }

        val minSide = min(sw, sh)
        if (minSide < 44) return null

        // Build integral images for R, G, B and chroma-aware |gx|, |gy|
        val stride = sw + 1
        val rInt = FloatArray((sh + 1) * stride)
        val gInt = FloatArray((sh + 1) * stride)
        val bInt = FloatArray((sh + 1) * stride)
        val gxInt = FloatArray((sh + 1) * stride)
        val gyInt = FloatArray((sh + 1) * stride)
        val gray = FloatArray(sw * sh)

        for (y in 0 until sh) {
            var rRow = 0f
            var gRow = 0f
            var bRow = 0f
            var gxRow = 0f
            var gyRow = 0f
            val yOff = y * sw
            val intOff = (y + 1) * stride
            val prevIntOff = y * stride
            for (x in 0 until sw) {
                val c = sPixels[yOff + x]
                val r = ((c shr 16) and 0xFF).toFloat()
                val g = ((c shr 8) and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val l = 0.299f * r + 0.587f * g + 0.114f * b
                gray[yOff + x] = l

                val gx = if (x > 0) {
                    val cp = sPixels[yOff + x - 1]
                    val dl = abs(l - gray[yOff + x - 1])
                    val dc = max(
                        abs(r - ((cp shr 16) and 0xFF).toFloat()),
                        max(
                            abs(g - ((cp shr 8) and 0xFF).toFloat()),
                            abs(b - (cp and 0xFF).toFloat())
                        )
                    )
                    max(dl, 0.65f * dc)
                } else 0f

                val gy = if (y > 0) {
                    val cu = sPixels[(y - 1) * sw + x]
                    val dl = abs(l - gray[(y - 1) * sw + x])
                    val dc = max(
                        abs(r - ((cu shr 16) and 0xFF).toFloat()),
                        max(
                            abs(g - ((cu shr 8) and 0xFF).toFloat()),
                            abs(b - (cu and 0xFF).toFloat())
                        )
                    )
                    max(dl, 0.65f * dc)
                } else 0f

                rRow += r
                gRow += g
                bRow += b
                gxRow += gx
                gyRow += gy

                val idx = intOff + x + 1
                val pIdx = prevIntOff + x + 1
                rInt[idx] = rInt[pIdx] + rRow
                gInt[idx] = gInt[pIdx] + gRow
                bInt[idx] = bInt[pIdx] + bRow
                gxInt[idx] = gxInt[pIdx] + gxRow
                gyInt[idx] = gyInt[pIdx] + gyRow
            }
        }

        data class Cand(val weighted: Float, val raw: Float, val between: Float, val x: Int, val y: Int, val s: Int)

        val topCandidates = ArrayList<Cand>()
        val sizeStep = max(4, (minSide / 40f).roundToInt())
        val minCand = max(44, (minSide * 0.35f).roundToInt())

        // Always include full minSide (for edge-to-edge mobile chessboards!)
        val sizes = ArrayList<Int>()
        var sCur = minCand
        while (sCur <= minSide) {
            sizes.add(sCur)
            sCur += sizeStep
        }
        if (sizes.isEmpty() || sizes.last() != minSide) {
            sizes.add(minSide)
        }

        for (size in sizes) {
            val posStep = max(3, (size / 14f).roundToInt())
            var bestForSize: Cand? = null
            var y = 0
            while (y <= sh - size) {
                var x = 0
                while (x <= sw - size) {
                    val eval = evalBox(x, y, size, sw, sh, stride, rInt, gInt, bInt, gxInt, gyInt, useMedian = false)
                    val weighted = eval.score * (size.toFloat() / minSide).pow(1.2f)
                    if (bestForSize == null || weighted > bestForSize.weighted) {
                        bestForSize = Cand(weighted, eval.raw, eval.between, x, y, size)
                    }
                    if (x == sw - size) break
                    x = min(sw - size, x + posStep)
                }
                if (y == sh - size) break
                y = min(sh - size, y + posStep)
            }
            if (bestForSize != null) topCandidates.add(bestForSize)
        }

        if (topCandidates.isEmpty()) return null
        topCandidates.sortByDescending { it.weighted }

        var bestFine: Cand? = null
        val finePool = topCandidates.take(3)
        for (c in finePool) {
            val pr = max(4, (c.s / 12f).roundToInt())
            val sr = max(4, sizeStep * 2)
            val sStart = max(44, c.s - sr)
            val sEnd = min(minSide, c.s + sr)
            val coarseHits = ArrayList<Cand>()
            var cs = sStart
            while (cs <= sEnd) {
                val yMin = max(0, c.y - pr)
                val yMax = min(sh - cs, c.y + pr)
                val xMin = max(0, c.x - pr)
                val xMax = min(sw - cs, c.x + pr)
                var cy = yMin
                while (cy <= yMax) {
                    var cx = xMin
                    while (cx <= xMax) {
                        val eval = evalBox(cx, cy, cs, sw, sh, stride, rInt, gInt, bInt, gxInt, gyInt, useMedian = false)
                        val wScore = eval.score * (cs.toFloat() / minSide).pow(0.5f)
                        coarseHits.add(Cand(wScore, eval.raw, eval.between, cx, cy, cs))
                        cx += 2
                    }
                    cy += 2
                }
                cs += 2
            }
            coarseHits.sortByDescending { it.weighted }
            for (sub in coarseHits.take(20)) {
                val eval = evalBox(sub.x, sub.y, sub.s, sw, sh, stride, rInt, gInt, bInt, gxInt, gyInt, useMedian = true)
                val wScore = eval.score * (sub.s.toFloat() / minSide).pow(0.5f)
                if (bestFine == null || wScore > bestFine.weighted) {
                    bestFine = Cand(wScore, eval.raw, eval.between, sub.x, sub.y, sub.s)
                }
            }
        }

        val fine = bestFine ?: return null
        if (fine.raw < 1.35f || fine.between < 15.0f) return null

        // Polish +/- 2px
        val fx = fine.x
        val fy = fine.y
        val fs = fine.s
        var bestPolish = fine
        for (ps in max(44, fs - 2)..min(minSide, fs + 2)) {
            for (py in max(0, fy - 2)..min(sh - ps, fy + 2)) {
                for (px in max(0, fx - 2)..min(sw - ps, fx + 2)) {
                    val eval = evalBox(px, py, ps, sw, sh, stride, rInt, gInt, bInt, gxInt, gyInt, useMedian = true)
                    val wScore = eval.score * (ps.toFloat() / minSide).pow(0.5f)
                    if (wScore > bestPolish.weighted) {
                        bestPolish = Cand(wScore, eval.raw, eval.between, px, py, ps)
                    }
                }
            }
        }
        if (bestPolish.raw < 1.35f || bestPolish.between < 15.0f) return null

        val invScale = origW.toFloat() / sw
        val left0 = max(0, (bestPolish.x * invScale).roundToInt())
        val top0 = max(0, (bestPolish.y * invScale).roundToInt())
        val size0 = min(
            max(160, (bestPolish.s * invScale).roundToInt()),
            min(origW - left0, origH - top0)
        )

        val snapped = snapBoardFullRes(pixels, origW, origH, left0, top0, size0, invScale)
        return DetectedRegion(snapped[0], snapped[1], snapped[2], bestPolish.raw)
    }

    /**
     * Fast cached-region validation checking bounds, overall checkerboard parity separation,
     * 4-edge (row 0, row 7, col 0, col 7) parity, and sub-cell boundary-strip parity so even
     * a fractional 0.25..2 rank webpage scroll immediately returns false.
     */
    fun verifyCachedRegion(
        pixels: IntArray,
        origW: Int,
        origH: Int,
        region: DetectedRegion
    ): Boolean {
        if (origW < 160 || origH < 160 || pixels.size < origW * origH) return false
        val left = region.left
        val top = region.top
        val size = region.size
        if (size < 120 || left < 0 || top < 0 || left + size > origW || top + size > origH) return false

        val cell = size / 8f
        val tileR = FloatArray(64)
        val tileG = FloatArray(64)
        val tileB = FloatArray(64)
        val lr = FloatArray(32)
        val lg = FloatArray(32)
        val lb = FloatArray(32)
        val dr = FloatArray(32)
        val dg = FloatArray(32)
        val db = FloatArray(32)
        var li = 0
        var di = 0

        val nSamples = TILE_SAMPLE_OFFSETS.size * TILE_SAMPLE_OFFSETS.size
        val invSamples = 1f / nSamples.toFloat()

        for (r in 0 until 8) {
            val yBase = top + r * cell
            for (c in 0 until 8) {
                val xBase = left + c * cell
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (oy in TILE_SAMPLE_OFFSETS) {
                    val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                    val rowOff = py * origW
                    for (ox in TILE_SAMPLE_OFFSETS) {
                        val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                        val argb = pixels[rowOff + px]
                        sr += ((argb shr 16) and 0xFF).toFloat()
                        sg += ((argb shr 8) and 0xFF).toFloat()
                        sb += (argb and 0xFF).toFloat()
                    }
                }
                val mr = sr * invSamples
                val mg = sg * invSamples
                val mb = sb * invSamples
                val tIdx = r * 8 + c
                tileR[tIdx] = mr
                tileG[tIdx] = mg
                tileB[tIdx] = mb
                if (((r + c) and 1) == 0) {
                    lr[li] = mr; lg[li] = mg; lb[li] = mb; li++
                } else {
                    dr[di] = mr; dg[di] = mg; db[di] = mb; di++
                }
            }
        }

        val fc0 = median32(lr)
        val fc1 = median32(lg)
        val fc2 = median32(lb)
        val sc0 = median32(dr)
        val sc1 = median32(dg)
        val sc2 = median32(db)

        val dr0 = fc0 - sc0
        val dg0 = fc1 - sc1
        val db0 = fc2 - sc2
        val between = sqrt(dr0 * dr0 + dg0 * dg0 + db0 * db0)
        if (between < 14.0f) return false

        val d0 = FloatArray(32)
        val d1 = FloatArray(32)
        for (i in 0 until 32) {
            val l0 = lr[i] - fc0; val l1 = lg[i] - fc1; val l2 = lb[i] - fc2
            val k0 = dr[i] - sc0; val k1 = dg[i] - sc1; val k2 = db[i] - sc2
            d0[i] = sqrt(l0 * l0 + l1 * l1 + l2 * l2)
            d1[i] = sqrt(k0 * k0 + k1 * k1 + k2 * k2)
        }
        Arrays.sort(d0)
        Arrays.sort(d1)
        val medWithin = 0.5f * (0.5f * (d0[15] + d0[16]) + 0.5f * (d1[15] + d1[16]))
        val p75Within = 0.5f * (d0[24] + d1[24])
        val wComb = 0.6f * medWithin + 0.4f * p75Within

        val denom = between * between + 1e-5f

        // Compute piece-free tile background border samples (upper strip + mid-sides) so an outer rank/file
        // where 4 dark pieces happen to sit on all 4 light squares (e.g. rnb1r1k1 on rank 8) still exhibits
        // true tile background alternation, while off-board scrolled headers/footers have ~0 parity on both.
        val bgTileR = FloatArray(64)
        val bgTileG = FloatArray(64)
        val bgTileB = FloatArray(64)
        val sideMidY = floatArrayOf(0.32f, 0.50f)
        val sideBorderX = floatArrayOf(0.09f, 0.91f)
        val invBgSamples = 1f / 12f
        for (r in 0 until 8) {
            val yBase = top + r * cell
            for (c in 0 until 8) {
                val xBase = left + c * cell
                var sr = 0f; var sg = 0f; var sb = 0f
                for (oy in STRIP_NEAR_OFFSETS) {
                    val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                    val rowOff = py * origW
                    for (ox in STRIP_CROSS_OFFSETS) {
                        val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                        val argb = pixels[rowOff + px]
                        sr += ((argb shr 16) and 0xFF).toFloat()
                        sg += ((argb shr 8) and 0xFF).toFloat()
                        sb += (argb and 0xFF).toFloat()
                    }
                }
                for (oy in sideMidY) {
                    val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                    val rowOff = py * origW
                    for (ox in sideBorderX) {
                        val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                        val argb = pixels[rowOff + px]
                        sr += ((argb shr 16) and 0xFF).toFloat()
                        sg += ((argb shr 8) and 0xFF).toFloat()
                        sb += (argb and 0xFF).toFloat()
                    }
                }
                val idx = r * 8 + c
                bgTileR[idx] = sr * invBgSamples
                bgTileG[idx] = sg * invBgSamples
                bgTileB[idx] = sb * invBgSamples
            }
        }

        fun rowEdgeParityFrom(srcR: FloatArray, srcG: FloatArray, srcB: FloatArray, r: Int): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            for (c in 0 until 8) {
                val idx = r * 8 + c
                if (((r + c) and 1) == 0) {
                    er += srcR[idx]; eg += srcG[idx]; eb += srcB[idx]
                } else {
                    or0 += srcR[idx]; og += srcG[idx]; ob += srcB[idx]
                }
            }
            val dR = (er - or0) * 0.25f
            val dG = (eg - og) * 0.25f
            val dB = (eb - ob) * 0.25f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        fun colEdgeParityFrom(srcR: FloatArray, srcG: FloatArray, srcB: FloatArray, c: Int): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            for (r in 0 until 8) {
                val idx = r * 8 + c
                if (((r + c) and 1) == 0) {
                    er += srcR[idx]; eg += srcG[idx]; eb += srcB[idx]
                } else {
                    or0 += srcR[idx]; og += srcG[idx]; ob += srcB[idx]
                }
            }
            val dR = (er - or0) * 0.25f
            val dG = (eg - og) * 0.25f
            val dB = (eb - ob) * 0.25f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        val edgeRow0 = max(rowEdgeParityFrom(tileR, tileG, tileB, 0), rowEdgeParityFrom(bgTileR, bgTileG, bgTileB, 0))
        val edgeRow7 = max(rowEdgeParityFrom(tileR, tileG, tileB, 7), rowEdgeParityFrom(bgTileR, bgTileG, bgTileB, 7))
        val edgeCol0 = max(colEdgeParityFrom(tileR, tileG, tileB, 0), colEdgeParityFrom(bgTileR, bgTileG, bgTileB, 0))
        val edgeCol7 = max(colEdgeParityFrom(tileR, tileG, tileB, 7), colEdgeParityFrom(bgTileR, bgTileG, bgTileB, 7))

        val minEdgeParity = min(min(edgeRow0, edgeRow7), min(edgeCol0, edgeCol7))
        if (minEdgeParity < 0.22f) return false

        val edgeFactor = (minEdgeParity / 0.22f).coerceIn(0.04f, 1.0f).pow(2)
        val raw = (between / (5.0f + wComb)) * edgeFactor
        if (raw < 1.18f) return false

        // Sub-cell boundary-strip parity: catches fractional 0.20..0.80 rank/file scrolls
        // where cell interiors still partially separate, but top/bottom or left/right quarter
        // strips cross into the adjacent rank/file (inverting parity sign).
        fun horizontalStripParity(yOffsets: FloatArray): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            val invCellSamples = 1f / (yOffsets.size * STRIP_CROSS_OFFSETS.size).toFloat()
            for (r in 0 until 8) {
                val yBase = top + r * cell
                for (c in 0 until 8) {
                    val xBase = left + c * cell
                    var sr = 0f; var sg = 0f; var sb = 0f
                    for (oy in yOffsets) {
                        val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                        val rowOff = py * origW
                        for (ox in STRIP_CROSS_OFFSETS) {
                            val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                            val argb = pixels[rowOff + px]
                            sr += ((argb shr 16) and 0xFF).toFloat()
                            sg += ((argb shr 8) and 0xFF).toFloat()
                            sb += (argb and 0xFF).toFloat()
                        }
                    }
                    if (((r + c) and 1) == 0) {
                        er += sr * invCellSamples; eg += sg * invCellSamples; eb += sb * invCellSamples
                    } else {
                        or0 += sr * invCellSamples; og += sg * invCellSamples; ob += sb * invCellSamples
                    }
                }
            }
            val dR = (er - or0) / 32f
            val dG = (eg - og) / 32f
            val dB = (eb - ob) / 32f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        fun verticalStripParity(xOffsets: FloatArray): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            val invCellSamples = 1f / (xOffsets.size * STRIP_CROSS_OFFSETS.size).toFloat()
            for (r in 0 until 8) {
                val yBase = top + r * cell
                for (c in 0 until 8) {
                    val xBase = left + c * cell
                    var sr = 0f; var sg = 0f; var sb = 0f
                    for (oy in STRIP_CROSS_OFFSETS) {
                        val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                        val rowOff = py * origW
                        for (ox in xOffsets) {
                            val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                            val argb = pixels[rowOff + px]
                            sr += ((argb shr 16) and 0xFF).toFloat()
                            sg += ((argb shr 8) and 0xFF).toFloat()
                            sb += (argb and 0xFF).toFloat()
                        }
                    }
                    if (((r + c) and 1) == 0) {
                        er += sr * invCellSamples; eg += sg * invCellSamples; eb += sb * invCellSamples
                    } else {
                        or0 += sr * invCellSamples; og += sg * invCellSamples; ob += sb * invCellSamples
                    }
                }
            }
            val dR = (er - or0) / 32f
            val dG = (eg - og) / 32f
            val dB = (eb - ob) / 32f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        val topStrip = horizontalStripParity(STRIP_NEAR_OFFSETS)
        val botStrip = horizontalStripParity(STRIP_FAR_OFFSETS)
        val leftStrip = verticalStripParity(STRIP_NEAR_OFFSETS)
        val rightStrip = verticalStripParity(STRIP_FAR_OFFSETS)

        return min(min(topStrip, botStrip), min(leftStrip, rightStrip)) >= 0.22f
    }

    /**
     * Returns true when the outer border ring of [region] still exhibits chessboard tile
     * alternation, but the inner 4x4 center squares (rows 2..5, cols 2..5) have collapsed
     * checkerboard alternation due to a uniform/card modal overlay (e.g. Game Over / Victory popup).
     */
    fun isCenterModalOccluded(
        pixels: IntArray,
        origW: Int,
        origH: Int,
        region: DetectedRegion
    ): Boolean {
        if (origW < 160 || origH < 160 || pixels.size < origW * origH) return false
        val left = region.left
        val top = region.top
        val size = region.size
        if (size < 120 || left < 0 || top < 0 || left + size > origW || top + size > origH) return false

        val cell = size / 8f
        val tileR = FloatArray(64)
        val tileG = FloatArray(64)
        val tileB = FloatArray(64)
        val nSamples = TILE_SAMPLE_OFFSETS.size * TILE_SAMPLE_OFFSETS.size
        val invSamples = 1f / nSamples.toFloat()

        for (r in 0 until 8) {
            val yBase = top + r * cell
            for (c in 0 until 8) {
                val xBase = left + c * cell
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (oy in TILE_SAMPLE_OFFSETS) {
                    val py = (yBase + oy * cell).toInt().coerceIn(0, origH - 1)
                    val rowOff = py * origW
                    for (ox in TILE_SAMPLE_OFFSETS) {
                        val px = (xBase + ox * cell).toInt().coerceIn(0, origW - 1)
                        val argb = pixels[rowOff + px]
                        sr += ((argb shr 16) and 0xFF).toFloat()
                        sg += ((argb shr 8) and 0xFF).toFloat()
                        sb += (argb and 0xFF).toFloat()
                    }
                }
                val idx = r * 8 + c
                tileR[idx] = sr * invSamples
                tileG[idx] = sg * invSamples
                tileB[idx] = sb * invSamples
            }
        }

        // Outer border ring (28 perimeter squares: r == 0 || r == 7 || c == 0 || c == 7)
        val outEvenR = FloatArray(14)
        val outEvenG = FloatArray(14)
        val outEvenB = FloatArray(14)
        val outOddR = FloatArray(14)
        val outOddG = FloatArray(14)
        val outOddB = FloatArray(14)
        var oe = 0
        var oo = 0

        val inEvenR = FloatArray(8)
        val inEvenG = FloatArray(8)
        val inEvenB = FloatArray(8)
        val inOddR = FloatArray(8)
        val inOddG = FloatArray(8)
        val inOddB = FloatArray(8)
        var ie = 0
        var io = 0

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val isEven = ((r + c) and 1) == 0
                if (r == 0 || r == 7 || c == 0 || c == 7) {
                    if (isEven) {
                        outEvenR[oe] = tileR[idx]; outEvenG[oe] = tileG[idx]; outEvenB[oe] = tileB[idx]; oe++
                    } else {
                        outOddR[oo] = tileR[idx]; outOddG[oo] = tileG[idx]; outOddB[oo] = tileB[idx]; oo++
                    }
                } else if (r in 2..5 && c in 2..5) {
                    if (isEven) {
                        inEvenR[ie] = tileR[idx]; inEvenG[ie] = tileG[idx]; inEvenB[ie] = tileB[idx]; ie++
                    } else {
                        inOddR[io] = tileR[idx]; inOddG[io] = tileG[idx]; inOddB[io] = tileB[idx]; io++
                    }
                }
            }
        }

        val oEr = medianSlice(outEvenR, oe)
        val oEg = medianSlice(outEvenG, oe)
        val oEb = medianSlice(outEvenB, oe)
        val oOr = medianSlice(outOddR, oo)
        val oOg = medianSlice(outOddG, oo)
        val oOb = medianSlice(outOddB, oo)

        val dr0 = oEr - oOr
        val dg0 = oEg - oOg
        val db0 = oEb - oOb
        val outerBetween = sqrt(dr0 * dr0 + dg0 * dg0 + db0 * db0)
        if (outerBetween < 14.0f) return false
        val denom = outerBetween * outerBetween + 1e-5f

        fun pairParity(idxA: Int, idxB: Int, aIsEven: Boolean): Float {
            val evenIdx = if (aIsEven) idxA else idxB
            val oddIdx = if (aIsEven) idxB else idxA
            val dR = tileR[evenIdx] - tileR[oddIdx]
            val dG = tileG[evenIdx] - tileG[oddIdx]
            val dB = tileB[evenIdx] - tileB[oddIdx]
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        // Verify outer perimeter ring genuinely alternates as a chessboard (28 adjacent border pairs)
        var outerAltHits = 0
        var outerPairs = 0
        for (c in 0 until 7) {
            if (pairParity(c, c + 1, (c and 1) == 0) >= 0.22f) outerAltHits++
            if (pairParity(7 * 8 + c, 7 * 8 + c + 1, ((7 + c) and 1) == 0) >= 0.22f) outerAltHits++
            outerPairs += 2
        }
        for (r in 0 until 7) {
            if (pairParity(r * 8, (r + 1) * 8, (r and 1) == 0) >= 0.22f) outerAltHits++
            if (pairParity(r * 8 + 7, (r + 1) * 8 + 7, ((r + 7) and 1) == 0) >= 0.22f) outerAltHits++
            outerPairs += 2
        }
        if (outerAltHits < (outerPairs * 0.46f).toInt()) return false

        // Evaluate inner 4x4 center (rows 2..5, cols 2..5) parity collapse
        val iEr = medianSlice(inEvenR, ie)
        val iEg = medianSlice(inEvenG, ie)
        val iEb = medianSlice(inEvenB, ie)
        val iOr = medianSlice(inOddR, io)
        val iOg = medianSlice(inOddG, io)
        val iOb = medianSlice(inOddB, io)

        val innerParityRatio = ((iEr - iOr) * dr0 + (iEg - iOg) * dg0 + (iEb - iOb) * db0) / denom

        var innerAltHits = 0
        var innerPairs = 0
        for (r in 2..5) {
            for (c in 2..4) {
                if (pairParity(r * 8 + c, r * 8 + c + 1, ((r + c) and 1) == 0) >= 0.25f) innerAltHits++
                innerPairs++
            }
        }
        for (r in 2..4) {
            for (c in 2..5) {
                if (pairParity(r * 8 + c, (r + 1) * 8 + c, ((r + c) and 1) == 0) >= 0.25f) innerAltHits++
                innerPairs++
            }
        }
        val innerAltFrac = innerAltHits.toFloat() / max(1, innerPairs).toFloat()

        return innerParityRatio < 0.24f && innerAltFrac < 0.30f
    }

    private data class BoxEval(val score: Float, val raw: Float, val between: Float)

    private fun evalBox(
        bx: Int,
        by: Int,
        bs: Int,
        sw: Int,
        sh: Int,
        stride: Int,
        rInt: FloatArray,
        gInt: FloatArray,
        bInt: FloatArray,
        gxInt: FloatArray,
        gyInt: FloatArray,
        useMedian: Boolean
    ): BoxEval {
        val cell = bs / 8f
        val inset = max(1, (cell * 0.14f).roundToInt())

        val lr = FloatArray(32); val lg = FloatArray(32); val lb = FloatArray(32)
        val dr = FloatArray(32); val dg = FloatArray(32); val db = FloatArray(32)
        val tileR = FloatArray(64); val tileG = FloatArray(64); val tileB = FloatArray(64)
        var li = 0
        var di = 0

        for (r in 0 until 8) {
            val y1 = (by + r * cell + inset).roundToInt().coerceIn(0, sh - 1)
            val y2 = (by + (r + 1) * cell - inset).roundToInt().coerceIn(y1 + 1, sh)
            for (c in 0 until 8) {
                val x1 = (bx + c * cell + inset).roundToInt().coerceIn(0, sw - 1)
                val x2 = (bx + (c + 1) * cell - inset).roundToInt().coerceIn(x1 + 1, sw)
                val area = max(1, (x2 - x1) * (y2 - y1)).toFloat()
                val mr = rectSum(rInt, stride, x1, y1, x2, y2) / area
                val mg = rectSum(gInt, stride, x1, y1, x2, y2) / area
                val mb = rectSum(bInt, stride, x1, y1, x2, y2) / area
                val tIdx = r * 8 + c
                tileR[tIdx] = mr; tileG[tIdx] = mg; tileB[tIdx] = mb
                if (((r + c) and 1) == 0) {
                    lr[li] = mr; lg[li] = mg; lb[li] = mb; li++
                } else {
                    dr[di] = mr; dg[di] = mg; db[di] = mb; di++
                }
            }
        }

        val fc0: Float; val fc1: Float; val fc2: Float
        val sc0: Float; val sc1: Float; val sc2: Float
        val wComb: Float

        if (useMedian) {
            fc0 = median32(lr); fc1 = median32(lg); fc2 = median32(lb)
            sc0 = median32(dr); sc1 = median32(dg); sc2 = median32(db)
            val d0 = FloatArray(32)
            val d1 = FloatArray(32)
            for (i in 0 until 32) {
                d0[i] = sqrt((lr[i] - fc0) * (lr[i] - fc0) + (lg[i] - fc1) * (lg[i] - fc1) + (lb[i] - fc2) * (lb[i] - fc2))
                d1[i] = sqrt((dr[i] - sc0) * (dr[i] - sc0) + (dg[i] - sc1) * (dg[i] - sc1) + (db[i] - sc2) * (db[i] - sc2))
            }
            Arrays.sort(d0); Arrays.sort(d1)
            val medWithin = 0.5f * (0.5f * (d0[15] + d0[16]) + 0.5f * (d1[15] + d1[16]))
            val p75Within = 0.5f * (d0[24] + d1[24])
            wComb = 0.6f * medWithin + 0.4f * p75Within
        } else {
            var sLr = 0f; var sLg = 0f; var sLb = 0f
            var sDr = 0f; var sDg = 0f; var sDb = 0f
            for (i in 0 until 32) {
                sLr += lr[i]; sLg += lg[i]; sLb += lb[i]
                sDr += dr[i]; sDg += dg[i]; sDb += db[i]
            }
            fc0 = sLr / 32f; fc1 = sLg / 32f; fc2 = sLb / 32f
            sc0 = sDr / 32f; sc1 = sDg / 32f; sc2 = sDb / 32f
            var v0 = 0f; var v1 = 0f
            for (i in 0 until 32) {
                v0 += (lr[i] - fc0) * (lr[i] - fc0) + (lg[i] - fc1) * (lg[i] - fc1) + (lb[i] - fc2) * (lb[i] - fc2)
                v1 += (dr[i] - sc0) * (dr[i] - sc0) + (dg[i] - sc1) * (dg[i] - sc1) + (db[i] - sc2) * (db[i] - sc2)
            }
            wComb = 0.5f * (sqrt(v0 / 32f) + sqrt(v1 / 32f))
        }

        val between = sqrt((fc0 - sc0) * (fc0 - sc0) + (fc1 - sc1) * (fc1 - sc1) + (fc2 - sc2) * (fc2 - sc2))

        // 4-edge checkerboard parity check: penalizes 1-rank / 1-file shifted windows
        // that include a uniform UI header/footer strip outside the real 8x8 board.
        val dr0 = fc0 - sc0
        val dg0 = fc1 - sc1
        val db0 = fc2 - sc2
        val denom = between * between + 1e-5f

        fun rowEdgeParity(r: Int): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            for (c in 0 until 8) {
                val idx = r * 8 + c
                if (((r + c) and 1) == 0) {
                    er += tileR[idx]; eg += tileG[idx]; eb += tileB[idx]
                } else {
                    or0 += tileR[idx]; og += tileG[idx]; ob += tileB[idx]
                }
            }
            val dR = (er - or0) * 0.25f
            val dG = (eg - og) * 0.25f
            val dB = (eb - ob) * 0.25f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        fun colEdgeParity(c: Int): Float {
            var er = 0f; var eg = 0f; var eb = 0f
            var or0 = 0f; var og = 0f; var ob = 0f
            for (r in 0 until 8) {
                val idx = r * 8 + c
                if (((r + c) and 1) == 0) {
                    er += tileR[idx]; eg += tileG[idx]; eb += tileB[idx]
                } else {
                    or0 += tileR[idx]; og += tileG[idx]; ob += tileB[idx]
                }
            }
            val dR = (er - or0) * 0.25f
            val dG = (eg - og) * 0.25f
            val dB = (eb - ob) * 0.25f
            return (dR * dr0 + dG * dg0 + dB * db0) / denom
        }

        val minEdgeParity = min(
            min(rowEdgeParity(0), rowEdgeParity(7)),
            min(colEdgeParity(0), colEdgeParity(7))
        )
        val edgeFactor = (minEdgeParity / 0.22f).coerceIn(0.04f, 1.0f).pow(2)

        // 7 internal grid-line harmonic check
        val yTop = by.coerceIn(0, sh - 1)
        val yBot = (by + bs).coerceIn(1, sh)
        val xLft = bx.coerceIn(0, sw - 1)
        val xRgt = (bx + bs).coerceIn(1, sw)
        var vBand = 0f
        var hBand = 0f
        for (k in 1..7) {
            val vx = (bx + k * cell).roundToInt().coerceIn(1, sw - 2)
            val vy = (by + k * cell).roundToInt().coerceIn(1, sh - 2)
            vBand += rectSum(gxInt, stride, vx - 1, yTop, vx + 1, yBot) / max(1, (yBot - yTop) * 2)
            hBand += rectSum(gyInt, stride, xLft, vy - 1, xRgt, vy + 1) / max(1, (xRgt - xLft) * 2)
        }
        vBand /= 7f
        hBand /= 7f

        val totalGx = rectSum(gxInt, stride, bx, by, bx + bs - 1, by + bs) / max(1, bs * (bs - 1))
        val totalGy = rectSum(gyInt, stride, bx, by, bx + bs, by + bs - 1) / max(1, (bs - 1) * bs)
        val gridRatio = (0.5f * (vBand / (totalGx + 2.0f) + hBand / (totalGy + 2.0f))).coerceIn(0.5f, 2.5f)

        val raw = (between / (5.0f + wComb)) * edgeFactor
        return BoxEval(raw * gridRatio, raw, between)
    }

    private fun snapBoardFullRes(
        pixels: IntArray,
        w: Int,
        h: Int,
        left0: Int,
        top0: Int,
        size0: Int,
        invScale: Float
    ): IntArray {
        val margin = max(12, (size0 * 0.05f).roundToInt())
        val rx1 = max(0, left0 - margin)
        val ry1 = max(0, top0 - margin)
        val rx2 = min(w, left0 + size0 + margin)
        val ry2 = min(h, top0 + size0 + margin)
        val rw = rx2 - rx1
        val rh = ry2 - ry1
        if (rw < 80 || rh < 80) return intArrayOf(left0, top0, size0)

        val roi = FloatArray(rw * rh)
        for (y in 0 until rh) {
            val srcOff = (ry1 + y) * w + rx1
            val dstOff = y * rw
            for (x in 0 until rw) {
                val c = pixels[srcOff + x]
                roi[dstOff + x] = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
            }
        }

        val sy1 = max(0, top0 - ry1)
        val sy2 = min(rh, top0 + size0 - ry1)
        val sx1 = max(0, left0 - rx1)
        val sx2 = min(rw, left0 + size0 - rx1)

        val profX = FloatArray(rw)
        if (sy2 > sy1) {
            for (x in 0 until rw - 1) {
                var sum = 0f
                for (y in sy1 until sy2) {
                    val dl = abs(roi[y * rw + x + 1] - roi[y * rw + x])
                    val pOff = (ry1 + y) * w + rx1 + x
                    val c1 = pixels[pOff]
                    val c2 = pixels[pOff + 1]
                    val dc = max(
                        abs(((c2 shr 16) and 0xFF) - ((c1 shr 16) and 0xFF)).toFloat(),
                        max(
                            abs(((c2 shr 8) and 0xFF) - ((c1 shr 8) and 0xFF)).toFloat(),
                            abs((c2 and 0xFF) - (c1 and 0xFF)).toFloat()
                        )
                    )
                    sum += min(40f, max(dl, 0.65f * dc))
                }
                profX[x] = sum / (sy2 - sy1)
            }
        }

        val profY = FloatArray(rh)
        if (sx2 > sx1) {
            for (y in 0 until rh - 1) {
                var sum = 0f
                val row1Off = (ry1 + y) * w + rx1
                val row2Off = (ry1 + y + 1) * w + rx1
                for (x in sx1 until sx2) {
                    val dl = abs(roi[(y + 1) * rw + x] - roi[y * rw + x])
                    val c1 = pixels[row1Off + x]
                    val c2 = pixels[row2Off + x]
                    val dc = max(
                        abs(((c2 shr 16) and 0xFF) - ((c1 shr 16) and 0xFF)).toFloat(),
                        max(
                            abs(((c2 shr 8) and 0xFF) - ((c1 shr 8) and 0xFF)).toFloat(),
                            abs((c2 and 0xFF) - (c1 and 0xFF)).toFloat()
                        )
                    )
                    sum += min(40f, max(dl, 0.65f * dc))
                }
                profY[y] = sum / (sx2 - sx1)
            }
        }

        val snapX = snap1D(profX, left0 - rx1, size0, rw, invScale)
        val snapY = snap1D(profY, top0 - ry1, size0, rh, invScale)

        val finalSize = max(160, (0.5f * (snapX.second + snapY.second)).roundToInt())
        val finalLeft = (rx1 + snapX.first).roundToInt().coerceIn(0, max(0, w - finalSize))
        val finalTop = (ry1 + snapY.first).roundToInt().coerceIn(0, max(0, h - finalSize))
        val clampedSize = min(finalSize, min(w - finalLeft, h - finalTop))
        return intArrayOf(finalLeft, finalTop, clampedSize)
    }

    private fun snap1D(
        prof: FloatArray,
        approxStart: Int,
        approxSize: Int,
        maxLen: Int,
        invScale: Float
    ): Pair<Float, Float> {
        val smooth = FloatArray(prof.size)
        for (i in prof.indices) {
            val prev = if (i > 0) prof[i - 1] else prof[i]
            val next = if (i + 1 < prof.size) prof[i + 1] else prof[i]
            smooth[i] = 0.25f * prev + 0.5f * prof[i] + 0.25f * next
        }
        val cell0 = approxSize / 8f
        val radPos = max(10, (invScale * 3.0f).roundToInt())
        val radCell = max(2.0f, invScale * 0.65f)
        val startMin = max(0, approxStart - radPos)
        val startMax = min(max(0, maxLen - 80), approxStart + radPos)
        val cellMin = max(16f, cell0 - radCell)
        val cellMax = min(maxLen / 8f, cell0 + radCell)

        var bestScore = -1f
        var bestStart = approxStart.toFloat()
        var bestSize = approxSize.toFloat()

        var cellSize = cellMin
        while (cellSize <= cellMax + 0.01f) {
            for (s in startMin..startMax) {
                if (s + 8f * cellSize > maxLen + 2) break
                val firstLine = (s + cellSize).roundToInt()
                val lastLine = (s + 7f * cellSize).roundToInt()
                if (firstLine < 1 || lastLine >= smooth.size - 1) continue
                var peakSum = 0f
                for (k in 1..7) {
                    val idx = (s + k * cellSize).roundToInt()
                    peakSum += smooth[idx]
                }
                val idx0 = s.coerceIn(0, smooth.size - 1)
                val idx8 = (s + 8f * cellSize).roundToInt().coerceIn(0, smooth.size - 1)
                val avg = (peakSum + 0.35f * (smooth[idx0] + smooth[idx8])) / 7.7f
                if (avg > bestScore) {
                    bestScore = avg
                    bestStart = s.toFloat()
                    bestSize = cellSize * 8f
                }
            }
            cellSize += 0.25f
        }
        return bestStart to bestSize
    }

    fun resizeBox(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val dst = IntArray(dw * dh)
        val xRatio = sw.toFloat() / dw
        val yRatio = sh.toFloat() / dh
        for (y in 0 until dh) {
            val sy = min(sh - 1, (y * yRatio).toInt())
            val sOff = sy * sw
            val dOff = y * dw
            for (x in 0 until dw) {
                val sx = min(sw - 1, (x * xRatio).toInt())
                dst[dOff + x] = src[sOff + sx]
            }
        }
        return dst
    }

    private fun rectSum(intImg: FloatArray, stride: Int, x1: Int, y1: Int, x2: Int, y2: Int): Float {
        return intImg[y2 * stride + x2] - intImg[y1 * stride + x2] - intImg[y2 * stride + x1] + intImg[y1 * stride + x1]
    }

    private fun median32(arr: FloatArray): Float {
        val copy = arr.copyOf()
        Arrays.sort(copy)
        return 0.5f * (copy[15] + copy[16])
    }

    private fun medianSlice(arr: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        Arrays.sort(arr, 0, count)
        val mid = count ushr 1
        return if ((count and 1) == 0) 0.5f * (arr[mid - 1] + arr[mid]) else arr[mid]
    }
}
