package dev.dpvr.g5.edit

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import io.github.wettyserial.g5.ble.G5BleTransport

/**
 * 写真編集の AGSL シェーダ（設計 §4.2.4）。
 *
 * 数式は [CpuPhotoProcessor]（JVM テスト済みの参照実装）と同一。違いは実行場所だけ。
 * 処理順序は `① denoise → ② WB・露出・シャドウ/ハイライト・S 字コントラスト・彩度・フィルタ →
 * ③ 閾値付き USM`。②③ はシェーダ内でこの順に評価する。
 *
 * `createChainEffect(tone, denoise)` は「denoise を先に適用 → tone」の順で連結される。
 *
 * サンプリング規約: AGSL の `coord` は **画素座標** なので、隣接画素は `coord + (dx, dy)` で読む
 * （`1/w, 1/h` を足すと全タップが同一画素になり効果が消える）。外周は `imageSize` で
 * クランプして端の画素を複製し、`TileMode.DECAL` の透明黒が混ざらないようにする。
 */
object PhotoShader {

    /** 入力画像を受ける uniform 名。`RenderEffect.createRuntimeShaderEffect` の第 2 引数と一致させる。 */
    const val INPUT_SHADER = "inputShader"

    /** ① YCbCr 5×5 エッジ保持バイラテラル（[CpuPhotoProcessor.denoise] と同一式）。 */
    const val DENOISE_SHADER = """
uniform shader inputShader;
uniform float2 imageSize;
uniform float strength;

float lumaOf(float3 c) {
    return dot(c, float3(0.299, 0.587, 0.114));
}

float2 sampleAt(float2 p) {
    return clamp(p, float2(0.5), imageSize - float2(0.5));
}

half4 main(float2 coord) {
    float3 c = float3(inputShader.eval(sampleAt(coord)).rgb);
    float yc = lumaOf(c);
    float cbc = (c.b - yc) * 0.5643;
    float crc = (c.r - yc) * 0.7133;

    float sigmaY = 0.04 + 0.08 * strength;
    float sigmaC = 0.12 + 0.20 * strength;
    float invY = 1.0 / (2.0 * sigmaY * sigmaY);
    float invC = 1.0 / (2.0 * sigmaC * sigmaC);

    float sumY = 0.0;
    float wsumY = 0.0;
    float sumCb = 0.0;
    float sumCr = 0.0;
    float wsumC = 0.0;

    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            float2 off = float2(float(dx), float(dy));
            float3 n = float3(inputShader.eval(sampleAt(coord + off)).rgb);
            float ny = lumaOf(n);
            float ncb = (n.b - ny) * 0.5643;
            float ncr = (n.r - ny) * 0.7133;
            float d = ny - yc;
            // 空間重み sigma_s = 1.5 → 2*sigma_s^2 = 4.5
            float ws = exp(-dot(off, off) / 4.5);
            float wy = ws * exp(-d * d * invY);
            float wc = ws * exp(-d * d * invC);
            sumY += ny * wy;
            wsumY += wy;
            sumCb += ncb * wc;
            sumCr += ncr * wc;
            wsumC += wc;
        }
    }

    float y2 = yc + (sumY / wsumY - yc) * strength;
    float cb2 = cbc + (sumCb / wsumC - cbc) * strength;
    float cr2 = crc + (sumCr / wsumC - crc) * strength;

    float3 rgb = float3(
        y2 + 1.402 * cr2,
        y2 - 0.344136 * cb2 - 0.714136 * cr2,
        y2 + 1.772 * cb2
    );
    return half4(half3(clamp(rgb, 0.0, 1.0)), 1.0);
}
"""

    /** ② WB・露出・トーン・彩度・フィルタ + ③ 閾値付き USM（[CpuPhotoProcessor.toneCurve] / `unsharpMask` と同一式）。 */
    const val TONE_SHARPEN_SHADER = """
uniform shader inputShader;
uniform float2 imageSize;
uniform float brightness;
uniform float contrast;
uniform float saturation;
uniform float temperature;
uniform float tint;
uniform float shadows;
uniform float highlights;
uniform float sharpness;
uniform float filterStrength;
uniform int filterId;

// CpuPhotoProcessor.smoothStep（S 字トーンカーブ）
float sCurve(float x) {
    return x * x * (3.0 - 2.0 * x);
}

float3 filterGain(int id) {
    if (id == 1) return float3(1.01, 1.0, 1.0);   // VIVID
    if (id == 3) return float3(1.08, 1.0, 0.93);  // WARM
    if (id == 4) return float3(0.94, 1.0, 1.08);  // COOL
    if (id == 5) return float3(1.04, 1.0, 1.03);  // CINEMA
    return float3(1.0);
}

float filterSaturation(int id) {
    if (id == 1) return 1.30;
    if (id == 2) return 1.08;
    if (id == 3) return 1.05;
    if (id == 4) return 1.02;
    if (id == 5) return 0.90;
    if (id == 6) return 0.0;   // MONO
    if (id == 7) return 1.10;
    return 1.0;
}

float filterContrast(int id) {
    if (id == 1) return 0.25;
    if (id == 2) return 0.08;
    if (id == 3) return 0.04;
    if (id == 4) return 0.04;
    if (id == 5) return 0.22;
    if (id == 6) return 0.06;
    if (id == 7) return 0.40;
    return 0.0;
}

float2 sampleAt(float2 p) {
    return clamp(p, float2(0.5), imageSize - float2(0.5));
}

float3 applyFilter(float3 c, int id, float strength) {
    // CPU 実装と同じく、ゲインも強度で 1.0 へ寄せる
    float3 gain = mix(float3(1.0), filterGain(id), strength);
    float sat = 1.0 + (filterSaturation(id) - 1.0) * strength;
    float amt = filterContrast(id) * strength;
    float lum = clamp(dot(c, float3(0.299, 0.587, 0.114)), 0.0, 1.0);
    float3 v = clamp(c * gain, 0.0, 1.0);
    v = lum + (v - lum) * sat;
    if (amt > 0.0) {
        float3 s = clamp(v, 0.0, 1.0);
        v += (s * s * (3.0 - 2.0 * s) - v) * min(amt, 0.9);
    }
    return clamp(v, 0.0, 1.0);
}

float3 toneMap(float3 c) {
    float3 gain = float3(
        1.0 + 0.25 * temperature + 0.12 * tint,
        1.0 - 0.22 * tint,
        1.0 - 0.25 * temperature + 0.12 * tint
    );
    float exposure = exp2(brightness * 0.35);
    float3 v = c * gain * exposure;

    float lum = clamp(dot(v, float3(0.299, 0.587, 0.114)), 0.0, 1.0);
    float tone = lum + shadows * (1.0 - lum) * (1.0 - lum) * 0.35 + highlights * lum * lum * 0.35;
    tone = clamp(tone, 0.0, 1.0);
    if (contrast >= 0.0) {
        float amount = min(contrast * 2.6, 0.95);
        tone += (sCurve(tone) - tone) * amount;
    } else {
        tone += (0.5 - tone) * min(-contrast, 0.9);
    }
    float scale = lum > 1e-4 ? tone / lum : 1.0;
    v *= scale;

    v = tone + (v - tone) * saturation;

    if (filterId != 0 && filterStrength > 0.0) {
        v = applyFilter(v, filterId, filterStrength);
    }
    return clamp(v, 0.0, 1.0);
}

half4 main(float2 coord) {
    float3 c = toneMap(float3(inputShader.eval(sampleAt(coord)).rgb));
    if (sharpness > 0.0) {
        float amount = sharpness * 1.5;
        // 中心画素は c を再利用する（同じ toneMap の二重評価を避ける）
        float3 blur = c;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                float2 p = sampleAt(coord + float2(float(dx), float(dy)));
                blur += toneMap(float3(inputShader.eval(p).rgb));
            }
        }
        blur /= 9.0;
        float3 diff = c - blur;
        c += float3(
            abs(diff.r) > 0.03 ? diff.r : 0.0,
            abs(diff.g) > 0.03 ? diff.g : 0.0,
            abs(diff.b) > 0.03 ? diff.b : 0.0
        ) * amount;
        c = clamp(c, 0.0, 1.0);
    }
    return half4(half3(c), 1.0);
}
"""

    /**
     * [params] の色調処理をまとめた [RenderEffect]。色調系がすべて初期値なら null（効果なし）。
     *
     * @param imageWidthPx 効果を掛けるレイヤの幅（画素）
     * @param imageHeightPx 同じく高さ（画素）
     */
    fun createRenderEffect(
        params: PhotoEditParams,
        imageWidthPx: Float,
        imageHeightPx: Float,
    ): RenderEffect? {
        if (!CpuPhotoProcessor.hasEffect(params)) return null
        // シェーダのコンパイル失敗等でプレビューを落とさない（書出側は CPU 参照実装へフォールバックする）
        return runCatching {
            val tone = createToneSharpen(params, imageWidthPx, imageHeightPx)
            val denoise = if (params.denoise > 0f) {
                createDenoise(params.denoise, imageWidthPx, imageHeightPx)
            } else {
                null
            }
            if (denoise == null) tone else RenderEffect.createChainEffect(tone, denoise)
        }.onFailure {
            G5BleTransport.log("PHOTO shader failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    /** ② ③ の 1 パス（WB・露出・トーン・彩度・フィルタ・USM）。[RuntimeShader] 生成は [createRenderEffect] が包む。 */
    private fun createToneSharpen(params: PhotoEditParams, imageWidthPx: Float, imageHeightPx: Float): RenderEffect {
        val shader = RuntimeShader(TONE_SHARPEN_SHADER).apply {
            setFloatUniform("imageSize", safeSize(imageWidthPx), safeSize(imageHeightPx))
            setFloatUniform("brightness", params.brightness.coerceIn(-1f, 1f))
            setFloatUniform("contrast", params.contrast.coerceIn(-1f, 1f))
            setFloatUniform(
                "saturation",
                (1f + params.saturation.coerceIn(-1f, 1f)).coerceIn(0f, 1.8f),
            )
            setFloatUniform("temperature", params.temperature.coerceIn(-1f, 1f))
            setFloatUniform("tint", params.tint.coerceIn(-1f, 1f))
            setFloatUniform("shadows", params.shadows.coerceIn(-1f, 1f))
            setFloatUniform("highlights", params.highlights.coerceIn(-1f, 1f))
            setFloatUniform("sharpness", params.sharpness.coerceIn(0f, 1f))
            setFloatUniform("filterStrength", params.filterStrength.coerceIn(0f, 1f))
            setIntUniform("filterId", params.filter.ordinal)
        }
        return RenderEffect.createRuntimeShaderEffect(shader, INPUT_SHADER)
    }

    /** ① ノイズ除去の 1 パス。 */
    private fun createDenoise(strength: Float, imageWidthPx: Float, imageHeightPx: Float): RenderEffect {
        val shader = RuntimeShader(DENOISE_SHADER).apply {
            setFloatUniform("imageSize", safeSize(imageWidthPx), safeSize(imageHeightPx))
            setFloatUniform("strength", strength.coerceIn(0.02f, 1f))
        }
        return RenderEffect.createRuntimeShaderEffect(shader, INPUT_SHADER)
    }

    /** [android.graphics.RuntimeShader] の uniform は 1 以上であること（0 だと clamp が壊れる）。 */
    private fun safeSize(px: Float): Float = if (px.isFinite() && px >= 1f) px else 1f
}
