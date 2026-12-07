package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.queue.ExerciseQueueProgress
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import com.lukasz.witkowski.training.planner.shared.utils.WeightUnit
import kotlin.math.abs
import kotlin.time.Duration

class TrainingNotificationUiStateMapper(
    private val timeProvider: TimeProvider = SystemTimeProvider()
) {
    private var latchedRunningEndEpochMillis: Long? = null
    private var latchedOverflowStartEpochMillis: Long? = null

    fun map(
        state: TrainingSessionState,
        weightUnit: WeightUnit = WeightUnit.KG
    ): TrainingNotificationUiState = when (state) {
        is TrainingSessionState.IdleState -> {
            clearTimerLatches()
            TrainingNotificationUiState.Idle
        }
        is TrainingSessionState.ExerciseState -> {
            val config = state.sessionExercise.currentConfig
            TrainingNotificationUiState.ActiveExercise(
                exerciseName = state.sessionExercise.snapshot.name,
                currentSet = state.progress.currentExerciseSet,
                totalSets = state.progress.currentExerciseTotalSets,
                reps = config.reps,
                weight = config.weight?.takeIf { it.isPositive },
                weightUnit = weightUnit,
                holdSeconds = config.holdTime?.takeIf { it > Duration.ZERO }?.inWholeSeconds,
                timer = mapTimer(state.timerState),
                progress = mapWorkoutProgress(state.progress)
            )
        }
        is TrainingSessionState.RestTimeState ->
            TrainingNotificationUiState.Rest(
                nextExerciseName = state.nextExercise.snapshot.name,
                nextSet = state.nextSetQueueProgress?.currentExerciseSet,
                nextTotalSets = state.nextSetQueueProgress?.currentExerciseTotalSets,
                timer = mapTimer(state.timerState),
                progress = mapRestProgress(state.totalRestTime, state.timerState)
            )
        is TrainingSessionState.SummaryState -> {
            clearTimerLatches()
            TrainingNotificationUiState.Summary(
                progress = NotificationProgress.Completed
            )
        }
    }

    private fun mapRestProgress(
        totalRestTime: Duration,
        timerState: TimerState
    ): NotificationProgress.RestCountdown? {
        if (totalRestTime <= Duration.ZERO) return null
        val totalSeconds = totalRestTime.inWholeSeconds.toInt().coerceAtLeast(1)
        val elapsedSeconds =
            when (timerState) {
                is TimerState.Running -> {
                    val remainingMillis = timerState.remaining.inWholeMilliseconds.coerceAtLeast(0L)
                    val remainingSeconds = ((remainingMillis + 999L) / 1000L).toInt()
                    (totalSeconds - remainingSeconds).coerceIn(0, totalSeconds)
                }
                is TimerState.OverflowRunning,
                is TimerState.Finished -> totalSeconds
                is TimerState.Ready,
                is TimerState.NotSet -> 0
            }
        return NotificationProgress.RestCountdown(
            elapsedSeconds = elapsedSeconds,
            totalSeconds = totalSeconds
        )
    }

    private fun mapWorkoutProgress(
        progress: ExerciseQueueProgress
    ): NotificationProgress.WorkoutSegments {
        val validCounts = progress.exerciseSetCounts.filter { it > 0 }
        if (validCounts.isNotEmpty()) {
            val totalSets = validCounts.sum()
            val completedSets = (totalSets - progress.remainingSetsInWorkout - 1).coerceIn(
                0,
                totalSets
            )
            return NotificationProgress.WorkoutSegments(
                completedSets = completedSets,
                exerciseSetCounts = validCounts
            )
        }
        if (progress.totalExercises <= 0) {
            return NotificationProgress.WorkoutSegments(
                completedSets = 0,
                exerciseSetCounts = emptyList()
            )
        }
        val completed =
            (progress.totalExercises - progress.remainingExercises)
                .coerceIn(0, progress.totalExercises)
        return NotificationProgress.WorkoutSegments(
            completedSets = completed,
            exerciseSetCounts = List(progress.totalExercises) { 1 }
        )
    }

    private fun mapTimer(timerState: TimerState): NotificationTimer = when (timerState) {
        is TimerState.NotSet -> {
            clearTimerLatches()
            NotificationTimer.None
        }
        is TimerState.Ready -> {
            clearTimerLatches()
            NotificationTimer.Ready(
                totalSeconds = timerState.duration.inWholeSeconds.coerceAtLeast(0L)
            )
        }
        is TimerState.Running -> {
            latchedOverflowStartEpochMillis = null
            val candidateEnd =
                timeProvider.currentInstant().toEpochMilliseconds() +
                    timerState.remaining.inWholeMilliseconds.coerceAtLeast(0L)
            val latched = latchedRunningEndEpochMillis
            val endEpochMillis =
                if (latched != null &&
                    abs(candidateEnd - latched) <= ANCHOR_DRIFT_TOLERANCE_MS
                ) {
                    latched
                } else {
                    candidateEnd.also { latchedRunningEndEpochMillis = it }
                }
            NotificationTimer.Running(endTimeEpochMillis = endEpochMillis)
        }
        is TimerState.OverflowRunning -> {
            latchedRunningEndEpochMillis = null
            val candidateStart =
                timeProvider.currentInstant().toEpochMilliseconds() -
                    timerState.overflow.absoluteValue.inWholeMilliseconds
            val latched = latchedOverflowStartEpochMillis
            val startEpochMillis =
                if (latched != null &&
                    abs(candidateStart - latched) <= ANCHOR_DRIFT_TOLERANCE_MS
                ) {
                    latched
                } else {
                    candidateStart.also { latchedOverflowStartEpochMillis = it }
                }
            NotificationTimer.Overflow(startTimeEpochMillis = startEpochMillis)
        }
        is TimerState.Finished -> {
            clearTimerLatches()
            NotificationTimer.Finished
        }
    }

    fun resetLatches() {
        clearTimerLatches()
    }

    private fun clearTimerLatches() {
        latchedRunningEndEpochMillis = null
        latchedOverflowStartEpochMillis = null
    }

    private companion object {
        const val ANCHOR_DRIFT_TOLERANCE_MS = 2_000L
    }
}
