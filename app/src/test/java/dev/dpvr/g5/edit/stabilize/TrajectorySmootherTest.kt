package dev.dpvr.g5.edit.stabilize

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 設計 §4.3.1-4 / §6 P3「60 フレーム合成ブレ軌道で平滑化後のフレーム間ジッタ分散が 60% 以上削減、
 * かつ全フレーム変位がクロップ上限内」。
 */
class TrajectorySmootherTest {

    private val width = SyntheticVideo.WIDTH
    private val height = SyntheticVideo.HEIGHT

    @Test
    fun presetsMatchDesignNumbers() {
        with(TrajectorySmoother.Preset.STANDARD) {
            assertEquals(10, sigmaFrames)
            assertEquals(30, radiusFrames)
            assertEquals(0.05f, maxShiftRatio, 1e-6f)
            assertEquals(3.5f, maxRotDeg, 1e-6f)
            assertEquals(1.12f, minZoom, 1e-6f)
        }
        with(TrajectorySmoother.Preset.STRONG) {
            assertEquals(20, sigmaFrames)
            assertEquals(60, radiusFrames)
            assertEquals(0.08f, maxShiftRatio, 1e-6f)
            assertEquals(6.0f, maxRotDeg, 1e-6f)
            assertEquals(1.22f, minZoom, 1e-6f)
        }
    }

    @Test
    fun emptyMotionReturnsPresetMinZoom() {
        val track = TrajectorySmoother.buildTrack(
            emptyList(), LongArray(0), width, height, TrajectorySmoother.Preset.STANDARD,
        )
        assertTrue(track.frameTransforms.isEmpty())
        assertEquals(1.12f, track.zoom, 1e-6f)
    }

    @Test
    fun staticFramesNeedNoCorrection() {
        val n = 20
        val motions = List(n) { RigidRansac.FrameMotion.ZERO }
        val track = TrajectorySmoother.buildTrack(
            motions, SyntheticVideo.frameTimes(n), width, height, TrajectorySmoother.Preset.STANDARD,
        )
        assertEquals(n, track.frameTransforms.size)
        for (t in track.frameTransforms) {
            assertEquals(0f, t.dxPx, 1e-5f)
            assertEquals(0f, t.dyPx, 1e-5f)
            assertEquals(0f, t.rotDeg, 1e-5f)
        }
        assertEquals(1.12f, track.zoom, 1e-6f)
    }

    @Test
    fun clampTanhStaysWithinLimit() {
        assertEquals(0.0, TrajectorySmoother.clampTanh(0.0, 10.0), 1e-9)
        assertTrue(TrajectorySmoother.clampTanh(40.0, 10.0) < 10.0)
        assertTrue(TrajectorySmoother.clampTanh(-40.0, 10.0) > -10.0)
        assertEquals(0.0, TrajectorySmoother.clampTanh(5.0, 0.0), 1e-9)
    }

    @Test
    fun requiredZoomIsOneWithoutCorrection() {
        assertEquals(1.0, TrajectorySmoother.requiredZoom(0.0, 0.0, 0.0, width, height), 1e-9)
        // 横に 5% 平行移動すると約 1.10 倍必要
        assertEquals(
            1.10,
            TrajectorySmoother.requiredZoom(0.05 * width, 0.0, 0.0, width, height),
            0.01,
        )
    }

    @Test
    fun sixtyFrameJitterIsReducedByAtLeast60Percent() {
        val frames = 60
        val base = SyntheticVideo.texture(width, height)
        val images = SyntheticVideo.jitterTrajectory(frames).map {
            SyntheticVideo.warp(base, width, height, it)
        }

        val motions = ArrayList<RigidRansac.FrameMotion>(frames)
        motions += RigidRansac.FrameMotion.ZERO
        for (i in 1 until frames) {
            motions += RigidRansac.estimateMotion(images[i - 1], images[i], width, height)
        }
        val times = SyntheticVideo.frameTimes(frames)

        for (preset in TrajectorySmoother.Preset.values()) {
            val track = TrajectorySmoother.buildTrack(motions, times, width, height, preset)
            assertEquals(frames, track.frameTransforms.size)

            val rawDx = DoubleArray(frames - 1) { motions[it + 1].dxPx.toDouble() }
            val rawDy = DoubleArray(frames - 1) { motions[it + 1].dyPx.toDouble() }
            val rawRot = DoubleArray(frames - 1) {
                Math.toDegrees(motions[it + 1].dThetaRad.toDouble())
            }
            val stabDx = DoubleArray(frames - 1) {
                (motions[it + 1].dxPx +
                    track.frameTransforms[it + 1].dxPx - track.frameTransforms[it].dxPx).toDouble()
            }
            val stabDy = DoubleArray(frames - 1) {
                (motions[it + 1].dyPx +
                    track.frameTransforms[it + 1].dyPx - track.frameTransforms[it].dyPx).toDouble()
            }
            val stabRot = DoubleArray(frames - 1) {
                Math.toDegrees(motions[it + 1].dThetaRad.toDouble()) +
                    (track.frameTransforms[it + 1].rotDeg - track.frameTransforms[it].rotDeg)
            }

            val redX = reduction(rawDx, stabDx)
            val redY = reduction(rawDy, stabDy)
            val redRot = reduction(rawRot, stabRot)
            println(
                "$preset: reduction dx=${percent(redX)}% dy=${percent(redY)}% rot=${percent(redRot)}% " +
                    "zoom=${track.zoom} " +
                    "maxCorr=(${"%.2f".format(track.frameTransforms.maxOf { abs(it.dxPx) })}, " +
                    "${"%.2f".format(track.frameTransforms.maxOf { abs(it.dyPx) })}, " +
                    "${"%.2f".format(track.frameTransforms.maxOf { abs(it.rotDeg) })}°) " +
                    "rawStd=(${"%.2f".format(Math.sqrt(variance(rawDx)))}, " +
                    "${"%.2f".format(Math.sqrt(variance(rawDy)))}, " +
                    "${"%.2f".format(Math.sqrt(variance(rawRot)))}) " +
                    "stabStd=(${"%.2f".format(Math.sqrt(variance(stabDx)))}, " +
                    "${"%.2f".format(Math.sqrt(variance(stabDy)))}, " +
                    "${"%.2f".format(Math.sqrt(variance(stabRot)))})",
            )

            assertTrue("$preset dx reduction $redX", redX >= 0.60)
            assertTrue("$preset dy reduction $redY", redY >= 0.60)
            assertTrue("$preset rot reduction $redRot", redRot >= 0.60)

            // 全フレーム変位がクロップ上限内（設計 §4.3.1-4）
            val maxDx = preset.maxShiftRatio * width
            val maxDy = preset.maxShiftRatio * height
            for (t in track.frameTransforms) {
                assertTrue("$preset dx=${t.dxPx} > $maxDx", abs(t.dxPx) <= maxDx)
                assertTrue("$preset dy=${t.dyPx} > $maxDy", abs(t.dyPx) <= maxDy)
                assertTrue("$preset rot=${t.rotDeg} > ${preset.maxRotDeg}", abs(t.rotDeg) <= preset.maxRotDeg)
            }
            assertTrue("$preset zoom=${track.zoom} < minZoom", track.zoom >= preset.minZoom - 1e-6f)
            assertTrue("$preset zoom=${track.zoom} > 1.30", track.zoom <= TrajectorySmoother.MAX_ZOOM + 1e-6f)
        }
    }

    private fun percent(v: Double) = "%.2f".format(v * 100)

    private fun reduction(raw: DoubleArray, stab: DoubleArray): Double {
        val rawVar = variance(raw)
        if (rawVar <= 1e-12) return 1.0
        return 1.0 - variance(stab) / rawVar
    }

    private fun variance(v: DoubleArray): Double {
        if (v.isEmpty()) return 0.0
        val mean = v.average()
        return v.sumOf { (it - mean) * (it - mean) } / v.size
    }
}
