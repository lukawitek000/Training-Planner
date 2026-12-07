package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

class RestTimerAlarmScheduler(
    private val context: Context,
    private val alarmManager: AlarmManager
) {
    fun scheduleRestFinished(triggerAtElapsedMillis: Long, nextExerciseName: String) {
        val pendingIntent = createPendingIntent(nextExerciseName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !alarmManager.canScheduleExactAlarms()
        ) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtElapsedMillis,
                pendingIntent
            )
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtElapsedMillis,
                pendingIntent
            )
        }
    }

    fun cancel() {
        val intent =
            Intent(context, RestTimerAlarmReceiver::class.java).apply {
                action = ACTION_REST_FINISHED
            }
        val existing =
            PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    private fun createPendingIntent(nextExerciseName: String?): PendingIntent {
        val intent =
            Intent(context, RestTimerAlarmReceiver::class.java).apply {
                action = ACTION_REST_FINISHED
                if (nextExerciseName != null) {
                    putExtra(EXTRA_NEXT_EXERCISE_NAME, nextExerciseName)
                }
            }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        const val ACTION_REST_FINISHED =
            "com.lukasz.witkowski.training.planner.session.action.REST_FINISHED"
        const val EXTRA_NEXT_EXERCISE_NAME = "extra_next_exercise_name"
        private const val REQUEST_CODE = 10
    }
}
