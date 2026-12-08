package dev.dpvr.g5.input

/**
 * 正規化した入力。`id` は設定の保存キー・割当表のキーに使う安定文字列で、enum 名と一致させる。
 * メディアボタンは [TapDetector] の判定結果ごとに 1 つ（1/2/3 回・長押し）。
 */
enum class InputEvent(val id: String) {
    MEDIA_PLAY_PAUSE_SINGLE("MEDIA_PLAY_PAUSE_SINGLE"),
    MEDIA_PLAY_PAUSE_DOUBLE("MEDIA_PLAY_PAUSE_DOUBLE"),
    MEDIA_PLAY_PAUSE_TRIPLE("MEDIA_PLAY_PAUSE_TRIPLE"),
    MEDIA_PLAY_PAUSE_LONG("MEDIA_PLAY_PAUSE_LONG"),

    MEDIA_NEXT_SINGLE("MEDIA_NEXT_SINGLE"),
    MEDIA_NEXT_DOUBLE("MEDIA_NEXT_DOUBLE"),
    MEDIA_NEXT_TRIPLE("MEDIA_NEXT_TRIPLE"),
    MEDIA_NEXT_LONG("MEDIA_NEXT_LONG"),

    MEDIA_PREVIOUS_SINGLE("MEDIA_PREVIOUS_SINGLE"),
    MEDIA_PREVIOUS_DOUBLE("MEDIA_PREVIOUS_DOUBLE"),
    MEDIA_PREVIOUS_TRIPLE("MEDIA_PREVIOUS_TRIPLE"),
    MEDIA_PREVIOUS_LONG("MEDIA_PREVIOUS_LONG"),

    HEADSETHOOK_SINGLE("HEADSETHOOK_SINGLE"),
    HEADSETHOOK_DOUBLE("HEADSETHOOK_DOUBLE"),
    HEADSETHOOK_TRIPLE("HEADSETHOOK_TRIPLE"),
    HEADSETHOOK_LONG("HEADSETHOOK_LONG"),

    /** グラス本体の操作で撮影した（aa14 0x22 通知） */
    GLASS_PHOTO("GLASS_PHOTO"),
    /** グラス本体の操作で録音を切り替えた（aa14 0x34 通知） */
    GLASS_AUDIO_REC("GLASS_AUDIO_REC"),
    /** グラス本体の操作で録画を開始した（aa14 0x23 通知 01。ボタン 2 秒長押し） */
    GLASS_VIDEO("GLASS_VIDEO"),
    /** タッチの前スワイプ＝音量+（0x45 byte[3] または 0x69 メディア音量の増加） */
    SWIPE_FORWARD("SWIPE_FORWARD"),
    /** タッチの後スワイプ＝音量-（0x45 byte[4] または 0x69 メディア音量の減少） */
    SWIPE_BACK("SWIPE_BACK"),
    /** 装着（0x45 byte[8] の 00→01） */
    WEAR_ON("WEAR_ON"),
    /** 取り外し（0x45 byte[8] の 01→00） */
    WEAR_OFF("WEAR_OFF"),
    /** 頷き（0x45 の byte[5] 立ち上がり）未観測 */
    NOD("NOD"),
    /** 首振り（0x45 の byte[6] 立ち上がり） */
    SHAKE("SHAKE"),
    /** グラス固定ウェイクワード（0x97 音声送信開始 / その直後の 0x46） */
    WAKE_WORD("WAKE_WORD"),
    ;

    /** MediaSession のメディアボタン由来か（割当が 1 件でもあれば MediaSession を有効にする判定に使う） */
    val isMediaButton: Boolean get() = id.startsWith("MEDIA_") || id.startsWith("HEADSETHOOK_")

    companion object {
        private val byId: Map<String, InputEvent> = entries.associateBy { it.id }

        fun of(id: String): InputEvent? = byId[id]

        /** メディアボタン系の全イベント（TapDetector の 4 ボタン × 4 判定） */
        val mediaButtons: List<InputEvent> = entries.filter { it.isMediaButton }
    }
}

/** メディアボタンの種類。正規化イベントの id 接頭辞になる。 */
enum class MediaButton(val prefix: String) {
    PLAY_PAUSE("MEDIA_PLAY_PAUSE"),
    NEXT("MEDIA_NEXT"),
    PREVIOUS("MEDIA_PREVIOUS"),
    HEADSETHOOK("HEADSETHOOK"),
    ;

    fun event(pattern: TapPattern): InputEvent? = InputEvent.of("${prefix}_${pattern.name}")
}
