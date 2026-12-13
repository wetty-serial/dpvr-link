package dev.dpvr.g5.edit

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.wettyserial.g5.G5Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max

/**
 * 写真の上下左右（0/90/180/270°）の判定。
 * 判定モデルは deep-image-orientation-detection v2（EfficientNetV2-S, MIT, DuarteBarbosa）。
 * 約 80MB あるため APK に入れず、初回に Hugging Face から `files/models/` へ取得する。
 */
object PhotoOrientation {
    private const val URL =
        "https://huggingface.co/DuarteBarbosa/deep-image-orientation-detection/resolve/" +
            "9bc7687b9fd5152e220084ca23e13e7fa1daec38/orientation_model_v2_0.9882.onnx"
    private const val SHA256 = "cffe911c1dff47fbfbbd90110aaab9c07134645c460d35b3ae8832079bea91ba"
    private const val SIZE = 80_578_424L
    private const val INPUT = 384
    private const val RESIZE = 416
    private const val MIN_PROB = 0.7f
    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    private var session: OrtSession? = null
    private var failedAt = 0L

    private fun log(s: String) = G5Log.i("ORIENT $s")

    private fun modelFile(ctx: Context) = File(ctx.filesDir, "models/orientation_v2.onnx")

    /** モデルが取得済みか（取りに行かない）。 */
    fun hasModel(ctx: Context): Boolean = modelFile(ctx).let { it.isFile && it.length() == SIZE }

    /** モデルが手元にあるか（無ければ取りに行く。失敗後 10 分は再試行しない）。IO スレッドから呼ぶ。 */
    @Synchronized
    fun ensureModel(ctx: Context): Boolean {
        val f = modelFile(ctx)
        if (f.isFile && f.length() == SIZE) return true
        if (System.currentTimeMillis() - failedAt < 10 * 60_000L) return false
        f.parentFile?.mkdirs()
        val part = File(f.parentFile, f.name + ".part")
        val ok = runCatching {
            val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(URL).build()).execute().use { res ->
                check(res.isSuccessful) { "HTTP ${res.code}" }
                val md = MessageDigest.getInstance("SHA-256")
                part.outputStream().use { out ->
                    checkNotNull(res.body) { "empty body" }.byteStream().use { input ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
                val hex = md.digest().joinToString("") { "%02x".format(it) }
                check(hex == SHA256) { "sha mismatch $hex" }
            }
            check(part.renameTo(f)) { "rename" }
        }
        ok.onFailure {
            part.delete()
            failedAt = System.currentTimeMillis()
            log("model download ERR ${it.javaClass.simpleName}: ${it.message}")
        }
        if (ok.isSuccess) log("model ready")
        return ok.isSuccess
    }

    @Synchronized
    private fun session(ctx: Context): OrtSession? {
        session?.let { return it }
        if (!ensureModel(ctx)) return null
        val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        return OrtEnvironment.getEnvironment()
            .createSession(modelFile(ctx).absolutePath, opts)
            .also { session = it }
    }

    /**
     * [file] を正しい向きにするため時計回りに回す角度（0/90/180/270）。
     * モデルが無いときは null（「まだ判定していない」。確信が低いときは 0 = 回さない）。
     */
    fun clockwiseCorrection(ctx: Context, file: File): Int? {
        val s = session(ctx) ?: return null
        val bmp = decodeInput(file) ?: return null
        val x = FloatArray(3 * INPUT * INPUT)
        val px = IntArray(INPUT * INPUT)
        bmp.getPixels(px, 0, INPUT, 0, 0, INPUT, INPUT)
        bmp.recycle()
        val plane = INPUT * INPUT
        for (i in 0 until plane) {
            val p = px[i]
            x[i] = (((p shr 16) and 0xFF) / 255f - MEAN[0]) / STD[0]
            x[plane + i] = (((p shr 8) and 0xFF) / 255f - MEAN[1]) / STD[1]
            x[2 * plane + i] = ((p and 0xFF) / 255f - MEAN[2]) / STD[2]
        }
        val env = OrtEnvironment.getEnvironment()
        val logits = OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong())).use { t ->
            s.run(mapOf("input" to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<FloatArray>)[0]
            }
        }
        val m = logits.max()
        val e = logits.map { exp(it - m) }
        val sum = e.sum()
        val probs = e.map { it / sum }
        val cls = probs.indices.maxBy { probs[it] }
        log("${file.name} class=$cls p=${"%.2f".format(probs[cls])}")
        if (probs[cls] < MIN_PROB) return 0 // 自信が無ければ回さない（判定済み扱い）
        // 0: 正立, 1: 時計回り 90° で正立, 2: 180°, 3: 反時計回り 90°
        return when (cls) {
            1 -> 90
            2 -> 180
            3 -> 270
            else -> 0
        }
    }

    /** 学習時と同じ前処理: 416x416 へ縦横比を無視して縮め、中央 384x384 を切り出す。 */
    private fun decodeInput(file: File): Bitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, b)
        if (b.outWidth <= 0 || b.outHeight <= 0) return null
        var sample = 1
        while (max(b.outWidth, b.outHeight) / (sample * 2) >= RESIZE * 2) sample *= 2
        val src = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 },
        ) ?: return null
        val scaled = Bitmap.createScaledBitmap(src, RESIZE, RESIZE, true)
        if (scaled !== src) src.recycle()
        val off = (RESIZE - INPUT) / 2
        val crop = Bitmap.createBitmap(scaled, off, off, INPUT, INPUT)
        if (crop !== scaled) scaled.recycle()
        return crop
    }
}
