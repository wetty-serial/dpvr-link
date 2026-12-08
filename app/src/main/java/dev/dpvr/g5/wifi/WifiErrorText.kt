package dev.dpvr.g5.wifi

import android.content.Context
import dev.dpvr.g5.R
import io.github.wettyserial.g5.wifi.G5WifiError

/** SDK の Wi-Fi 失敗理由を画面・通知の文言にする。 */
fun G5WifiError.text(ctx: Context): String = when (this) {
    G5WifiError.Connect -> ctx.getString(R.string.wifi_error_connect)
    G5WifiError.Permission -> ctx.getString(R.string.wifi_error_permission)
    G5WifiError.Ssid -> ctx.getString(R.string.wifi_error_ssid)
    G5WifiError.Discover -> ctx.getString(R.string.wifi_error_discover)
    G5WifiError.GroupOwner -> ctx.getString(R.string.wifi_error_go)
    G5WifiError.Transfer -> ctx.getString(R.string.wifi_error_transfer)
    G5WifiError.List -> ctx.getString(R.string.wifi_error_list)
    G5WifiError.Download -> ctx.getString(R.string.wifi_error_download)
    G5WifiError.Delete -> ctx.getString(R.string.wifi_error_delete)
    G5WifiError.Ap -> ctx.getString(R.string.wifi_error_ap)
    is G5WifiError.Refused -> when {
        batteryPercent == null -> ctx.getString(R.string.wifi_error_refused)
        lowBattery -> ctx.getString(R.string.wifi_error_refused_battery, batteryPercent)
        else -> ctx.getString(R.string.wifi_error_refused_level, batteryPercent)
    }
}
