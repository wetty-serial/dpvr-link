// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

/** Wi-Fi 転送・ライブ接続の失敗理由。表示文言は利用側アプリが決める。 */
sealed interface G5WifiError {
    /** Wi-Fi Direct / AP への接続に失敗した。 */
    data object Connect : G5WifiError
    /** NEARBY_WIFI_DEVICES などの権限が無い。 */
    data object Permission : G5WifiError
    /** グラスから接続先名（0x25）が届かなかった。 */
    data object Ssid : G5WifiError
    /** グラスが 0x39 / 0x67 を拒否した（`00`）。[lowBattery] は残量 20% 以下。 */
    data class Refused(val batteryPercent: Int?, val lowBattery: Boolean) : G5WifiError
    /** P2P 探索でグラスが見つからなかった。 */
    data object Discover : G5WifiError
    /** P2P でこちらがグループオーナーになった（グラスの HTTP に届かない）。 */
    data object GroupOwner : G5WifiError
    /** 転送中に切れた。 */
    data object Transfer : G5WifiError
    /** ファイル一覧を取れなかった。 */
    data object List : G5WifiError
    /** 再試行しても取得できなかった。 */
    data object Download : G5WifiError
    /** グラス側の削除に失敗した。 */
    data object Delete : G5WifiError
    /** T 系 AP への接続に失敗した、または切れた。 */
    data object Ap : G5WifiError
}
