package dev.dpvr.g5.edit

import java.io.File
import kotlin.math.roundToInt

/**
 * 実画像テスト用の JPEG リーダ。設計 §6 P1 の「`ImageIO.read` で読み込む」を実行時に満たす。
 *
 * Android のユニットテストはコンパイル時に android.jar を bootclasspath にするため、
 * `java.awt` / `javax.imageio` はコンパイル時に解決できない（テスト実行 JVM には存在する）。
 * そのため ImageIO をリフレクションで呼び、縮小（面積平均）だけを自前で行う。
 */
internal object JvmImageLoader {

    class Rgb(val width: Int, val height: Int, val pixels: IntArray)

    /** [file] を ImageIO で読み、最大長辺 [maxEdge] px へ面積平均で縮小して返す。 */
    fun readScaled(file: File, maxEdge: Int): Rgb? {
        val io = Class.forName("javax.imageio.ImageIO")
        val img = io.getMethod("read", File::class.java).invoke(null, file) ?: return null
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val getRgb = cls.getMethod(
            "getRGB",
            Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
            IntArray::class.java, Integer.TYPE, Integer.TYPE,
        )

        val scale = maxEdge.toDouble() / maxOf(w, h)
        val dw = maxOf(1, (w * scale).roundToInt())
        val dh = maxOf(1, (h * scale).roundToInt())
        val sumR = IntArray(dw * dh)
        val sumG = IntArray(dw * dh)
        val sumB = IntArray(dw * dh)
        val count = IntArray(dw * dh)
        val destX = IntArray(w) { it * dw / w }
        val row = IntArray(w)

        for (y in 0 until h) {
            getRgb.invoke(img, 0, y, w, 1, row, 0, w)
            val base = (y * dh / h) * dw
            for (x in 0 until w) {
                val p = row[x]
                val di = base + destX[x]
                sumR[di] += (p shr 16) and 0xFF
                sumG[di] += (p shr 8) and 0xFF
                sumB[di] += p and 0xFF
                count[di]++
            }
        }

        val out = IntArray(dw * dh)
        for (i in out.indices) {
            val n = count[i]
            if (n == 0) {
                out[i] = 0xFF000000.toInt()
            } else {
                val r = (sumR[i].toFloat() / n).roundToInt()
                val g = (sumG[i].toFloat() / n).roundToInt()
                val b = (sumB[i].toFloat() / n).roundToInt()
                out[i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }
        return Rgb(dw, dh, out)
    }
}
