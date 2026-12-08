package dev.dpvr.g5.edit

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 実物サンプル（captures/ は gitignore 対象）に対する画質改善の数値検証。
 * サンプルが無い環境では [assumeTrue] でスキップする（CI・他開発者のビルドを壊さない）。
 *
 * 読み込みは最大長辺 1024px に縮小し、解析（AutoEnhance）→ CPU 処理（CpuPhotoProcessor）を適用する。
 * 縮小しても 5/95 パーセンタイルは全解像度の実測（IMAG0004 span≈154, RGB 平均差 9 前後）と一致する。
 */
class RealImageEnhanceTest {

    private val captures = File(System.getenv("G5_SAMPLE_DIR") ?: "../captures/g5files")

    private class Sample(val name: String, val width: Int, val height: Int, var pixels: IntArray)

    private data class Metrics(
        val p5: Float,
        val p95: Float,
        val meanR: Float,
        val meanG: Float,
        val meanB: Float,
        /** 0 または 255 になったチャンネルを持つ画素の割合（0..1）。 */
        val clipped: Float,
    ) {
        val span: Float get() = p95 - p5
        val cast: Float get() = maxOf(meanR, meanG, meanB) - minOf(meanR, meanG, meanB)
    }

    private fun load(name: String, maxEdge: Int = 1024): Sample {
        val file = File(captures, name)
        assumeTrue("sample missing (captures/ is gitignored): ${file.path}", file.isFile)
        // JDK の JPEG ネイティブ（libjpeg）が無いビルド機ではスキップする
        val rgb = runCatching { JvmImageLoader.readScaled(file, maxEdge) }.getOrNull()
        assumeTrue("cannot decode: ${file.path}", rgb != null)
        return Sample(name, rgb!!.width, rgb.height, rgb.pixels)
    }

    private fun metrics(px: IntArray): Metrics {
        val hist = IntArray(256)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var clip = 0
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            hist[(0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(0, 255)]++
            sumR += r
            sumG += g
            sumB += b
            if (r == 0 || r == 255 || g == 0 || g == 255 || b == 0 || b == 255) clip++
        }
        val n = px.size
        return Metrics(
            p5 = percentile(hist, n, 5f),
            p95 = percentile(hist, n, 95f),
            meanR = (sumR / n).toFloat(),
            meanG = (sumG / n).toFloat(),
            meanB = (sumB / n).toFloat(),
            clipped = clip.toFloat() / n,
        )
    }

    private fun percentile(hist: IntArray, n: Int, p: Float): Float {
        val target = p / 100f * (n - 1)
        var cum = 0L
        for (i in 0..255) {
            cum += hist[i]
            if (cum > target) return i.toFloat()
        }
        return 255f
    }

    private fun report(tag: String, quality: String, before: Metrics, after: Metrics) {
        println(
            "[$tag] $quality " +
                "span ${before.span} -> ${after.span} (${after.span - before.span}) / " +
                "cast ${before.cast} -> ${after.cast} " +
                "(${100f - after.cast / before.cast * 100f}%減) / " +
                "clip ${before.clipped * 100f}% -> ${after.clipped * 100f}%",
        )
    }

    private fun enhance(sample: Sample): PhotoEditParams {
        val analysis = PhotoAnalyzer.analyze(sample.pixels, sample.width, sample.height)
        val params = AutoEnhance.suggest(analysis)
        println(
            "[${sample.name}] analysis p5=${analysis.p5} p50=${analysis.p50} p95=${analysis.p95} " +
                "p98=${analysis.p98} avg=(${analysis.avgR},${analysis.avgG},${analysis.avgB}) " +
                "sigma=${analysis.noiseSigma} -> $params",
        )
        sample.pixels = CpuPhotoProcessor.process(sample.pixels, sample.width, sample.height, params)
        return params
    }

    @Test
    fun imag0004_spanExpandsBy15AndCastShrinksBy30Percent() {
        val sample = load("IMAG0004.JPG")
        val before = metrics(sample.pixels)
        enhance(sample)
        val after = metrics(sample.pixels)
        report(sample.name, "${sample.width}x${sample.height}", before, after)

        // 設計 §6 P1: 輝度 (p95 - p5) が適用前より +15 以上拡大
        assertTrue(
            "span ${before.span} -> ${after.span} (need >= ${before.span + 15f})",
            after.span >= before.span + 15f,
        )
        // 設計 §6 P1: RGB 平均の最大差が 30% 以上縮小
        assertTrue(
            "cast ${before.cast} -> ${after.cast} (need <= ${before.cast * 0.7f})",
            after.cast <= before.cast * 0.7f,
        )
        // 設計 §6 P1: 白飛び/黒つぶれ画素が 2% 未満
        assertTrue("clipped ${after.clipped}", after.clipped < 0.02f)
    }

    @Test
    fun imag0002_castShrinksBy30PercentWithoutClipping() {
        val sample = load("IMAG0002.JPG")
        val before = metrics(sample.pixels)
        enhance(sample)
        val after = metrics(sample.pixels)
        report(sample.name, "${sample.width}x${sample.height}", before, after)

        assertTrue(
            "cast ${before.cast} -> ${after.cast} (need <= ${before.cast * 0.7f})",
            after.cast <= before.cast * 0.7f,
        )
        assertTrue("clipped ${after.clipped}", after.clipped < 0.02f)
    }
}
