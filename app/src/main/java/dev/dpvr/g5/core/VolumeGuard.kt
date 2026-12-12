package dev.dpvr.g5.core

import dev.dpvr.g5.g5

import android.content.Context
import android.os.SystemClock
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.proto.VolumeTarget
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.VolumeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * グラス本体の音量の送信口と、消音の上書き。
 *
 * グラスのスワイプでも音量は変わる（0x69 が自発通知で届く）。消音チェックが入っている間は、
 * その変化を検知したら 0x70 でメディア音量 0 を送り直し、操作ミスで戻されても消音を保つ。
 *
 * 自分で送った直後は [SUPPRESS_MS] のあいだ上書きしない。設定の保存は非同期なので、
 * 消音を外した直後に古い「消音中」を見て 0 を送り返す競合を防ぐ。
 */
object VolumeGuard {

    /** 上書きの最短間隔。0x69 の連続通知で送信を重ねない（電池・BLE を無駄に使わない）。 */
    internal const val ENFORCE_MIN_INTERVAL_MS = 3_000L

    /** 自分で送った直後に上書きを止める時間。 */
    internal const val SUPPRESS_MS = 5_000L

    @Volatile private var suppressUntil = 0L

    /** 消音を上書きすべきか（純粋関数・単体テスト対象）。 */
    internal fun shouldEnforce(
        muted: Boolean,
        ready: Boolean,
        media: Int?,
        sinceLastEnforceMs: Long,
        suppressed: Boolean = false,
    ): Boolean = muted && ready && !suppressed && media != null && media != 0 &&
        sinceLastEnforceMs >= ENFORCE_MIN_INTERVAL_MS

    /** 利用者がスライダーを動かしたとき。消音中でも値を反映する（チェックを外したときに戻す値）。 */
    fun setMedia(value: Int) {
        if (g5.connection.value != ConnectionState.READY) return
        suppressUntil = SystemClock.elapsedRealtime() + SUPPRESS_MS
        g5.commands.volume(VolumeTarget.MEDIA, value.coerceIn(0, VolumeTarget.MEDIA.max))
    }

    /** 消音の切り替え。オンなら即 0、オフなら記憶している音量へ戻す。 */
    fun setMuted(muted: Boolean, rememberedMedia: Int) {
        setMedia(if (muted) 0 else rememberedMedia)
    }

    /** 常駐サービスから呼ぶ。消音中はグラス側の音量変化を打ち消し続ける。 */
    fun start(ctx: Context, scope: CoroutineScope) {
        val settings = SettingsRepository.get(ctx)
        scope.launch {
            var lastEnforceAt = 0L
            combine(g5.volume, settings.settings, g5.connection) { volume, s, c ->
                Triple(volume, s, c == ConnectionState.READY)
            }.collect { (volume, s, ready) ->
                val now = SystemClock.elapsedRealtime()
                val suppressed = now < suppressUntil
                if (shouldEnforce(s.glassVolumeMuted, ready, volume?.media, now - lastEnforceAt, suppressed)) {
                    lastEnforceAt = now
                    G5Log.i("VOLUME mute enforce: media=${volume?.media} -> 0")
                    g5.commands.volume(VolumeTarget.MEDIA, 0)
                }
            }
        }
    }

    /** 表示用: グラスが報告した音量と設定の消音を 1 つにまとめる（純粋関数）。 */
    internal fun displayVolume(volume: VolumeState?, muted: Boolean, rememberedMedia: Int): Int =
        if (muted) 0 else volume?.media ?: rememberedMedia
}
