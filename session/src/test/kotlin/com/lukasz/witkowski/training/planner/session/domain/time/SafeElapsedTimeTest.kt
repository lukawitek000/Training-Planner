package com.lukasz.witkowski.training.planner.session.domain.time

import kotlin.test.Test
import kotlin.test.assertEquals

class SafeElapsedTimeTest {
    @Test
    fun `uses monotonic elapsed when within drift tolerance`() {
        val result =
            computeSafeElapsedMillis(
                startElapsedMillis = 10_000L,
                startWallClockMillis = 1_000_000L,
                nowElapsedMillis = 70_000L,
                nowWallClockMillis = 1_000_000L + REBOOT_DRIFT_TOLERANCE_MS
            )
        assertEquals(60_000L, result)
    }

    @Test
    fun `falls back to wall clock when drift exceeds tolerance`() {
        val result =
            computeSafeElapsedMillis(
                startElapsedMillis = 10_000L,
                startWallClockMillis = 1_000_000L,
                nowElapsedMillis = 15_000L,
                nowWallClockMillis = 1_000_000L + 5_000L + REBOOT_DRIFT_TOLERANCE_MS + 1_000L
            )
        assertEquals(5_000L + REBOOT_DRIFT_TOLERANCE_MS + 1_000L, result)
    }

    @Test
    fun `handles null anchors and negative wall clock delta safely`() {
        assertEquals(
            0L,
            computeSafeElapsedMillis(
                startElapsedMillis = null,
                startWallClockMillis = null,
                nowElapsedMillis = 50_000L,
                nowWallClockMillis = 2_000_000L
            )
        )
        assertEquals(
            0L,
            computeSafeElapsedMillis(
                startElapsedMillis = null,
                startWallClockMillis = 2_000_000L,
                nowElapsedMillis = 50_000L,
                nowWallClockMillis = 1_500_000L
            )
        )
        assertEquals(
            25_000L,
            computeSafeElapsedMillis(
                startElapsedMillis = 5_000L,
                startWallClockMillis = null,
                nowElapsedMillis = 30_000L,
                nowWallClockMillis = 2_000_000L
            )
        )
    }
}
