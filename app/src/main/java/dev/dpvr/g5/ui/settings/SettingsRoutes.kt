package dev.dpvr.g5.ui.settings

import androidx.annotation.StringRes
import dev.dpvr.g5.R

/** 設定の画面ルート。AppScaffold の NavHost に登録し、TopAppBar の戻る矢印もこれで判定する。 */
object SettingsRoutes {
    const val ROOT = "settings"
    const val DEVICE = "settings/device"
    const val SYNC = "settings/sync"
    const val CAPTURE = "settings/capture"
    const val ACTIONS = "settings/actions"
    const val INPUT_TEST = "settings/actions/test"
    const val DETAIL = "settings/detail"
    const val STREAMS = "settings/streams"
    const val AI = "settings/ai"
    const val INFO = "settings/info"
    const val MCP = "settings/mcp"
    const val DIAGNOSTIC = "settings/diagnostic"

    fun isSettings(route: String?): Boolean = route == ROOT || route?.startsWith("$ROOT/") == true

    @StringRes
    fun title(route: String?): Int = when (route) {
        DEVICE -> R.string.settings_section_device
        SYNC -> R.string.settings_section_sync_save
        CAPTURE -> R.string.settings_section_capture
        ACTIONS -> R.string.settings_section_actions
        INPUT_TEST -> R.string.settings_input_test
        DETAIL -> R.string.settings_section_detail
        STREAMS -> R.string.settings_section_streams
        AI -> R.string.settings_section_ai
        INFO -> R.string.settings_section_info
        MCP -> R.string.settings_section_mcp
        DIAGNOSTIC -> R.string.settings_section_diagnostic
        else -> R.string.settings_title
    }
}
