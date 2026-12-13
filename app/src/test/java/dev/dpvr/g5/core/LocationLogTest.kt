package dev.dpvr.g5.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationLogTest {

    private fun rec(epochMs: Long, lat: Double = 35.6812, lon: Double = 139.7671) = LocationRecord(
        epochMs = epochMs,
        lat = lat,
        lon = lon,
        accuracyM = 12f,
    )

    // ---------------------------------------------------------- findNearestLocation

    @Test
    fun findNearest_emptyListReturnsNull() {
        assertNull(findNearestLocation(emptyList(), targetEpochMs = 1_000_000L))
    }

    @Test
    fun findNearest_picksClosestWithinTenMinutes() {
        val target = 1_000_000L
        val records = listOf(
            rec(target - 300_000L, lat = 35.0),
            rec(target + 45_000L, lat = 35.5),
            rec(target - 120_000L, lat = 35.2),
        )
        val picked = findNearestLocation(records, target)
        assertNotNull(picked)
        assertEquals(35.5, picked!!.lat, 1e-6)
    }

    @Test
    fun findNearest_respectsTenMinuteBoundary() {
        val target = 10_000_000L
        val tenMin = 10L * 60L * 1_000L

        assertNotNull(findNearestLocation(listOf(rec(target - tenMin)), target))
        assertNotNull(findNearestLocation(listOf(rec(target + tenMin)), target))
        assertNull(findNearestLocation(listOf(rec(target - tenMin - 1L)), target))
        assertNull(findNearestLocation(listOf(rec(target + tenMin + 1L)), target))
    }

    // -------------------------------------------------------- formatIso6709Location

    @Test
    fun formatIso6709_positiveAndNegativeSignedFourDecimals() {
        assertEquals("+35.6812+139.7671/", formatIso6709Location(35.6812, 139.7671))
        assertEquals("-33.8688-122.4194/", formatIso6709Location(-33.8688, -122.4194))
    }

    @Test
    fun formatIso6709_padsLeadingZerosAndNormalizesNegativeZero() {
        assertEquals("+05.1200-000.1276/", formatIso6709Location(5.12, -0.1276))
        assertEquals("+00.0000+000.0000/", formatIso6709Location(-0.0, -0.0))
        assertEquals("+35.6813+139.7671/", formatIso6709Location(35.68126, 139.76714))
    }

    @Test
    fun parseIso6709_extractsLatLon() {
        val parsed = parseIso6709Location("+35.6812+139.7671/")
        assertNotNull(parsed)
        assertEquals(35.6812, parsed!!.first, 1e-6)
        assertEquals(139.7671, parsed.second, 1e-6)

        val withAlt = parseIso6709Location("-33.8688-122.4194+010.5/")
        assertNotNull(withAlt)
        assertEquals(-33.8688, withAlt!!.first, 1e-6)
        assertEquals(-122.4194, withAlt.second, 1e-6)

        assertNull(parseIso6709Location(null))
        assertNull(parseIso6709Location(""))
        assertNull(parseIso6709Location("invalid"))
    }

    // ------------------------------------------------------- shouldThrottleLocation

    @Test
    fun shouldThrottle_firstCallNeverThrottled() {
        assertFalse(shouldThrottleLocation(lastRequestedAtMs = 0L, nowMs = 1_000L))
    }

    @Test
    fun shouldThrottle_coalescesWithinThirtySeconds() {
        val t0 = 100_000L
        assertTrue(shouldThrottleLocation(t0, t0))
        assertTrue(shouldThrottleLocation(t0, t0 + 15_000L))
        assertTrue(shouldThrottleLocation(t0, t0 + 29_999L))
        assertFalse(shouldThrottleLocation(t0, t0 + 30_000L))
        assertFalse(shouldThrottleLocation(t0, t0 + 60_000L))
    }

    @Test
    fun shouldThrottle_allowsWhenClockMovesBackwards() {
        assertFalse(shouldThrottleLocation(lastRequestedAtMs = 100_000L, nowMs = 90_000L))
    }
}
