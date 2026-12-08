package dev.dpvr.g5.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapDetectorTest {

    /** 時計とタイマーを手動で進める。scheduler のタスクは at <= target の順に発火する。 */
    private class Harness {
        var now = 0L
        val fired = mutableListOf<TapPattern>()
        private var seq = 0L
        private val pending = mutableListOf<Pair<Long, Long>>() // at to id
        private val cancelled = mutableSetOf<Long>()
        private val bodies = HashMap<Long, () -> Unit>()

        private val scheduler = Scheduler { delayMs, task ->
            val id = seq++
            pending.add((now + delayMs) to id)
            bodies[id] = task
            Cancellable { cancelled.add(id) }
        }

        val detector = TapDetector({ now }, scheduler, { fired.add(it) })

        fun tap(at: Long, holdMs: Long = 40L) {
            now = at
            detector.down()
            now = at + holdMs
            detector.up()
        }

        fun advance(ms: Long) {
            val target = now + ms
            while (true) {
                val next = pending.filter { it.second !in cancelled && it.first <= target }
                    .minByOrNull { it.first } ?: break
                pending.remove(next)
                now = next.first
                bodies.remove(next.second)?.invoke()
            }
            now = target
        }
    }

    @Test
    fun singleTapResolvesAfterWindow() {
        val h = Harness()
        h.tap(at = 0)
        h.advance(349)
        assertTrue(h.fired.isEmpty())
        h.advance(1)
        assertEquals(listOf(TapPattern.SINGLE), h.fired)
    }

    @Test
    fun twoTapsWithinWindowAreDouble() {
        val h = Harness()
        h.tap(at = 0)
        h.tap(at = 100)
        h.advance(350)
        assertEquals(listOf(TapPattern.DOUBLE), h.fired)
    }

    @Test
    fun threeTapsWithinWindowAreTriple() {
        val h = Harness()
        h.tap(at = 0)
        h.tap(at = 100)
        h.tap(at = 200)
        h.advance(350)
        assertEquals(listOf(TapPattern.TRIPLE), h.fired)
    }

    @Test
    fun fourTapsStillEmitSingleTriple() {
        val h = Harness()
        h.tap(at = 0)
        h.tap(at = 80)
        h.tap(at = 160)
        h.tap(at = 240)
        h.advance(350)
        assertEquals(listOf(TapPattern.TRIPLE), h.fired)
    }

    @Test
    fun holdOf600msIsLong() {
        val h = Harness()
        h.tap(at = 0, holdMs = 600)
        h.advance(1000)
        assertEquals(listOf(TapPattern.LONG), h.fired)
    }

    @Test
    fun gapOf349msIsWithinWindow() {
        val h = Harness()
        h.tap(at = 0)
        h.advance(349)
        h.tap(at = 349)
        h.advance(350)
        assertEquals(listOf(TapPattern.DOUBLE), h.fired)
    }

    @Test
    fun gapOf351msSplitsIntoSingles() {
        val h = Harness()
        h.tap(at = 0)
        h.advance(351)
        assertEquals("1 回目は窓 350ms で確定", listOf(TapPattern.SINGLE), h.fired)
        h.tap(at = 351)
        h.advance(350)
        assertEquals(listOf(TapPattern.SINGLE, TapPattern.SINGLE), h.fired)
    }


    @Test
    fun lostUpDoesNotTurnNextTapIntolong() {
        val h = Harness()
        h.now = 0
        h.detector.down() // UP が来ないまま放置
        h.advance(1000)
        h.now = 1000
        h.detector.down() // 古い押下は捨てて新しい押下として扱う
        h.now = 1040
        h.detector.up()
        h.advance(350)
        assertEquals("UP 欠落後の短押しを LONG にしない", listOf(TapPattern.SINGLE), h.fired)
    }
}