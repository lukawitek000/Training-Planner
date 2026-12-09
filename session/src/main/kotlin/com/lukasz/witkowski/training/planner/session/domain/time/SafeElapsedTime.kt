package com.lukasz.witkowski.training.planner.session.domain.time

import kotlin.math.abs

internal const val REBOOT_DRIFT_TOLERANCE_MS = 60_000L

internal fun computeSafeElapsedMillis(
    startElapsedMillis: Long?,
    startWallClockMillis: Long?,
    nowElapsedMillis: Long,
    nowWallClockMillis: Long
): Long {
    val wallClockDelta =
        startWallClockMillis?.let { (nowWallClockMillis - it).coerceAtLeast(0L) }
    val elapsedDelta =
        startElapsedMillis?.takeIf { nowElapsedMillis >= it }?.let { nowElapsedMillis - it }
    return when {
        elapsedDelta != null && wallClockDelta != null ->
            if (abs(elapsedDelta - wallClockDelta) <= REBOOT_DRIFT_TOLERANCE_MS) {
                elapsedDelta
            } else {
                wallClockDelta
            }
        elapsedDelta != null -> elapsedDelta
        wallClockDelta != null -> wallClockDelta
        else -> 0L
    }
}
