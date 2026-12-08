package dev.dpvr.g5.edit

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import io.github.wettyserial.g5.ble.G5BleTransport

/**
 * ライブ映像の暗所補正（設計書 §4.4）。表示中の TextureView だけに掛ける軽量 1 パスの AGSL。
 * 録画（LiveRecorder）と配信（LiveStreamer）はデコーダ出力の生 H.264 をそのまま使うので、
 * ここを通らない ＝ 表示だけを明るくしても記録・配信の画は変わらない。
 */
object LiveLowLightShader {
    /** エフェクトの入力（背後のレイヤ）を指す名前。createRuntimeShaderEffect の第 2 引数と一致させる。 */
    private const val CONTENT = "content"

    /**
     * ガンマ 0.68 で暗部を持ち上げ、暗い画素ほど強くリフトし、1.0 超だけを緩く圧縮する。
     * 暗い画素でも黒が浮かないよう、リフト量は輝度の 2 乗で減衰させる。
     *
     * `pow` の第 1 引数はモバイル GPU の `exp2(y * log2(x))` 実装で NaN を出さないよう
     * 0 ではなく 1e-5 を下限にする（黒画素 0.0 を渡すと未定義動作）。
     */
    private val AGSL = """
        uniform shader content;

        half4 main(float2 coord) {
            half4 src = content.eval(coord);
            float3 rgb = pow(max(float3(src.rgb), float3(1e-5)), float3(0.68));
            float lum = dot(rgb, float3(0.2126, 0.7152, 0.0722));
            rgb += (1.0 - lum) * (1.0 - lum) * 0.10 * rgb;
            rgb = rgb / (1.0 + max(rgb - 1.0, float3(0.0)) * 0.8);
            float gray = dot(rgb, float3(0.2126, 0.7152, 0.0722));
            rgb = mix(float3(gray), rgb, 1.06);
            return half4(half3(clamp(rgb, 0.0, 1.0)), src.a);
        }
    """.trimIndent()

    /**
     * 表示用エフェクト。生成はトグル時だけ（呼び出し側で remember して毎フレーム作らない）。
     * シェーダのコンパイル失敗等で `null` を返し、呼び出し側はエフェクト無しで表示を続ける
     * （`liveLowLight = true` が保存済みでもクラッシュループにしない）。
     */
    fun createRenderEffectOrNull(): RenderEffect? = runCatching {
        RenderEffect.createRuntimeShaderEffect(RuntimeShader(AGSL), CONTENT)
    }.onFailure {
        G5BleTransport.log("LOWLIGHT shader failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 旧シグネチャ（非 null）の後方互換。失敗時は無効果のエフェクトへ退避してクラッシュを防ぐ。
     * 新規コードは [createRenderEffectOrNull] を使う（Task 5 の LiveScreen で差し替え予定）。
     */
    fun createRenderEffect(): RenderEffect =
        createRenderEffectOrNull() ?: RenderEffect.createOffsetEffect(0f, 0f)
}
