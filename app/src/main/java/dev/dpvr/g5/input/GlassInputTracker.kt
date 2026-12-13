package dev.dpvr.g5.input

/**
 * aa14 通知の差分から [InputEvent] を拾う純粋ロジック（Android 非依存、テスト可能）。
 *
 * - 0x23 `01` = グラス操作で録画開始（ボタン 2 秒長押し）
 * - 0x45 9B [撮影, 録音, 録画, 音量+, 音量-, 頷き, 首振り, 再生, 装着] の変化
 * - 0x69 3B [通知音, メディア, 通話] のメディア音量増減
 *
 * スワイプはファームが 0x45 byte3/4 と 0x69 の両方に出すため、同じ向きのスワイプは
 * [SWIPE_DEDUP_MS] 以内なら 1 回にまとめる。
 */
class GlassInputTracker(private val swipeDedupMs: Long = SWIPE_DEDUP_MS) {
    private var last45: ByteArray? = null
    private var lastMediaVolume: Int? = null
    private val lastSwipeAt = HashMap<InputEvent, Long>()

    /** 1 フレーム分を処理し、発生した入力を返す。差分の基準は最初のフレーム（何も出さない）。 */
    fun onFrame(cmd: Int, data: ByteArray, now: Long): List<InputEvent> = when (cmd) {
        0x23 -> if (data.isNotEmpty() && data[0].toInt() == 1) listOf(InputEvent.GLASS_VIDEO) else emptyList()
        0x45 -> edge45(data, now)
        0x69 -> volume69(data, now)
        else -> emptyList()
    }

    /** 接続断・サービス停止で差分の基準を捨てる。 */
    fun reset() {
        last45 = null
        lastMediaVolume = null
        lastSwipeAt.clear()
    }

    /** アプリ発の 0x70 抑止窓中に届いた 0x69 の値だけ基準に反映する（スワイプ誤発火防止）。 */
    fun syncVolumeBaseline(data: ByteArray) {
        if (data.size >= 2) lastMediaVolume = data[1].toInt() and 0xFF
    }

    private fun edge45(data: ByteArray, now: Long): List<InputEvent> {
        if (data.size < 5) return emptyList()
        val prev = last45
        last45 = data.copyOf()
        if (prev == null || prev.size < 5) return emptyList()
        val out = ArrayList<InputEvent>(4)
        if (rising(data, prev, 3)) swipe(InputEvent.SWIPE_FORWARD, now)?.let(out::add)
        if (rising(data, prev, 4)) swipe(InputEvent.SWIPE_BACK, now)?.let(out::add)
        if (data.size >= 7 && prev.size >= 7) {
            if (rising(data, prev, 5)) out += InputEvent.NOD
            if (rising(data, prev, 6)) out += InputEvent.SHAKE
        }
        if (data.size >= 9 && prev.size >= 9 && data[8] != prev[8]) {
            out += if (data[8].toInt() == 0) InputEvent.WEAR_OFF else InputEvent.WEAR_ON
        }
        return out
    }

    private fun volume69(data: ByteArray, now: Long): List<InputEvent> {
        if (data.size < 2) return emptyList()
        val media = data[1].toInt() and 0xFF
        val prev = lastMediaVolume
        lastMediaVolume = media
        if (prev == null || media == prev) return emptyList()
        val event = if (media > prev) InputEvent.SWIPE_FORWARD else InputEvent.SWIPE_BACK
        return listOfNotNull(swipe(event, now))
    }

    private fun rising(data: ByteArray, prev: ByteArray, i: Int): Boolean =
        data[i] == 1.toByte() && prev[i] != 1.toByte()

    /** 同じ向きのスワイプを [swipeDedupMs] 以内は 1 回にまとめる。 */
    private fun swipe(event: InputEvent, now: Long): InputEvent? {
        val last = lastSwipeAt[event]
        if (last != null && now - last < swipeDedupMs) return null
        lastSwipeAt[event] = now
        return event
    }

    companion object {
        /** 0x45 と 0x69 が同じスワイプで届く間隔（実機 100ms 未満）を吸収する。 */
        const val SWIPE_DEDUP_MS = 400L
    }
}
