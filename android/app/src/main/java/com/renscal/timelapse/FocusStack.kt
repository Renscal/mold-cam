package com.renscal.timelapse

import kotlin.math.abs

// Merges several frames taken at different focus distances into one frame that is sharp everywhere.
// For each pixel it keeps the frame where the local detail is strongest (a Laplacian sharpness measure).
object FocusStack {

    // frames: NV12 images of the same size, each focused at a different distance.
    fun fuse(frames: List<ByteArray>, w: Int, h: Int): ByteArray {
        val n = w * h
        val best = IntArray(n) { -1 }
        val pick = ByteArray(n)
        val sharp = IntArray(n)
        val blurred = IntArray(n)
        val mid = IntArray(n)

        for (k in frames.indices) {
            val y = frames[k]
            java.util.Arrays.fill(sharp, 0)
            for (r in 1 until h - 1) {
                val row = r * w
                for (c in 1 until w - 1) {
                    val i = row + c
                    val lap = 4 * (y[i].toInt() and 255) - (y[i - 1].toInt() and 255) - (y[i + 1].toInt() and 255) -
                        (y[i - w].toInt() and 255) - (y[i + w].toInt() and 255)
                    sharp[i] = abs(lap)
                }
            }
            // Average over a 5x5 area, so one noisy pixel doesn't decide the choice.
            blur5(sharp, blurred, mid, w, h)
            for (i in 0 until n) {
                if (blurred[i] > best[i]) {
                    best[i] = blurred[i]
                    pick[i] = k.toByte()
                }
            }
        }

        val out = ByteArray(n + n / 2)
        for (i in 0 until n) out[i] = frames[pick[i].toInt()][i]
        // Chroma (interleaved U,V per 2x2 block) follows the luma choice at the block's top-left pixel.
        for (cy in 0 until h / 2) {
            for (cx in 0 until w / 2) {
                val k = pick[(2 * cy) * w + 2 * cx].toInt()
                val off = n + cy * w + cx * 2
                out[off] = frames[k][off]
                out[off + 1] = frames[k][off + 1]
            }
        }
        return out
    }

    private fun blur5(src: IntArray, dst: IntArray, mid: IntArray, w: Int, h: Int) {
        for (r in 0 until h) {
            val row = r * w
            for (c in 0 until w) {
                var s = 0
                for (d in -2..2) s += src[row + (c + d).coerceIn(0, w - 1)]
                mid[row + c] = s
            }
        }
        for (r in 0 until h) {
            for (c in 0 until w) {
                var s = 0
                for (d in -2..2) s += mid[(r + d).coerceIn(0, h - 1) * w + c]
                dst[r * w + c] = s
            }
        }
    }
}
