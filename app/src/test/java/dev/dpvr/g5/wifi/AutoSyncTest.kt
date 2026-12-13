package dev.dpvr.g5.wifi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AutoSync] の一覧取得判定（24 時間経過で同件数でも再取得）。 */
class AutoSyncTest {

    private val baseMs = 1_700_000_000_000L
    private val dayMs = AutoSync.FORCE_FETCH_AFTER_MS

    @Test
    fun sameCountWithin24hSkips() {
        assertFalse(
            shouldFetchAutoSync(
                remoteCount = 5,
                syncedCount = 5,
                kindsKey = "PHOTO,AUDIO",
                syncedKinds = "PHOTO,AUDIO",
                nowMs = baseMs + dayMs - 1L,
                syncedAtMs = baseMs,
            ),
        )
        // remote == 0 は 24 時間以上たっていても従来どおり飛ばす
        assertFalse(
            shouldFetchAutoSync(
                remoteCount = 0,
                syncedCount = 0,
                kindsKey = "PHOTO,AUDIO",
                syncedKinds = "PHOTO,AUDIO",
                nowMs = baseMs + dayMs,
                syncedAtMs = baseMs,
            ),
        )
    }

    @Test
    fun sameCountAfter24hFetches() {
        assertTrue(
            shouldFetchAutoSync(
                remoteCount = 5,
                syncedCount = 5,
                kindsKey = "PHOTO,AUDIO",
                syncedKinds = "PHOTO,AUDIO",
                nowMs = baseMs + dayMs,
                syncedAtMs = baseMs,
            ),
        )
    }

    @Test
    fun differentCountFetches() {
        assertTrue(
            shouldFetchAutoSync(
                remoteCount = 6,
                syncedCount = 5,
                kindsKey = "PHOTO,AUDIO",
                syncedKinds = "PHOTO,AUDIO",
                nowMs = baseMs + 60_000L,
                syncedAtMs = baseMs,
            ),
        )
    }
}
