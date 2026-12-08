package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEnhanceTest {

    private fun analysis(
        p5: Float = 50f,
        p50: Float = 128f,
        p95: Float = 200f,
        p98: Float = 220f,
        avgR: Float = 128f,
        avgG: Float = 128f,
        avgB: Float = 128f,
        sigma: Float = 5f,
    ) = PhotoAnalysis(
        p2 = p5 - 5f,
        p5 = p5,
        p50 = p50,
        p95 = p95,
        p98 = p98,
        avgR = avgR,
        avgG = avgG,
        avgB = avgB,
        noiseSigma = sigma,
    )

    @Test
    fun darkLowContrastImageGetsLiftAndContrast() {
        val p = AutoEnhance.suggest(analysis(p5 = 15f, p50 = 90f, p95 = 170f))
        assertTrue("brightness=${p.brightness}", p.brightness > 0f)
        assertTrue("shadows=${p.shadows}", p.shadows > 0f)
        // span=155 → contrast=(200-155)/220
        assertEquals((200f - 155f) / 220f, p.contrast, 1e-4f)
        assertEquals(0.15f, p.saturation, 0f)
        assertTrue(p.denoise in 0.15f..0.70f)
        assertTrue(p.sharpness in 0.25f..0.55f)
    }

    @Test
    fun brightImageGetsHighlightProtection() {
        val p = AutoEnhance.suggest(analysis(p50 = 200f, p95 = 245f, p98 = 250f))
        assertTrue("highlights=${p.highlights}", p.highlights < 0f)
        assertTrue(p.brightness < 0f)
    }

    @Test
    fun greenCastIsPushedTowardMagentaAndWarmToCool() {
        // G5 の黄緑かぶり: B が低く G が高い
        val p = AutoEnhance.suggest(analysis(avgR = 124f, avgG = 126f, avgB = 117f))
        assertTrue("temperature=${p.temperature}", p.temperature < 0f)
        assertTrue("tint=${p.tint}", p.tint > 0f)
    }

    @Test
    fun neutralImageStaysGentle() {
        val p = AutoEnhance.suggest(analysis(p5 = 20f, p50 = 128f, p95 = 220f, sigma = 2f))
        assertEquals(0f, p.brightness, 1e-4f)
        assertEquals(0f, p.shadows, 0f)
        assertEquals(0f, p.highlights, 0f)
        assertEquals(0f, p.contrast, 0f)
        assertEquals(0f, p.temperature, 1e-4f)
        assertEquals(0f, p.tint, 1e-4f)
        assertEquals(0.15f, p.denoise, 0f) // 最低強度は常にかける
    }
}
