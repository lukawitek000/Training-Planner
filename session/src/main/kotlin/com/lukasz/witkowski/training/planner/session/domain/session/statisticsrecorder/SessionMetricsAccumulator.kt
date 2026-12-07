package com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder

import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseAttemptStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseAttemptStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExercise
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExerciseConfiguration
import com.lukasz.witkowski.training.planner.session.domain.session.models.TrainingExerciseSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.time.computeSafeElapsedMillis
import com.lukasz.witkowski.training.planner.training.domain.TrainingExerciseId
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal data class SessionMetricsAccumulator(
    val statisticsId: TrainingStatisticsId = TrainingStatisticsId.create(),
    val trainingPlanId: TrainingPlanId,
    val sessionDate: Instant,
    val startElapsed: Duration,
    val startWallClockMillis: Long = sessionDate.toEpochMilliseconds(),
    val stopElapsed: Duration? = null,
    val stopWallClockMillis: Long? = null,
    val attempts: List<ExerciseAttemptStatistics> = emptyList(),
    val exerciseStatisticsIds: Map<TrainingExerciseId, ExerciseStatisticsId> = emptyMap(),
    val exerciseSnapshots: Map<TrainingExerciseId, TrainingExerciseSnapshot> = emptyMap(),
    val setCountsByExercise: Map<TrainingExerciseId, Int> = emptyMap(),
    val currentExerciseStartTime: Duration? = null,
    val currentExerciseStartWallClockMillis: Long? = null,
    val currentRestStartTime: Duration? = null,
    val currentRestStartWallClockMillis: Long? = null,
    val currentPlannedRestTime: Duration? = null,
    val overallRpe: SessionRpe? = null,
    val notes: String? = null
) {
    fun reduce(
        event: SessionEvent,
        currentElapsed: Duration,
        currentDate: Instant
    ): SessionMetricsAccumulator = when (event) {
        is SessionEvent.SessionStarted -> {
            start(event, currentElapsed, currentDate)
        }
        is SessionEvent.ExerciseStarted -> {
            copy(
                currentExerciseStartTime = currentElapsed,
                currentExerciseStartWallClockMillis = currentDate.toEpochMilliseconds()
            )
        }
        is SessionEvent.ExerciseCompleted -> {
            recordAttempt(
                exercise = event.exercise,
                completed = true,
                currentElapsed = currentElapsed,
                currentDate = currentDate
            )
        }
        is SessionEvent.ExerciseSkipped -> {
            recordAttempt(
                exercise = event.exercise,
                completed = false,
                currentElapsed = currentElapsed,
                currentDate = currentDate
            )
        }
        is SessionEvent.RestStarted -> {
            copy(
                currentRestStartTime = currentElapsed,
                currentRestStartWallClockMillis = currentDate.toEpochMilliseconds(),
                currentPlannedRestTime = event.restTime
            )
        }
        is SessionEvent.RestCompleted -> {
            recordRestFinished(event.feedback, currentElapsed, currentDate)
        }
        is SessionEvent.RestSkipped -> {
            recordRestFinished(event.feedback, currentElapsed, currentDate)
        }
        is SessionEvent.ExtraSetAdded -> this
        is SessionEvent.SessionFinished -> {
            copy(
                stopElapsed = currentElapsed,
                stopWallClockMillis = currentDate.toEpochMilliseconds()
            )
        }
        is SessionEvent.SummaryCompleted -> {
            copy(
                overallRpe = event.overallRpe,
                notes = event.notes?.ifBlank { null }
            )
        }
    }

    private fun recordAttempt(
        exercise: SessionExercise,
        completed: Boolean,
        currentElapsed: Duration,
        currentDate: Instant
    ): SessionMetricsAccumulator {
        val exerciseId = exercise.exerciseId
        val setNumber = (setCountsByExercise[exerciseId] ?: 0) + 1
        val updatedSetCounts = setCountsByExercise + (exerciseId to setNumber)
        val attemptDuration =
            computeElapsedDuration(
                startElapsed = currentExerciseStartTime,
                startWallClockMillis = currentExerciseStartWallClockMillis,
                currentElapsed = currentElapsed,
                currentDate = currentDate
            )
        val deterministicAttemptId = ExerciseAttemptStatisticsId(
            UUID.nameUUIDFromBytes(
                "${statisticsId.value}_attempt_${exerciseId.value}_$setNumber".toByteArray()
            ).toString()
        )
        val attempt = ExerciseAttemptStatistics(
            id = deterministicAttemptId,
            trainingExerciseId = exerciseId,
            time = attemptDuration,
            set = setNumber,
            completed = completed,
            actualReps = exercise.currentConfig.reps,
            actualWeight = exercise.currentConfig.weight,
            actualTime = exercise.currentConfig.holdTime,
            plannedRestTime = exercise.restTime.takeIf { it > Duration.ZERO }
        )
        val updatedExerciseIds = if (exerciseId !in exerciseStatisticsIds) {
            val deterministicExerciseStatsId = ExerciseStatisticsId(
                UUID.nameUUIDFromBytes(
                    "${statisticsId.value}_exercise_${exerciseId.value}".toByteArray()
                ).toString()
            )
            exerciseStatisticsIds + (exerciseId to deterministicExerciseStatsId)
        } else {
            exerciseStatisticsIds
        }

        return copy(
            attempts = attempts + attempt,
            setCountsByExercise = updatedSetCounts,
            exerciseStatisticsIds = updatedExerciseIds,
            exerciseSnapshots = exerciseSnapshots + (exerciseId to exercise.snapshot),
            currentExerciseStartTime = null,
            currentExerciseStartWallClockMillis = null
        )
    }

    private fun recordRestFinished(
        feedback: SetEffort?,
        currentElapsed: Duration,
        currentDate: Instant
    ): SessionMetricsAccumulator {
        if (attempts.isEmpty()) return this
        val restDuration =
            computeElapsedDuration(
                startElapsed = currentRestStartTime,
                startWallClockMillis = currentRestStartWallClockMillis,
                currentElapsed = currentElapsed,
                currentDate = currentDate
            )
        val lastIndex = attempts.lastIndex
        val lastAttempt = attempts[lastIndex]
        val updatedLastAttempt = lastAttempt.copy(
            effort = feedback ?: lastAttempt.effort,
            restTime = restDuration,
            plannedRestTime = currentPlannedRestTime ?: lastAttempt.plannedRestTime
        )
        val updatedAttempts = attempts.toMutableList().apply {
            this[lastIndex] = updatedLastAttempt
        }
        return copy(
            attempts = updatedAttempts,
            currentRestStartTime = null,
            currentRestStartWallClockMillis = null,
            currentPlannedRestTime = null
        )
    }

    fun toTrainingStatistics(
        currentElapsed: Duration,
        currentDate: Instant = sessionDate
    ): TrainingStatistics {
        val endElapsed = stopElapsed ?: currentElapsed
        val endWallClockMillis = stopWallClockMillis ?: currentDate.toEpochMilliseconds()
        val totalTime =
            computeSafeElapsedMillis(
                startElapsedMillis = startElapsed.inWholeMilliseconds,
                startWallClockMillis = startWallClockMillis,
                nowElapsedMillis = endElapsed.inWholeMilliseconds,
                nowWallClockMillis = endWallClockMillis
            ).milliseconds
        val exercisesStatisticsMap = attempts.groupBy { it.trainingExerciseId }
        val exercisesStatistics = exercisesStatisticsMap.map { (exerciseId, attemptsStatistics) ->
            val exerciseStatsId = exerciseStatisticsIds[exerciseId] ?: ExerciseStatisticsId(
                UUID.nameUUIDFromBytes(
                    "${statisticsId.value}_exercise_${exerciseId.value}".toByteArray()
                ).toString()
            )
            val snapshot = exerciseSnapshots[exerciseId]
            ExerciseStatistics(
                id = exerciseStatsId,
                trainingExerciseId = exerciseId,
                exerciseName = snapshot?.name.orEmpty(),
                plannedSets = snapshot?.plannedSets ?: attemptsStatistics.size,
                plannedConfig = snapshot?.plannedConfig ?: SessionExerciseConfiguration(reps = 1),
                plannedRestTime = snapshot?.plannedRestTime ?: Duration.ZERO,
                attemptsStatistics = attemptsStatistics
            )
        }
        return TrainingStatistics(
            id = statisticsId,
            trainingPlanId = trainingPlanId,
            totalTime = totalTime,
            date = sessionDate,
            exercisesStatistics = exercisesStatistics,
            note = notes,
            rpe = overallRpe
        )
    }

    fun toPersisted(): PersistedMetricsAccumulator = PersistedMetricsAccumulator(
        statisticsId = statisticsId,
        trainingPlanId = trainingPlanId,
        sessionDate = sessionDate,
        startElapsed = startElapsed,
        startWallClockMillis = startWallClockMillis,
        stopElapsed = stopElapsed,
        stopWallClockMillis = stopWallClockMillis,
        attempts = attempts,
        exerciseStatisticsIds = exerciseStatisticsIds,
        exerciseSnapshots = exerciseSnapshots,
        setCountsByExercise = setCountsByExercise,
        currentExerciseStartTime = currentExerciseStartTime,
        currentExerciseStartWallClockMillis = currentExerciseStartWallClockMillis,
        currentRestStartTime = currentRestStartTime,
        currentRestStartWallClockMillis = currentRestStartWallClockMillis,
        currentPlannedRestTime = currentPlannedRestTime,
        overallRpe = overallRpe,
        notes = notes
    )

    private fun computeElapsedDuration(
        startElapsed: Duration?,
        startWallClockMillis: Long?,
        currentElapsed: Duration,
        currentDate: Instant
    ): Duration = if (startElapsed == null && startWallClockMillis == null) {
        Duration.ZERO
    } else {
        computeSafeElapsedMillis(
            startElapsedMillis = startElapsed?.inWholeMilliseconds,
            startWallClockMillis = startWallClockMillis,
            nowElapsedMillis = currentElapsed.inWholeMilliseconds,
            nowWallClockMillis = currentDate.toEpochMilliseconds()
        ).milliseconds
    }

    companion object {
        fun start(
            event: SessionEvent.SessionStarted,
            currentElapsed: Duration,
            currentDate: Instant
        ): SessionMetricsAccumulator = SessionMetricsAccumulator(
            statisticsId = TrainingStatisticsId.create(),
            trainingPlanId = event.trainingPlanId,
            sessionDate = currentDate,
            startElapsed = currentElapsed,
            startWallClockMillis = currentDate.toEpochMilliseconds()
        )

        fun fromPersisted(persisted: PersistedMetricsAccumulator): SessionMetricsAccumulator =
            SessionMetricsAccumulator(
                statisticsId = persisted.statisticsId,
                trainingPlanId = persisted.trainingPlanId,
                sessionDate = persisted.sessionDate,
                startElapsed = persisted.startElapsed,
                startWallClockMillis = persisted.startWallClockMillis,
                stopElapsed = persisted.stopElapsed,
                stopWallClockMillis = persisted.stopWallClockMillis,
                attempts = persisted.attempts,
                exerciseStatisticsIds = persisted.exerciseStatisticsIds,
                exerciseSnapshots = persisted.exerciseSnapshots,
                setCountsByExercise = persisted.setCountsByExercise,
                currentExerciseStartTime = persisted.currentExerciseStartTime,
                currentExerciseStartWallClockMillis = persisted.currentExerciseStartWallClockMillis,
                currentRestStartTime = persisted.currentRestStartTime,
                currentRestStartWallClockMillis = persisted.currentRestStartWallClockMillis,
                currentPlannedRestTime = persisted.currentPlannedRestTime,
                overallRpe = persisted.overallRpe,
                notes = persisted.notes
            )
    }
}
