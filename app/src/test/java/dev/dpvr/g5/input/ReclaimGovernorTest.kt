package dev.dpvr.g5.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * タップ占有の再実行制限。自分の無音クリップは AudioManager から「再生中」に見えるため、
 * 自分の再生だけでは reclaim しないこと・間隔と回数の上限を守ることを確かめる。
 */
class ReclaimGovernorTest {

    @Test
    fun ownPlaybackAloneDoesNotTriggerReclaim() {
        val g = ReclaimGovernor()
        // 自分の無音クリップの開始/終了で届く再生構成変化は自分自身なので、確認も reclaim もしない
        g.noteSelfClip(now = 1_000, clipMs = 350)
        assertFalse(shouldCheckPlayback(now = 1_100, governor = g))
        assertFalse(shouldCheckPlayback(now = 3_349, governor = g))
        assertFalse(g.canReclaim(3_349))
        // 静穏期間が終われば他アプリの再生を確認してよい
        assertTrue(shouldCheckPlayback(now = 3_350, governor = g))
    }

    @Test
    fun selfClipAndTwoSecondsAfterAreQuiet() {
        val g = ReclaimGovernor()
        g.noteSelfClip(now = 1_000, clipMs = 350)
        // クリップ中と終了後 2 秒は自分の再生
        assertTrue(g.selfQuiet(1_200))
        assertTrue(g.selfQuiet(3_349))
        assertFalse(g.selfQuiet(3_350))
        assertFalse(g.canReclaim(3_349))
        assertTrue(g.canReclaim(3_350))
        assertFalse(shouldCheckPlayback(now = 3_349, governor = g))
    }

    @Test
    fun reclaimNeedsThirtySecondGap() {
        val g = ReclaimGovernor()
        assertTrue(g.canReclaim(0))
        g.noteReclaimed(10_000)
        assertFalse(g.canReclaim(39_999))
        assertTrue(g.canReclaim(40_000))
    }

    @Test
    fun atMostThreeReclaimsPerSession() {
        val g = ReclaimGovernor()
        var now = 0L
        repeat(3) {
            assertTrue(g.canReclaim(now))
            g.noteReclaimed(now)
            now += 30_000
        }
        assertFalse("4 回目はしない", g.canReclaim(now))
    }

    @Test
    fun resetRestoresBudget() {
        val g = ReclaimGovernor()
        g.noteReclaimed(0)
        g.noteSelfClip(0, 350)
        g.reset()
        assertFalse(g.selfQuiet(100))
        assertTrue(g.canReclaim(100))
    }
}
