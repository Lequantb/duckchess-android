package com.duckchess.live.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.View
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen transparent overlay that draws:
 * - Stockfish arrows (!! glowing cyan, ★ lime, ✓ emerald, red premove)
 * - Promotion piece callout badges (=Q / =N / =R / =B)
 * - Adaptive EvalBar (vertical when margin >= 22dp, sleek horizontal when board is full-width)
 *
 * Compensates for notch/status-bar offset via getLocationOnScreen() on every draw & touch.
 */
class BoardOverlayView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(235, 255, 255, 255)
    }
    private val badgeIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val promoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }
    private val evalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9.5f)
        isFakeBoldText = true
    }
    private val nudgePaint = Paint()

    private var boardNormRect: NormalizedRect? = null
    private var orientation: String = "white"
    private var showArrows: Boolean = true
    private var showEvalBar: Boolean = true
    private var arrowAlpha: Int = 224
    private var evaluation: EvalScore? = null
    private var suggestions: List<MoveSuggestion> = emptyList()
    private var suppressArrowsTemporarily: Boolean = false
    private var nudgeToggle: Boolean = false

    private var realScreenW: Int = 1080
    private var realScreenH: Int = 2400
    private val locOnScreen = IntArray(2)
    var useLocalContainerBounds: Boolean = false
    var onViewportChanged: ((Int, Int) -> Unit)? = null

    fun setScreenMetrics(w: Int, h: Int) {
        realScreenW = max(1, w)
        realScreenH = max(1, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w >= 360 && h >= 360 && (w != oldw || h != oldh)) {
            onViewportChanged?.invoke(w, h)
        }
    }

    fun setBoardNormRect(rect: NormalizedRect?) {
        boardNormRect = rect
        invalidate()
    }

    fun getBoardNormRect(): NormalizedRect? = boardNormRect

    /**
     * Toggles a 1x1 near-transparent corner pixel so Android SurfaceFlinger immediately
     * pushes a fresh VirtualDisplay buffer into ImageReader even when the chess app is static.
     */
    fun nudgeCompositorFlush() {
        nudgeToggle = !nudgeToggle
        invalidate()
    }

    fun setArrowsSuppressed(suppressed: Boolean) {
        if (suppressArrowsTemporarily != suppressed) {
            suppressArrowsTemporarily = suppressed
            invalidate()
        }
    }

    fun updateDisplay(
        suggestions: List<MoveSuggestion>,
        evaluation: EvalScore?,
        orientation: String,
        showArrows: Boolean,
        showEvalBar: Boolean,
        arrowOpacityPercent: Int
    ) {
        this.suggestions = suggestions
        this.evaluation = evaluation
        this.orientation = if (orientation == "black") "black" else "white"
        this.showArrows = showArrows
        this.showEvalBar = showEvalBar
        this.arrowAlpha = ((arrowOpacityPercent.coerceIn(20, 100) / 100f) * 255f).toInt().coerceIn(40, 255)
        invalidate()
    }

    private fun effectiveAlpha(baseAlpha: Int): Int {
        return if (!useLocalContainerBounds && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (baseAlpha * 1.18f).coerceAtMost(255f).toInt().coerceIn(0, 255)
        } else {
            baseAlpha.coerceIn(0, 255)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        nudgePaint.color = if (nudgeToggle) Color.argb(2, 1, 1, 1) else Color.argb(1, 1, 1, 1)
        canvas.drawPoint(0f, 0f, nudgePaint)

        val norm = boardNormRect ?: return
        val left: Float
        val top: Float
        val bw: Float
        val bh: Float
        if (useLocalContainerBounds) {
            val vw = max(1, width).toFloat()
            val vh = max(1, height).toFloat()
            left = norm.left * vw
            top = norm.top * vh
            bw = norm.width() * vw
            bh = norm.height() * vh
        } else {
            getLocationOnScreen(locOnScreen)
            left = norm.left * realScreenW - locOnScreen[0]
            top = norm.top * realScreenH - locOnScreen[1]
            bw = norm.width() * realScreenW
            bh = norm.height() * realScreenH
        }
        if (bw < 40f || bh < 40f) return

        // Adaptive Eval Bar (drawn outside the 8x8 board area)
        if (showEvalBar && evaluation != null) {
            drawAdaptiveEvalBar(canvas, left, top, bw, bh, evaluation!!)
        }

        // Arrows
        if (!showArrows || suppressArrowsTemporarily || suggestions.isEmpty()) return
        val cell = min(bw, bh) / 8f
        val drawArrowAlpha = effectiveAlpha(arrowAlpha)

        // Draw from back to front so top suggestion renders on top
        for (idx in suggestions.indices.reversed()) {
            val s = suggestions[idx]
            if (s.move.length < 4) continue
            val fromTo = s.move.substring(0, 4)
            val p1 = squareCenter(s.move.substring(0, 2), left, top, bw, bh) ?: continue
            val p2 = squareCenter(s.move.substring(2, 4), left, top, bw, bh) ?: continue
            val promoBadge = s.promotionBadgeLabel()
            val dupRank = if (promoBadge != null) {
                (0 until idx).count {
                    suggestions[it].move.length >= 4 && suggestions[it].move.substring(0, 4) == fromTo
                }
            } else 0

            val (baseColor, widthScale) = when (s.category) {
                MoveCategory.BRILLIANT -> Color.rgb(38, 194, 163) to 0.125f
                MoveCategory.BEST -> if (idx == 0) Color.rgb(217, 255, 72) to 0.12f else Color.rgb(91, 207, 106) to 0.105f
                MoveCategory.GOOD -> Color.rgb(91, 207, 106) to 0.10f
                MoveCategory.PREMOVE -> Color.rgb(255, 92, 85) to 0.12f
            }

            if (s.category == MoveCategory.PREMOVE) {
                drawSquareTint(canvas, s.move.substring(0, 2), left, top, bw, bh, Color.argb(effectiveAlpha(65), 246, 68, 78))
                drawSquareTint(canvas, s.move.substring(2, 4), left, top, bw, bh, Color.argb(effectiveAlpha(105), 246, 68, 78))
            }

            val dx = p2[0] - p1[0]
            val dy = p2[1] - p1[1]
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 1f) continue
            val ux = dx / len
            val uy = dy / len

            val perpShift = if (dupRank > 0) {
                (if (dupRank % 2 == 1) 1f else -1f) * ((dupRank + 1) / 2) * (cell * 0.055f)
            } else 0f
            val sx1 = p1[0] - uy * perpShift
            val sy1 = p1[1] + ux * perpShift
            val sx2 = p2[0] - uy * perpShift
            val sy2 = p2[1] + ux * perpShift

            val tipBack = cell * (0.13f + 0.04f * min(2, dupRank))
            val tipX = sx2 - ux * tipBack
            val tipY = sy2 - uy * tipBack
            val lineEndX = tipX - ux * (cell * 0.23f)
            val lineEndY = tipY - uy * (cell * 0.23f)

            if (s.category == MoveCategory.BRILLIANT) {
                glowPaint.color = baseColor
                glowPaint.alpha = effectiveAlpha((arrowAlpha * 0.28f).toInt().coerceIn(20, 90))
                glowPaint.strokeWidth = max(dp(7f), cell * widthScale * 2.1f)
                canvas.drawLine(sx1, sy1, lineEndX, lineEndY, glowPaint)
            }

            linePaint.color = baseColor
            linePaint.alpha = drawArrowAlpha
            linePaint.strokeWidth = max(dp(3.5f), cell * widthScale)
            canvas.drawLine(sx1, sy1, lineEndX, lineEndY, linePaint)

            val nx = -uy * (cell * 0.20f)
            val ny = ux * (cell * 0.20f)
            val head = Path().apply {
                moveTo(tipX, tipY)
                lineTo(lineEndX + nx, lineEndY + ny)
                lineTo(lineEndX - nx, lineEndY - ny)
                close()
            }
            fillPaint.color = baseColor
            fillPaint.alpha = drawArrowAlpha
            canvas.drawPath(head, fillPaint)

            if (promoBadge != null) {
                drawPromotionBadge(canvas, p2[0], p2[1], cell, promoBadge, s.promotionPieceChar(), dupRank)
            } else {
                // Marker badge
                val marker = when {
                    s.category == MoveCategory.BRILLIANT -> "!!"
                    s.category == MoveCategory.BEST && idx == 0 -> "★"
                    s.category == MoveCategory.BEST || s.category == MoveCategory.GOOD -> "✓"
                    else -> ""
                }
                if (marker.isNotEmpty()) {
                    drawMarkerBadge(canvas, p2[0], p2[1], cell, marker, baseColor)
                }
            }
        }
    }

    private fun drawPromotionBadge(
        canvas: Canvas,
        ex: Float,
        ey: Float,
        cell: Float,
        promoBadge: String,
        promoChar: Char?,
        dupRank: Int
    ) {
        // Strictly within corner badge slot (ex + 0.21*cell, ey - 0.21*cell) with radius <= 0.21*cell
        // so GeometricArrowMask 100% neutralizes it during MediaProjection capture.
        val slotCx = ex + cell * 0.21f
        val slotCy = ey - cell * 0.21f
        val shift = if (dupRank > 0) {
            (if (dupRank % 2 == 1) -1f else 1f) * (cell * 0.045f)
        } else 0f
        val r = if (dupRank > 0) {
            (cell * 0.16f).coerceAtMost(cell * 0.165f)
        } else {
            (cell * 0.195f).coerceAtMost(cell * 0.21f)
        }
        val cx = slotCx + shift
        val cy = slotCy

        val accentColor = when (promoChar) {
            'n' -> Color.parseColor("#26C2A3")
            'r' -> Color.parseColor("#64B5F6")
            'b' -> Color.parseColor("#FFB74D")
            else -> Color.parseColor("#FFD54F")
        }

        fillPaint.color = Color.parseColor("#141911")
        fillPaint.alpha = effectiveAlpha(248)
        canvas.drawCircle(cx, cy, r, fillPaint)

        badgeStrokePaint.color = accentColor
        badgeStrokePaint.alpha = effectiveAlpha(250)
        badgeStrokePaint.strokeWidth = max(1.6f, cell * 0.032f)
        canvas.drawCircle(cx, cy, r, badgeStrokePaint)
        badgeStrokePaint.color = Color.argb(235, 255, 255, 255)

        promoTextPaint.color = accentColor
        promoTextPaint.alpha = 255
        promoTextPaint.textSize = max(dp(7.5f), r * 1.02f).coerceAtMost(r * 1.18f)
        val fm = promoTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(promoBadge, cx, baseline, promoTextPaint)
    }

    private fun drawMarkerBadge(canvas: Canvas, ex: Float, ey: Float, cell: Float, marker: String, fallbackColor: Int) {
        val r = max(dp(7f), cell * 0.17f).coerceAtMost(cell * 0.21f)
        val cx = ex + cell * 0.21f
        val cy = ey - cell * 0.21f
        val fill = when (marker) {
            "★" -> Color.parseColor("#81B64C")
            "✓" -> Color.parseColor("#5BCF6A")
            "!!" -> Color.parseColor("#26C2A3")
            else -> fallbackColor
        }
        fillPaint.color = fill
        fillPaint.alpha = effectiveAlpha(242)
        canvas.drawCircle(cx, cy, r, fillPaint)
        badgeStrokePaint.color = Color.argb(effectiveAlpha(235), 255, 255, 255)
        badgeStrokePaint.strokeWidth = max(1.5f, cell * 0.025f)
        canvas.drawCircle(cx, cy, r, badgeStrokePaint)

        when (marker) {
            "★" -> {
                val star = Path()
                for (i in 0 until 10) {
                    val angle = -Math.PI / 2.0 + i * Math.PI / 5.0
                    val pr = r * if (i % 2 == 0) 0.58f else 0.25f
                    val px = cx + (cos(angle) * pr).toFloat()
                    val py = cy + (sin(angle) * pr).toFloat()
                    if (i == 0) star.moveTo(px, py) else star.lineTo(px, py)
                }
                star.close()
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                canvas.drawPath(star, fillPaint)
            }
            "✓" -> {
                badgeIconPaint.strokeWidth = max(dp(1.5f), r * 0.22f)
                val p = Path().apply {
                    moveTo(cx - r * 0.40f, cy + r * 0.05f)
                    lineTo(cx - r * 0.08f, cy + r * 0.38f)
                    lineTo(cx + r * 0.44f, cy - r * 0.32f)
                }
                canvas.drawPath(p, badgeIconPaint)
            }
            "!!" -> {
                badgeIconPaint.strokeWidth = max(dp(1.4f), r * 0.18f)
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                for (off in floatArrayOf(-r * 0.25f, r * 0.25f)) {
                    val x = cx + off
                    canvas.drawLine(x, cy - r * 0.42f, x, cy + r * 0.12f, badgeIconPaint)
                    canvas.drawCircle(x, cy + r * 0.38f, r * 0.08f, fillPaint)
                }
            }
        }
    }

    private fun drawAdaptiveEvalBar(
        canvas: Canvas,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        eval: EvalScore
    ) {
        val whiteFrac = eval.whiteFraction()
        val label = eval.formatText()
        val barThickness = dp(14f)
        val gap = dp(3f)

        if (left >= barThickness + gap) {
            // Vertical bar on left of board
            val bx = left - gap - barThickness
            val rect = RectF(bx, top, bx + barThickness, top + bh)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = effectiveAlpha(235)
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteH = bh * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            fillPaint.alpha = effectiveAlpha(245)
            if (orientation == "white") {
                canvas.drawRoundRect(RectF(bx, top + bh - whiteH, bx + barThickness, top + bh), dp(3f), dp(3f), fillPaint)
            } else {
                canvas.drawRoundRect(RectF(bx, top, bx + barThickness, top + whiteH), dp(3f), dp(3f), fillPaint)
            }
            evalTextPaint.color = if (whiteFrac >= 0.5f) Color.parseColor("#262421") else Color.parseColor("#F0F2EC")
            val textY = if ((whiteFrac >= 0.5f) == (orientation == "white")) top + bh - dp(4f) else top + dp(11f)
            evalTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, bx + barThickness * 0.5f, textY, evalTextPaint)
        } else {
            // Full-width mobile board: sleek horizontal bar flush above (or below) the board
            val barH = dp(12f)
            val by = if (top >= barH + gap + dp(4f)) top - barH - gap else top + bh + gap
            val rect = RectF(left + dp(2f), by, left + bw - dp(2f), by + barH)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = effectiveAlpha(235)
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteW = rect.width() * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            fillPaint.alpha = effectiveAlpha(245)
            canvas.drawRoundRect(RectF(rect.left, rect.top, rect.left + whiteW, rect.bottom), dp(4f), dp(4f), fillPaint)

            evalTextPaint.color = Color.parseColor("#D9FF61")
            evalTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, rect.right - dp(4f), rect.bottom - dp(2f), evalTextPaint)
        }
    }

    private fun drawSquareTint(
        canvas: Canvas,
        sqName: String,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        color: Int
    ) {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        val cw = bw / 8f
        val ch = bh / 8f
        fillPaint.color = color
        canvas.drawRect(left + col * cw, top + row * ch, left + (col + 1) * cw, top + (row + 1) * ch, fillPaint)
    }

    private fun squareCenter(sqName: String, left: Float, top: Float, bw: Float, bh: Float): FloatArray? {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return null
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        return floatArrayOf(left + (col + 0.5f) * (bw / 8f), top + (row + 0.5f) * (bh / 8f))
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
