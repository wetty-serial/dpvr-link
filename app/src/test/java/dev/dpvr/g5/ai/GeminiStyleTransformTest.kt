package dev.dpvr.g5.ai

import dev.dpvr.g5.wifi.MediaLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiStyleTransformTest {

    @Test
    fun `all eight presets produce prompts with composition preservation prefix`() {
        assertEquals(8, GeminiStylePreset.entries.size)
        for (preset in GeminiStylePreset.entries) {
            val prompt = GeminiStyleTransform.buildPrompt(preset, "")
            assertNotNull(prompt)
            assertTrue(prompt!!.startsWith(GeminiStyleTransform.PROMPT_PREFIX))
            assertTrue(prompt.contains(preset.promptDirective))
        }
    }

    @Test
    fun `custom prompt alone builds valid prompt`() {
        val prompt = GeminiStyleTransform.buildPrompt(null, "  浮世絵風に仕上げる  ")
        assertNotNull(prompt)
        assertTrue(prompt!!.startsWith(GeminiStyleTransform.PROMPT_PREFIX))
        assertTrue(prompt.contains("Style: 浮世絵風に仕上げる"))
    }

    @Test
    fun `preset and custom prompt combine cleanly`() {
        val prompt = GeminiStyleTransform.buildPrompt(GeminiStylePreset.WATERCOLOR, "夕暮れの暖色を強める")
        assertNotNull(prompt)
        assertTrue(prompt!!.contains(GeminiStylePreset.WATERCOLOR.promptDirective))
        assertTrue(prompt.contains("Additional instruction: 夕暮れの暖色を強める"))
    }

    @Test
    fun `empty preset and blank custom prompt returns null`() {
        assertNull(GeminiStyleTransform.buildPrompt(null, ""))
        assertNull(GeminiStyleTransform.buildPrompt(null, "   \n\t  "))
    }

    @Test
    fun `shouldDownscale triggers only above 12 MiB threshold`() {
        assertFalse(GeminiStyleTransform.shouldDownscale(1_500_000L))
        assertFalse(GeminiStyleTransform.shouldDownscale(GeminiStyleTransform.MAX_INLINE_IMAGE_BYTES.toLong()))
        assertTrue(GeminiStyleTransform.shouldDownscale(GeminiStyleTransform.MAX_INLINE_IMAGE_BYTES.toLong() + 1L))
    }

    @Test
    fun `computeDownscaleDimensions preserves aspect ratio and keeps small images untouched`() {
        assertEquals(2048 to 1536, GeminiStyleTransform.computeDownscaleDimensions(4000, 3000))
        assertEquals(1536 to 2048, GeminiStyleTransform.computeDownscaleDimensions(3000, 4000))
        assertEquals(1920 to 1080, GeminiStyleTransform.computeDownscaleDimensions(1920, 1080))
        assertEquals(2048 to 2048, GeminiStyleTransform.computeDownscaleDimensions(2048, 2048))
    }

    @Test
    fun `computeInSampleSize stays power of two without overshrinking below target`() {
        assertEquals(1, GeminiStyleTransform.computeInSampleSize(3000, 4000))
        assertEquals(2, GeminiStyleTransform.computeInSampleSize(6000, 8000))
        assertEquals(4, GeminiStyleTransform.computeInSampleSize(9000, 12000))
    }

    @Test
    fun `extensionForMimeType integrates with MediaLibrary editedFileName convention`() {
        val pngExt = GeminiStyleTransform.extensionForMimeType("image/png")
        val jpgExt = GeminiStyleTransform.extensionForMimeType("image/jpeg; charset=binary")
        val webpExt = GeminiStyleTransform.extensionForMimeType("image/webp")

        assertEquals("png", pngExt)
        assertEquals("jpg", jpgExt)
        assertEquals("webp", webpExt)

        assertEquals(
            "IMAG0042_edit_20261212_210000.png",
            MediaLibrary.editedFileName("IMAG0042.JPG", pngExt, "20261212_210000"),
        )
        assertEquals(
            "IMAG0042_edit_20261212_210500.jpg",
            MediaLibrary.editedFileName("IMAG0042_edit_20261212_210000.png", jpgExt, "20261212_210500"),
        )
    }
}
