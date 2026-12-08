// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

/**
 * **禁止コマンド（送信不可）。** 仕様を伝えるために番号・意味・禁止理由だけを定義する。
 * この SDK にはこれらを送る関数が無く、内部の送信口も実行時に拒否する（ログ `BLOCKED cmd=0x..`）。
 * グラスを工場出荷状態に戻す・ファームを書き換える・公式アプリの設定と食い違わせる恐れがある。
 * 出典はベンダーのプロトコル仕様書（docs/SPEC.md §5）。いずれも実機では送っていない。
 */
enum class G5ForbiddenCommand(val cmd: Int, val meaning: String, val reason: String) {
    SETTING_LED(0x01, "設定変更（LED など）", "グラスの設定を書き換え、公式アプリの表示と食い違う"),
    SETTING_WEAR_DETECT(0x04, "設定変更（装着検知）", "装着検知を切ると自動同期・入力判定が狂う"),
    FACTORY_RESET(0x14, "工場出荷", "ボンド・設定・内部ファイルが消える"),
    SETTING_PORTRAIT(0x61, "設定変更（縦撮り）", "撮影向きが変わり、公式アプリの設定と食い違う"),
    SETTING_62(0x62, "設定変更", "効果が実機で未確認"),
    OTA_WIFI(0x63, "Wi-Fi OTA 開始", "ファーム書き換え。失敗すると起動しなくなる恐れ"),
    OTA_ISP_VERSION(0x65, "ISP 版数の書き込み", "OTA の一部。版数が実体と食い違う"),
    SETTING_70(0x70, "設定変更", "効果が実機で未確認"),
    SETTING_VOICE_COMMAND(0x72, "音声コマンドの有効/無効", "本体の音声操作・AI 呼び出しが止まる"),
    ;

    companion object {
        private val CMDS = entries.map { it.cmd }.toSet()

        /** この CMD 番号が禁止コマンドか。 */
        fun isForbidden(cmd: Int): Boolean = cmd in CMDS

        /** 送信フレーム（AB 55 LEN LEN CMD …）の CMD が禁止コマンドか。 */
        internal fun isForbiddenFrame(frame: ByteArray): Boolean =
            frame.size > 4 && isForbidden(frame[4].toInt() and 0xFF)
    }
}
