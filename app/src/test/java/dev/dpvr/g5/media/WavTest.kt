package dev.dpvr.g5.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class WavTest {
    private fun ascii(bytes: ByteArray, from: Int, length: Int) =
        String(bytes, from, length, Charsets.US_ASCII)

    @Test
    fun headerDescribesPcm16Mono() {
        val pcm = ByteArray(320 * 2) { 0x11 }
        val wav = Wav.pcm16(pcm)

        assertEquals(Wav.HEADER_BYTES + pcm.size, wav.size)
        assertEquals("RIFF", ascii(wav, 0, 4))
        assertEquals("WAVE", ascii(wav, 8, 4))
        assertEquals("fmt ", ascii(wav, 12, 4))
        assertEquals("data", ascii(wav, 36, 4))

        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, b.getInt(4))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(16000, b.getInt(24))
        assertEquals(32000, b.getInt(28))
        assertEquals(2, b.getShort(32).toInt())
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(pcm.size, b.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(Wav.HEADER_BYTES, wav.size))
    }

    @Test
    fun emptyPcmProducesHeaderOnly() {
        val wav = Wav.pcm16(ByteArray(0))
        assertEquals(Wav.HEADER_BYTES, wav.size)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, b.getInt(4))
        assertEquals(0, b.getInt(40))
    }

    @Test
    fun toMonoAveragesChannels() {
        val stereo = ByteArray(4 * 2)
        val b = ByteBuffer.wrap(stereo).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(100)
        b.putShort(200)   // フレーム 1 → 150
        b.putShort(-100)
        b.putShort(100)   // フレーム 2 → 0
        val mono = Wav.toMono(stereo, 2)
        assertEquals(4, mono.size)
        val m = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(150, m.getShort(0).toInt())
        assertEquals(0, m.getShort(2).toInt())
        // モノラルは素通し
        assertArrayEquals(ByteArray(4), Wav.toMono(ByteArray(4), 1))
    }

    @Test
    fun resample48kTo16kProducesOneThirdOfTheFrames() {
        val frames = 480
        val pcm = ByteArray(frames * 2)
        val b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) b.putShort((i * 10).toShort())
        val out = Wav.resample(pcm, from = 48_000, to = 16_000)
        assertEquals(160 * 2, out.size)
        // 同レート・不正レートは素通し
        assertArrayEquals(pcm, Wav.resample(pcm, 16_000, 16_000))
        assertArrayEquals(pcm, Wav.resample(pcm, 0, 16_000))
    }

    @Test
    fun sampleRateAndChannelsAreHonored() {
        val wav = Wav.pcm16(ByteArray(8), sampleRate = 8000, channels = 2)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, b.getShort(22).toInt())
        assertEquals(8000, b.getInt(24))
        assertEquals(32000, b.getInt(28)) // 8000 Hz * 4 byte/block
        assertEquals(4, b.getShort(32).toInt())
    }
}
