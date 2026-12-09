package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.graphics.Color
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrainingSessionNotificationProgressStyleSpecTest {
    private val builder = TrainingSessionNotificationBuilder(context = mockk(relaxed = true))

    @Test
    fun `WorkoutSegments filters zero counts, computes points, and highlights active segment`() {
        val overtimeColor = Color.rgb(211, 47, 47)
        val spec =
            builder.computeProgressStyleSpec(
                progress =
                NotificationProgress.WorkoutSegments(
                    completedSets = 4,
                    exerciseSetCounts = listOf(4, 0, 3, 2)
                ),
                highlightActiveSegmentColor = overtimeColor
            )

        assertNotNull(spec)
        assertEquals(4, spec.progress)
        assertEquals(listOf(4, 3, 2), spec.segments.map { it.first })
        assertEquals(overtimeColor, spec.segments[1].second)
        assertEquals(listOf(4, 7), spec.points)
    }

    @Test
    fun `empty or zero-only WorkoutSegments returns null`() {
        assertNull(
            builder.computeProgressStyleSpec(
                progress =
                NotificationProgress.WorkoutSegments(
                    completedSets = 0,
                    exerciseSetCounts = listOf(0, -1)
                ),
                highlightActiveSegmentColor = null
            )
        )
    }

    @Test
    fun `RestCountdown and Completed compute expected single-segment specs`() {
        val restSpec =
            builder.computeProgressStyleSpec(
                progress =
                NotificationProgress.RestCountdown(
                    elapsedSeconds = 120,
                    totalSeconds = 90
                ),
                highlightActiveSegmentColor = null
            )
        assertNotNull(restSpec)
        assertEquals(90, restSpec.progress)
        assertEquals(listOf(90 to Color.rgb(38, 166, 154)), restSpec.segments)

        val completedSpec =
            builder.computeProgressStyleSpec(
                progress = NotificationProgress.Completed,
                highlightActiveSegmentColor = null
            )
        assertNotNull(completedSpec)
        assertEquals(1, completedSpec.progress)
        assertEquals(listOf(1 to Color.rgb(69, 220, 21)), completedSpec.segments)
    }
}
