package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoAnalyzerTest {

    private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun percentilesAndColorAveragesIgnoreExtremes() {
        // 8x8: 中央の 6x6 を (120,130,105) にし、残りを黒/白にして除外を確認する
        val w = 8
        val h = 8
        val px = IntArray(w * h) { argb(120, 130, 105) }
        for (i in 0 until w) {
            px[i] = argb(0, 0, 0)
            px[w * h - 1 - i] = argb(255, 255, 255)
        }
        val a = PhotoAnalyzer.analyze(px, w, h)
        assertEquals(120f, a.avgR, 0.01f)
        assertEquals(130f, a.avgG, 0.01f)
        assertEquals(105f, a.avgB, 0.01f)
        assertTrue("p5=${a.p5} p50=${a.p50} p95=${a.p95}", a.p5 < a.p50 && a.p50 < a.p95)
    }

    @Test
    fun flatImageHasNoNoise() {
        val px = IntArray(32 * 32) { argb(100, 100, 100) }
        val a = PhotoAnalyzer.analyze(px, 32, 32)
        assertEquals(0f, a.noiseSigma, 0.01f)
        assertEquals(100f, a.p50, 0.5f)
    }

    @Test
    fun gradientSpanIsCloseToFullRange() {
        val w = 64
        val h = 64
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = x * 255 / (w - 1)
                px[y * w + x] = argb(v, v, v)
            }
        }
        val a = PhotoAnalyzer.analyze(px, w, h)
        // 一様グラデーションの理論値: p5≈12.75, p95≈242.25
        assertEquals(12.75f, a.p5, 1.5f)
        assertEquals(242.25f, a.p95, 1.5f)
        assertEquals(127f, a.p50, 2f)
    }
}
