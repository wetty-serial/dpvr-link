package dev.dpvr.g5.core

/**
 * ライブ映像の回転。G5 を縦撮り設定にすると 640×480 の中身が 90° 倒れて届くので、
 * 表示側（TextureView）と録画側（MediaMuxer の orientation hint）で同じ値を使う。
 * 0/90/180/270 は「時計回りに何度か」で持つ（270 = 反時計回り 90 = 既定の正立）。
 */
object LiveRotation {
    const val DEFAULT = 270

    /** 90 度単位へ丸める（負値・360 以上も受ける）。 */
    fun normalize(deg: Int): Int {
        val d = ((deg % 360) + 360) % 360
        return d / 90 * 90
    }

    /** 0x48 の 0x61（縦横撮影）から初期値を決める。不明なら既定（270 = 縦撮り）。 */
    fun fromPortrait(portrait: Boolean?): Int = when (portrait) {
        true -> 270
        false -> 0
        null -> DEFAULT
    }

    /** 90/270 のときは縦横が入れ替わる。 */
    fun swapsAxes(rotation: Int): Boolean = normalize(rotation) % 180 != 0

    /** 表示枠の縦横比（幅 / 高さ）。映像 640×480・270° なら 480/640 = 0.75。 */
    fun displayRatio(width: Int, height: Int, rotation: Int): Float {
        if (width <= 0 || height <= 0) return 1f
        return if (swapsAxes(rotation)) height.toFloat() / width else width.toFloat() / height
    }

    /**
     * TextureView はバッファをビュー全体へ引き伸ばして描くため、回転の前に一度
     * 「回転後の枠」に合わせた縦横比へ戻す（回転後に枠と一致し、引き伸ばしが打ち消される）。
     * 0/180 は等倍。
     */
    fun preScale(viewWidth: Float, viewHeight: Float, rotation: Int): Pair<Float, Float> {
        if (viewWidth <= 0f || viewHeight <= 0f) return 1f to 1f
        return if (swapsAxes(rotation)) viewHeight / viewWidth to viewWidth / viewHeight else 1f to 1f
    }
}
