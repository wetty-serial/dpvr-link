package dev.dpvr.g5.core

import io.github.wettyserial.g5.state.VolumeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 消音の上書き判定と表示値（実機なしで決まる部分）。 */
class VolumeGuardTest {

    @Test
    fun enforcesOnlyWhenGlassesRaisedTheVolumeWhileMuted() {
        // 消音中にグラスのスワイプでメディア音量が入ったら上書きする
        assertTrue(VolumeGuard.shouldEnforce(true, true, media = 5, notification = 0, sinceLastEnforceMs = 10_000))
        // 通知音（シャッター音の系統）が入っても上書きする
        assertTrue(VolumeGuard.shouldEnforce(true, true, media = 0, notification = 3, sinceLastEnforceMs = 10_000))
        // 既に両方 0 なら送らない
        assertFalse(VolumeGuard.shouldEnforce(true, true, media = 0, notification = 0, sinceLastEnforceMs = 10_000))
        // 未接続・未取得では送らない
        assertFalse(VolumeGuard.shouldEnforce(true, false, media = 5, notification = 0, sinceLastEnforceMs = 10_000))
        assertFalse(VolumeGuard.shouldEnforce(true, true, media = null, notification = null, sinceLastEnforceMs = 10_000))
        // 消音していなければ触らない
        assertFalse(VolumeGuard.shouldEnforce(false, true, media = 5, notification = 3, sinceLastEnforceMs = 10_000))
    }

    @Test
    fun enforcementIsThrottled() {
        assertFalse(
            VolumeGuard.shouldEnforce(
                muted = true,
                ready = true,
                media = 5,
                notification = 0,
                sinceLastEnforceMs = VolumeGuard.ENFORCE_MIN_INTERVAL_MS - 1,
            ),
        )
        assertTrue(
            VolumeGuard.shouldEnforce(
                muted = true,
                ready = true,
                media = 5,
                notification = 0,
                sinceLastEnforceMs = VolumeGuard.ENFORCE_MIN_INTERVAL_MS,
            ),
        )
    }

    @Test
    fun ownSendIsNotOverwritten() {
        // 消音を外して自分で送った直後は、古い「消音中」で 0 に戻さない
        assertFalse(
            VolumeGuard.shouldEnforce(
                muted = true,
                ready = true,
                media = 8,
                notification = 0,
                sinceLastEnforceMs = 60_000,
                suppressed = true,
            ),
        )
    }

    @Test
    fun displayFollowsMuteOrGlassesValue() {
        assertEquals(0, VolumeGuard.displayVolume(VolumeState(10, 7, 15), muted = true, rememberedMedia = 7))
        assertEquals(7, VolumeGuard.displayVolume(VolumeState(10, 7, 15), muted = false, rememberedMedia = 3))
        // グラスからまだ届いていなければ設定値を出す
        assertEquals(3, VolumeGuard.displayVolume(null, muted = false, rememberedMedia = 3))
    }
}
