package dev.dpvr.g5.stream

import dev.dpvr.g5.core.LiveRotation
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 回転後の出力サイズ。 */
data class VideoSize(val width: Int, val height: Int)

/**
 * 回転配信の計算だけを持つ純粋な部分（Android 非依存・JVM ユニットテスト対象）。
 * 実際のデコード/GL/エンコードは [RotatingTranscoder] が行う。
 */
object RotationMath {

    /** 時計回り [rotationDeg]（0/90/180/270）へ回したときの出力サイズ。90/270 は縦横が入れ替わる。 */
    fun rotatedSize(width: Int, height: Int, rotationDeg: Int): VideoSize {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        return if (LiveRotation.swapsAxes(rotationDeg)) VideoSize(h, w) else VideoSize(w, h)
    }

    /**
     * Z 軸回りの回転行列（4x4 列優先、glUniformMatrix4fv にそのまま渡せる形）。
     *
     * OpenGL ES の NDC は **+Y が上**、画面の画素座標は +Y が下なので、画素空間で時計回りの回転は
     * NDC では逆回り（符号反転）になる。`(c, s / -s, c)` だと 90/270 が 180° 上下反転するため、
     * `(c, -s / s, c)` を使う:
     *   x' = c*x + s*y
     *   y' = -s*x + c*y
     * 出力 Surface を回転後のサイズにしてあるので、NDC の回転がそのまま画素空間の回転になる。
     */
    fun matrix(rotationDeg: Int): FloatArray {
        val rad = Math.toRadians(LiveRotation.normalize(rotationDeg).toDouble())
        val c = Math.cos(rad).toFloat()
        val s = Math.sin(rad).toFloat()
        return floatArrayOf(
            c, -s, 0f, 0f,
            s, c, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
    }

    /** [matrix] を点 (x, y, 0) に適用する（検算・テスト用）。 */
    fun mapPoint(matrix: FloatArray, x: Float, y: Float): Pair<Float, Float> {
        val px = matrix[0] * x + matrix[4] * y + matrix[12]
        val py = matrix[1] * x + matrix[5] * y + matrix[13]
        return px to py
    }
}

/** 受信スレッドから渡す 1 フレーム分の H.264 Access Unit（Annex-B）。 */
data class AccessUnit(val data: ByteArray, val keyFrame: Boolean, val ptsUs: Long)

/**
 * 受信スレッドと GL スレッドの間の有界キュー。受信側は絶対に待たせない。
 * 満杯のときは「新しい非キーフレーム」を捨て、キーフレームが来たら最古の非キーフレームを
 * 1 つ追い出して入れる（キーだけが残っていれば新規も捨てる。遅延より正しさを優先）。
 */
class AccessUnitQueue(capacity: Int = DEFAULT_CAPACITY) {

    private val max = capacity.coerceAtLeast(1)
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val items = ArrayList<AccessUnit>(max)

    /** 入れたら true、捨てたら false。 */
    fun offer(au: AccessUnit): Boolean = lock.withLock {
        when {
            items.size < max -> {
                items.add(au)
                notEmpty.signalAll()
                true
            }
            !au.keyFrame -> false
            else -> {
                val victim = items.indexOfFirst { !it.keyFrame }
                if (victim < 0) {
                    false
                } else {
                    items.removeAt(victim)
                    items.add(au)
                    notEmpty.signalAll()
                    true
                }
            }
        }
    }

    /** [timeoutMs] まで待って 1 件取り出す。来なければ null。 */
    fun poll(timeoutMs: Long): AccessUnit? = lock.withLock {
        if (items.isEmpty() && timeoutMs > 0) notEmpty.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (items.isEmpty()) null else items.removeAt(0)
    }

    fun clear() = lock.withLock { items.clear() }

    val size: Int get() = lock.withLock { items.size }

    companion object {
        const val DEFAULT_CAPACITY = 6
    }
}
