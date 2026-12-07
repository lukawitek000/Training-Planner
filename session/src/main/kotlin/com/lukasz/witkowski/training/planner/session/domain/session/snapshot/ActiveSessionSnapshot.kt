package com.lukasz.witkowski.training.planner.session.domain.session.snapshot

import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseAttemptStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExercise
import com.lukasz.witkowski.training.planner.session.domain.session.models.TrainingExerciseSnapshot
import com.lukasz.witkowski.training.planner.training.domain.TrainingExerciseId
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import kotlin.time.Duration
import kotlin.time.Instant

internal data class ActiveSessionSnapshot(
    val version: Int = CURRENT_VERSION,
    val trainingPlanId: TrainingPlanId,
    val updatedAtEpochMillis: Long,
    val phase: PersistedPhase,
    val queue: PersistedQueue,
    val metrics: PersistedMetricsAccumulator,
    val summaryPersisted: Boolean = false
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

internal sealed interface PersistedPhase {
    data class Exercise(val activeExercise: SessionExercise, val timer: PersistedTimerAnchor) :
        PersistedPhase

    data class RestTime(
        val nextExercise: SessionExercise,
        val totalRestTime: Duration,
        val selectedFeedback: SetEffort?,
        val timer: PersistedTimerAnchor
    ) : PersistedPhase

    data class Summary(val selectedOverallRpe: SessionRpe?, val notes: String) : PersistedPhase
}

internal data class PersistedQueue(
    val activeExercise: SessionExercise,
    val remainingExercises: List<SessionExercise>,
    val totalSetsByExercise: Map<TrainingExerciseId, Int>
)

internal enum class TimerAnchorStatus {
    NOT_SET,
    READY,
    RUNNING,
    FINISHED
}

internal data class PersistedTimerAnchor(
    val status: TimerAnchorStatus,
    val initialDuration: Duration,
    val startedElapsedMillis: Long? = null,
    val startedWallClockMillis: Long? = null
)

internal data class PersistedMetricsAccumulator(
    val statisticsId: TrainingStatisticsId,
    val trainingPlanId: TrainingPlanId,
    val sessionDate: Instant,
    val startElapsed: Duration,
    val startWallClockMillis: Long,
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
)
