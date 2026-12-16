package com.duckchess.live.vision

import kotlin.math.abs

/** Xoá số 1..64 ở góc trên trái mỗi ô trên ảnh bàn cờ 384x384 đã chuẩn hoá. */
object SquareNumberCleaner {
    private const val STEP = 48
    private const val BOX_W = 21   // ~44% bề ngang ô
    private const val BOX_H = 16   // ~33% chiều cao ô
    private const val MIN_SQUARES = 52 // bàn thường chỉ có ~15 ô có toạ độ

    fun clean(px: IntArray): IntArray {
        val bg = IntArray(64) { background(px, it) }
        var numbered = 0
        for (sq in 0 until 64) {
            var ink = 0
            forBox(sq) { i -> if (diff(px[i], bg[sq]) > 60) ink++ }
            if (ink >= 12) numbered++
        }
        if (numbered < MIN_SQUARES) return px
        val out = px.copyOf()
        for (sq in 0 until 64) forBox(sq) { i -> out[i] = bg[sq] }
        return out
    }

    private inline fun forBox(sq: Int, f: (Int) -> Unit) {
        val x0 = (sq % 8) * STEP
        val y0 = (sq / 8) * STEP
        for (y in 0 until BOX_H) for (x in 0 until BOX_W) f((y0 + y) * 384 + x0 + x)
    }

    // Màu nền: trung vị từng kênh ở góc trên phải (thường không có quân)
    private fun background(px: IntArray, sq: Int): Int {
        val x0 = (sq % 8) * STEP
        val y0 = (sq / 8) * STEP
        val r = IntArray(48); val g = IntArray(48); val b = IntArray(48)
        var n = 0
        for (y in 2 until 10) for (x in 40 until 46) {
            val c = px[(y0 + y) * 384 + x0 + x]
            r[n] = (c shr 16) and 255; g[n] = (c shr 8) and 255; b[n] = c and 255; n++
        }
        r.sort(); g.sort(); b.sort()
        return (0xFF shl 24) or (r[24] shl 16) or (g[24] shl 8) or b[24]
    }

    private fun diff(a: Int, b: Int): Int =
        abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
        abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
        abs((a and 255) - (b and 255))
}
