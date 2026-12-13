package dev.dpvr.g5.core

import dev.dpvr.g5.g5

import android.content.Context
import android.os.SystemClock
import dev.dpvr.g5.input.InputEvents
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.proto.G5Commands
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
 * その変化を検知したら 0x70 で 0 を送り直し、操作ミスで戻されても消音を保つ。
 * 消音の対象はメディアと通知音の 2 つ。通知音はシャッター音・ビープの系統で、
 * 実機（2026-12-12）では通知音 0 でシャッター音が鳴らなくなる。通話は消さない（通話を聞けなくしない）。
 *
 * 自分で送った直後は [SUPPRESS_MS] のあいだ上書きしない。設定の保存は非同期なので、
 * 消音を外した直後に古い「消音中」を見て 0 を送り返す競合を防ぐ。
 */
object VolumeGuard {

    /** 上書きの最短間隔。0x69 の連続通知で送信を重ねない（電池・BLE を無駄に使わない）。 */
    internal const val ENFORCE_MIN_INTERVAL_MS = 3_000L

    /** 自分で送った直後に上書きを止める時間。 */
    internal const val SUPPRESS_MS = 5_000L

    /** 消音で 0 にする対象（通話は含めない）。 */
    internal val MUTED_TARGETS = listOf(VolumeTarget.MEDIA, VolumeTarget.NOTIFY)

    @Volatile private var suppressUntil = 0L

    /** 消音を上書きすべきか（純粋関数・単体テスト対象）。 */
    internal fun shouldEnforce(
        muted: Boolean,
        ready: Boolean,
        media: Int?,
        notification: Int?,
        sinceLastEnforceMs: Long,
        suppressed: Boolean = false,
    ): Boolean = muted && ready && !suppressed &&
        ((media != null && media != 0) || (notification != null && notification != 0)) &&
        sinceLastEnforceMs >= ENFORCE_MIN_INTERVAL_MS

    /** 利用者がスライダーを動かしたとき。消音中はグラスへ送らず記憶値だけ更新する。 */
    fun setMedia(value: Int, muted: Boolean = false) {
        if (muted) return
        if (g5.connection.value != ConnectionState.READY) return
        suppressUntil = SystemClock.elapsedRealtime() + SUPPRESS_MS
        InputEvents.noteAppCommand(G5Commands.VOLUME_SET)
        g5.commands.volume(VolumeTarget.MEDIA, value.coerceIn(0, VolumeTarget.MEDIA.max))
    }

    /** 消音の切り替え。オンならメディアと通知音を 0、オフなら覚えている値へ戻す。 */
    fun setMuted(muted: Boolean, rememberedMedia: Int, rememberedNotify: Int) {
        if (g5.connection.value != ConnectionState.READY) return
        suppressUntil = SystemClock.elapsedRealtime() + SUPPRESS_MS
        InputEvents.noteAppCommand(G5Commands.VOLUME_SET)
        if (muted) {
            MUTED_TARGETS.forEach { g5.commands.volume(it, 0) }
        } else {
            g5.commands.volume(VolumeTarget.MEDIA, rememberedMedia.coerceIn(0, VolumeTarget.MEDIA.max))
            g5.commands.volume(VolumeTarget.NOTIFY, rememberedNotify.coerceIn(0, VolumeTarget.NOTIFY.max))
        }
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
                val media = volume?.media
                val notify = volume?.notification
                if (shouldEnforce(s.glassVolumeMuted, ready, media, notify, now - lastEnforceAt, suppressed)) {
                    lastEnforceAt = now
                    G5Log.i("VOLUME mute enforce: media=$media notify=$notify -> 0")
                    InputEvents.noteAppCommand(G5Commands.VOLUME_SET)
                    MUTED_TARGETS.forEach { g5.commands.volume(it, 0) }
                }
            }
        }
    }

    /** 表示用: グラスが報告した音量と設定の消音を 1 つにまとめる（純粋関数）。 */
    internal fun displayVolume(volume: VolumeState?, muted: Boolean, rememberedMedia: Int): Int =
        if (muted) 0 else volume?.media ?: rememberedMedia
}
