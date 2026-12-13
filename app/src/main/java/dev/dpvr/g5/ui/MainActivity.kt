package dev.dpvr.g5.ui

import dev.dpvr.g5.service.AppShutdown

import dev.dpvr.g5.g5

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import dev.dpvr.g5.R
import dev.dpvr.g5.core.CaptureController
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.DeviceSeries
import dev.dpvr.g5.ui.home.BLE_PERMISSIONS
import dev.dpvr.g5.ui.home.missingPermissions
import dev.dpvr.g5.ui.theme.DpvrLinkTheme
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 起動時は権限を一括要求せず、関連付け済みかつ BLE 権限があるときだけ常駐を開始する（§1.2-7 / U6-①）。
 * 権限要求と関連付けはホームのセットアップカードから行う。
 * 静的ショートカットの Intent action（[AppShortcut]）はここで分岐する。action は 1 回だけ消費するので
 * 画面回転で撮影が再実行されることはない。
 */
class MainActivity : ComponentActivity() {
    // onNewIntent の更新を Compose へ伝えるため State にする
    private var shortcut by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppShutdown.resume(this)
        enableEdgeToEdge()
        // 回転・再生成では action を再実行しない（初回生成のときだけ受け取り、その場で消費する）
        if (savedInstanceState == null) {
            shortcut = consumeShortcut(intent)
            if (shortcut == AppShortcut.PHOTO) captureFromShortcut()
        }
        setContent {
            DpvrLinkTheme {
                // AI ショートカットは AppScaffold が AI タブへ遷移して消費する
                AppScaffold(
                    pendingAction = shortcut,
                    onConsumePendingAction = { shortcut = null },
                )
            }
        }
        startServiceIfConfigured()
        // 前回の Wi-Fi セッションが 0x44 を送れずに落ちていないか（グラスの発熱・電池減対策）
        G5WifiClient.attach(this)
    }

    /** 通知・ショートカットから同じタスクに再度届いたとき（launchMode=singleTop 前提）。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val action = consumeShortcut(intent) ?: return
        shortcut = action
        if (action == AppShortcut.PHOTO) captureFromShortcut()
    }

    /** action を取り出してから消す（再生成時に同じ action を拾わない）。 */
    private fun consumeShortcut(intent: Intent?): String? {
        val action = intent?.action?.takeIf { it == AppShortcut.PHOTO || it == AppShortcut.AI }
        intent?.action = null
        return action
    }

    /** 関連付け済みかつ BLE 権限ありのときだけ常駐サービスを起こす。 */
    private fun startServiceIfConfigured() {
        val association = g5.pairing.association() ?: return
        if (missingPermissions(BLE_PERMISSIONS).isNotEmpty()) return
        g5.pairing.onAssociated()
    }

    /**
     * ショートカット「撮影」: 接続済み（または数秒以内に接続）かつ能力判定済みなら撮影し、
     * 結果をホームの Snackbar で知らせる。能力判定前に撮るとグラス側で黙って捨てられる。
     */
    private fun captureFromShortcut() {
        lifecycleScope.launch {
            val ready = withTimeoutOrNull(CONNECT_WAIT_MS) {
                g5.connection.first { it == ConnectionState.READY }
            } == ConnectionState.READY
            if (!ready) {
                ShortcutNotice.post(R.string.status_disconnected)
                return@launch
            }
            val known = withTimeoutOrNull(CAPABILITY_WAIT_MS) {
                g5.capabilities.first { it.series != DeviceSeries.UNKNOWN }
            }?.hasCamera == true
            if (!known) {
                ShortcutNotice.post(R.string.common_preparing)
                return@launch
            }
            CaptureController.takePhoto()
            ShortcutNotice.post(R.string.home_capture_sent)
        }
    }

    private companion object {
        /** ショートカット起動時に接続確立を待つ上限。 */
        const val CONNECT_WAIT_MS = 4_000L
        /** 能力（0x48 のプローブ）確定を待つ上限。 */
        const val CAPABILITY_WAIT_MS = 3_000L
    }
}

/**
 * ショートカット起動の結果を共通 Snackbar に 1 回だけ渡す。AppScaffold が購読するので、
 * どのタブにいても（=ホームが未表示でも）取りこぼさない。
 * スナックバーは画面側からしか出せないため、Activity からはここに積む。
 */
object ShortcutNotice {
    private val _message = MutableStateFlow<Int?>(null)
    val message: StateFlow<Int?> = _message.asStateFlow()

    fun post(@StringRes message: Int) {
        _message.value = message
    }

    fun consume() {
        _message.value = null
    }
}
