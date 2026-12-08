package dev.dpvr.g5.media

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import io.github.wettyserial.g5.ble.G5BleTransport

/**
 * ライブ映像の鮮明化（シャープ＋コントラスト＋彩度）。G5 のライブは 640x480・約 410kbps 固定で
 * グラス側では上げられない（docs/live-investigation.md §7）ため、スマホ側で見た目だけ整える。
 *
 * 同じ式を 2 か所で使う（値はここが唯一の正本）:
 *  - 表示: TextureView に掛ける AGSL の RenderEffect（[createRenderEffectOrNull]）
 *  - 録画・配信: RotatingTranscoder の GL 再エンコード（[GLSL_FRAGMENT]、2 倍に拡大してから掛ける）
 *
 * 式: 上下左右 4 近傍の平均との差を [SHARPEN] 倍だけ足す（アンシャープマスク）→ 0.5 中心に
 * [CONTRAST] 倍 → 輝度を軸に [SATURATION] 倍。
 */
object LiveEnhance {
    const val SHARPEN = 0.9f
    const val CONTRAST = 1.08f
    const val SATURATION = 1.15f

    /** 録画・配信の拡大率と、そのときのビットレート（640x480 → 960x1280 相当）。 */
    const val SCALE = 2
    const val BITRATE = 3_000_000

    private const val CONTENT = "content"

    private val AGSL = """
        uniform shader content;
        uniform float uStep;

        float3 px(float2 c) { return float3(content.eval(c).rgb); }

        half4 main(float2 coord) {
            half4 src = content.eval(coord);
            float3 c = float3(src.rgb);
            float3 blur = (px(coord + float2(uStep, 0.0)) + px(coord - float2(uStep, 0.0)) +
                px(coord + float2(0.0, uStep)) + px(coord - float2(0.0, uStep))) * 0.25;
            float3 rgb = c + (c - blur) * $SHARPEN;
            rgb = (rgb - 0.5) * $CONTRAST + 0.5;
            float gray = dot(rgb, float3(0.2126, 0.7152, 0.0722));
            rgb = mix(float3(gray), rgb, $SATURATION);
            return half4(half3(clamp(rgb, 0.0, 1.0)), src.a);
        }
    """.trimIndent()

    /** RotatingTranscoder 用（外部 OES テクスチャ）。uTexel は元画像 1 画素分のテクスチャ座標。 */
    val GLSL_FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES sTexture;
        uniform vec2 uTexel;
        varying vec2 vTexCoord;
        void main() {
            vec3 c = texture2D(sTexture, vTexCoord).rgb;
            vec3 blur = (texture2D(sTexture, vTexCoord + vec2(uTexel.x, 0.0)).rgb +
                texture2D(sTexture, vTexCoord - vec2(uTexel.x, 0.0)).rgb +
                texture2D(sTexture, vTexCoord + vec2(0.0, uTexel.y)).rgb +
                texture2D(sTexture, vTexCoord - vec2(0.0, uTexel.y)).rgb) * 0.25;
            vec3 rgb = c + (c - blur) * $SHARPEN;
            rgb = (rgb - 0.5) * $CONTRAST + 0.5;
            float gray = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
            rgb = mix(vec3(gray), rgb, $SATURATION);
            gl_FragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
        }
    """.trimIndent()

    /**
     * 表示用。[stepPx] は元映像 1 画素が画面で何 px か（拡大表示なので 1 より大きい）。
     * 失敗時は null（呼び出し側は補正なしで表示を続ける）。
     */
    fun createRenderEffectOrNull(stepPx: Float): RenderEffect? = runCatching {
        val shader = RuntimeShader(AGSL)
        shader.setFloatUniform("uStep", stepPx.coerceAtLeast(1f))
        RenderEffect.createRuntimeShaderEffect(shader, CONTENT)
    }.onFailure {
        G5BleTransport.log("ENHANCE shader failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()
}
