package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RestTimerAlarmSchedulerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarmManager: AlarmManager = mockk(relaxed = true)
    private val scheduler = RestTimerAlarmScheduler(context, alarmManager)

    @Test
    fun `schedules exact ELAPSED_REALTIME_WAKEUP alarm when exact alarms allowed`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val piSlot = slot<PendingIntent>()

        scheduler.scheduleRestFinished(triggerAtElapsedMillis = 45_000L, nextExerciseName = "Squat")

        verify(exactly = 1) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                45_000L,
                capture(piSlot)
            )
        }
        assertNotNull(piSlot.captured)
    }

    @Test
    fun `falls back to setAndAllowWhileIdle when exact alarms denied`() {
        every { alarmManager.canScheduleExactAlarms() } returns false

        scheduler.scheduleRestFinished(
            triggerAtElapsedMillis = 90_000L,
            nextExerciseName = "Deadlift"
        )

        verify(exactly = 1) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                90_000L,
                any()
            )
        }
    }

    @Test
    fun `cancel is no-op when no alarm PendingIntent exists and cancels when present`() {
        scheduler.cancel()
        verify(exactly = 0) { alarmManager.cancel(any<PendingIntent>()) }

        every { alarmManager.canScheduleExactAlarms() } returns true
        scheduler.scheduleRestFinished(triggerAtElapsedMillis = 30_000L, nextExerciseName = "Row")

        scheduler.cancel()
        verify(exactly = 1) { alarmManager.cancel(any<PendingIntent>()) }
        val existing =
            PendingIntent.getBroadcast(
                context,
                10,
                Intent(context, RestTimerAlarmReceiver::class.java).apply {
                    action = RestTimerAlarmScheduler.ACTION_REST_FINISHED
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            )
        assertNull(existing)
    }
}
