package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuPhotoProcessorTest {

    private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun means(px: IntArray): FloatArray {
        var r = 0.0
        var g = 0.0
        var b = 0.0
        for (p in px) {
            r += (p shr 16) and 0xFF
            g += (p shr 8) and 0xFF
            b += p and 0xFF
        }
        val n = px.size.toDouble()
        return floatArrayOf((r / n).toFloat(), (g / n).toFloat(), (b / n).toFloat())
    }

    @Test
    fun defaultParamsAreANoOp() {
        val px = IntArray(16 * 16) { argb(10, 20, 30) }
        val out = CpuPhotoProcessor.process(px, 16, 16, PhotoEditParams.DEFAULT)
        assertSame(px, out)
    }

    @Test
    fun warmCastIsNeutralizedByAutoParams() {
        // G5 の黄緑かぶりに近いフラット画像 (B が低い)
        val w = 32
        val h = 32
        val px = IntArray(w * h) { argb(124, 126, 117) }
        val analysis = PhotoAnalyzer.analyze(px, w, h)
        val params = AutoEnhance.suggest(analysis)
        val out = CpuPhotoProcessor.process(px.copyOf(), w, h, params)
        val before = means(px)
        val after = means(out)
        val castBefore = before.max() - before.min()
        val castAfter = after.max() - after.min()
        assertTrue("castBefore=$castBefore castAfter=$castAfter", castAfter < castBefore * 0.5f)
        assertTrue("length", out.size == w * h)
    }

    @Test
    fun filterAndManualParamsActuallyChangePixels() {
        val px = IntArray(16 * 16) { argb(100, 110, 120) }
        val out = CpuPhotoProcessor.process(
            px.copyOf(), 16, 16,
            PhotoEditParams(filter = FilterPreset.MONO, filterStrength = 1f),
        )
        val m = means(out)
        assertEquals(m[0], m[1], 1.5f)
        assertEquals(m[1], m[2], 1.5f)
    }
}
