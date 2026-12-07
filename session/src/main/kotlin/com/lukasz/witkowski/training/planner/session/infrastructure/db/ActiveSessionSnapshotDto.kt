package com.lukasz.witkowski.training.planner.session.infrastructure.db

import com.lukasz.witkowski.training.planner.image.ImageId
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseAttemptStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseAttemptStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.models.ExerciseStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExercise
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExerciseConfiguration
import com.lukasz.witkowski.training.planner.session.domain.session.models.TrainingExerciseSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedQueue
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedTimerAnchor
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.shared.utils.Weight
import com.lukasz.witkowski.training.planner.training.domain.ExerciseCategoryName
import com.lukasz.witkowski.training.planner.training.domain.TrainingExerciseId
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class ActiveSessionSnapshotDto(
    val version: Int = ActiveSessionSnapshot.CURRENT_VERSION,
    val trainingPlanId: String,
    val updatedAtEpochMillis: Long,
    val phase: PersistedPhaseDto,
    val queue: PersistedQueueDto,
    val metrics: PersistedMetricsAccumulatorDto,
    val summaryPersisted: Boolean = false
)

@Serializable
internal sealed interface PersistedPhaseDto {
    @Serializable
    @SerialName("exercise")
    data class Exercise(
        val activeExercise: SessionExerciseDto,
        val timer: PersistedTimerAnchorDto
    ) : PersistedPhaseDto

    @Serializable
    @SerialName("rest")
    data class RestTime(
        val nextExercise: SessionExerciseDto,
        val totalRestTimeMillis: Long,
        val selectedFeedback: String? = null,
        val timer: PersistedTimerAnchorDto
    ) : PersistedPhaseDto

    @Serializable
    @SerialName("summary")
    data class Summary(val selectedOverallRpe: Int? = null, val notes: String = "") :
        PersistedPhaseDto
}

@Serializable
internal data class PersistedQueueDto(
    val activeExercise: SessionExerciseDto,
    val remainingExercises: List<SessionExerciseDto>,
    val totalSetsByExercise: List<ExerciseSetCountDto>
)

@Serializable
internal data class ExerciseSetCountDto(val exerciseId: String, val totalSets: Int)

@Serializable
internal data class PersistedTimerAnchorDto(
    val status: String,
    val initialDurationMillis: Long,
    val startedElapsedMillis: Long? = null,
    val startedWallClockMillis: Long? = null
)

@Serializable
internal data class SessionExerciseDto(
    val snapshot: TrainingExerciseSnapshotDto,
    val currentConfig: SessionExerciseConfigurationDto,
    val restTimeMillis: Long
)

@Serializable
internal data class TrainingExerciseSnapshotDto(
    val id: String,
    val name: String,
    val description: String,
    val categories: List<String>,
    val imageIds: List<String> = emptyList(),
    val plannedConfig: SessionExerciseConfigurationDto,
    val plannedSets: Int = 1,
    val plannedRestTimeMillis: Long = 0L
)

@Serializable
internal data class SessionExerciseConfigurationDto(
    val reps: Int,
    val weightKg: Double? = null,
    val holdTimeMillis: Long? = null
)

@Serializable
internal data class PersistedMetricsAccumulatorDto(
    val statisticsId: String,
    val trainingPlanId: String,
    val sessionDateEpochMillis: Long,
    val startElapsedMillis: Long,
    val startWallClockMillis: Long,
    val stopElapsedMillis: Long? = null,
    val stopWallClockMillis: Long? = null,
    val attempts: List<ExerciseAttemptStatisticsDto> = emptyList(),
    val exerciseStatisticsIds: Map<String, String> = emptyMap(),
    val exerciseSnapshots: Map<String, TrainingExerciseSnapshotDto> = emptyMap(),
    val setCountsByExercise: Map<String, Int> = emptyMap(),
    val currentExerciseStartTimeMillis: Long? = null,
    val currentExerciseStartWallClockMillis: Long? = null,
    val currentRestStartTimeMillis: Long? = null,
    val currentRestStartWallClockMillis: Long? = null,
    val currentPlannedRestTimeMillis: Long? = null,
    val overallRpe: Int? = null,
    val notes: String? = null
)

@Serializable
internal data class ExerciseAttemptStatisticsDto(
    val id: String,
    val trainingExerciseId: String,
    val timeMillis: Long,
    val set: Int,
    val completed: Boolean,
    val actualReps: Int,
    val actualWeightKg: Double? = null,
    val actualTimeMillis: Long? = null,
    val effort: String? = null,
    val restTimeMillis: Long? = null,
    val plannedRestTimeMillis: Long? = null
)

internal fun ActiveSessionSnapshot.toDto(): ActiveSessionSnapshotDto = ActiveSessionSnapshotDto(
    version = version,
    trainingPlanId = trainingPlanId.toString(),
    updatedAtEpochMillis = updatedAtEpochMillis,
    phase = phase.toDto(),
    queue = queue.toDto(),
    metrics = metrics.toDto(),
    summaryPersisted = summaryPersisted
)

internal fun ActiveSessionSnapshotDto.toDomain(): ActiveSessionSnapshot = ActiveSessionSnapshot(
    version = version,
    trainingPlanId = TrainingPlanId(trainingPlanId),
    updatedAtEpochMillis = updatedAtEpochMillis,
    phase = phase.toDomain(),
    queue = queue.toDomain(),
    metrics = metrics.toDomain(),
    summaryPersisted = summaryPersisted
)

private fun PersistedPhase.toDto(): PersistedPhaseDto = when (this) {
    is PersistedPhase.Exercise ->
        PersistedPhaseDto.Exercise(
            activeExercise = activeExercise.toDto(),
            timer = timer.toDto()
        )
    is PersistedPhase.RestTime ->
        PersistedPhaseDto.RestTime(
            nextExercise = nextExercise.toDto(),
            totalRestTimeMillis = totalRestTime.inWholeMilliseconds,
            selectedFeedback = selectedFeedback?.name,
            timer = timer.toDto()
        )
    is PersistedPhase.Summary ->
        PersistedPhaseDto.Summary(
            selectedOverallRpe = selectedOverallRpe?.score,
            notes = notes
        )
}

private fun PersistedPhaseDto.toDomain(): PersistedPhase = when (this) {
    is PersistedPhaseDto.Exercise ->
        PersistedPhase.Exercise(
            activeExercise = activeExercise.toDomain(),
            timer = timer.toDomain()
        )
    is PersistedPhaseDto.RestTime ->
        PersistedPhase.RestTime(
            nextExercise = nextExercise.toDomain(),
            totalRestTime = totalRestTimeMillis.milliseconds,
            selectedFeedback = selectedFeedback?.let(SetEffort::valueOf),
            timer = timer.toDomain()
        )
    is PersistedPhaseDto.Summary ->
        PersistedPhase.Summary(
            selectedOverallRpe = SessionRpe.fromScore(selectedOverallRpe),
            notes = notes
        )
}

private fun PersistedQueue.toDto(): PersistedQueueDto = PersistedQueueDto(
    activeExercise = activeExercise.toDto(),
    remainingExercises = remainingExercises.map { it.toDto() },
    totalSetsByExercise =
    totalSetsByExercise.entries.map { (id, totalSets) ->
        ExerciseSetCountDto(exerciseId = id.toString(), totalSets = totalSets)
    }
)

private fun PersistedQueueDto.toDomain(): PersistedQueue = PersistedQueue(
    activeExercise = activeExercise.toDomain(),
    remainingExercises = remainingExercises.map { it.toDomain() },
    totalSetsByExercise =
    totalSetsByExercise.associateTo(LinkedHashMap(totalSetsByExercise.size)) { entry ->
        TrainingExerciseId(entry.exerciseId) to entry.totalSets
    }
)

private fun PersistedTimerAnchor.toDto(): PersistedTimerAnchorDto = PersistedTimerAnchorDto(
    status = status.name,
    initialDurationMillis = initialDuration.inWholeMilliseconds,
    startedElapsedMillis = startedElapsedMillis,
    startedWallClockMillis = startedWallClockMillis
)

private fun PersistedTimerAnchorDto.toDomain(): PersistedTimerAnchor = PersistedTimerAnchor(
    status = TimerAnchorStatus.valueOf(status),
    initialDuration = initialDurationMillis.milliseconds,
    startedElapsedMillis = startedElapsedMillis,
    startedWallClockMillis = startedWallClockMillis
)

private fun SessionExercise.toDto(): SessionExerciseDto = SessionExerciseDto(
    snapshot = snapshot.toDto(),
    currentConfig = currentConfig.toDto(),
    restTimeMillis = restTime.inWholeMilliseconds
)

private fun SessionExerciseDto.toDomain(): SessionExercise = SessionExercise(
    snapshot = snapshot.toDomain(),
    currentConfig = currentConfig.toDomain(),
    restTime = restTimeMillis.milliseconds
)

private fun TrainingExerciseSnapshot.toDto(): TrainingExerciseSnapshotDto =
    TrainingExerciseSnapshotDto(
        id = id.toString(),
        name = name,
        description = description,
        categories = categories.map { it.name },
        imageIds = imageIds.map { it.toString() },
        plannedConfig = plannedConfig.toDto(),
        plannedSets = plannedSets,
        plannedRestTimeMillis = plannedRestTime.inWholeMilliseconds
    )

private fun TrainingExerciseSnapshotDto.toDomain(): TrainingExerciseSnapshot =
    TrainingExerciseSnapshot(
        id = TrainingExerciseId(id),
        name = name,
        description = description,
        categories = categories.map(::ExerciseCategoryName).toSet(),
        imageIds = imageIds.map(::ImageId),
        plannedConfig = plannedConfig.toDomain(),
        plannedSets = plannedSets,
        plannedRestTime = plannedRestTimeMillis.milliseconds
    )

private fun SessionExerciseConfiguration.toDto(): SessionExerciseConfigurationDto =
    SessionExerciseConfigurationDto(
        reps = reps,
        weightKg = weight?.inKilograms,
        holdTimeMillis = holdTime?.inWholeMilliseconds
    )

private fun SessionExerciseConfigurationDto.toDomain(): SessionExerciseConfiguration =
    SessionExerciseConfiguration(
        reps = reps,
        weight = weightKg?.let(Weight::ofKilograms),
        holdTime = holdTimeMillis?.milliseconds
    )

private fun PersistedMetricsAccumulator.toDto(): PersistedMetricsAccumulatorDto =
    PersistedMetricsAccumulatorDto(
        statisticsId = statisticsId.toString(),
        trainingPlanId = trainingPlanId.toString(),
        sessionDateEpochMillis = sessionDate.toEpochMilliseconds(),
        startElapsedMillis = startElapsed.inWholeMilliseconds,
        startWallClockMillis = startWallClockMillis,
        stopElapsedMillis = stopElapsed?.inWholeMilliseconds,
        stopWallClockMillis = stopWallClockMillis,
        attempts = attempts.map { it.toDto() },
        exerciseStatisticsIds =
        exerciseStatisticsIds.entries.associate { (k, v) -> k.toString() to v.toString() },
        exerciseSnapshots =
        exerciseSnapshots.entries.associate { (k, v) -> k.toString() to v.toDto() },
        setCountsByExercise = setCountsByExercise.mapKeys { it.key.toString() },
        currentExerciseStartTimeMillis = currentExerciseStartTime?.inWholeMilliseconds,
        currentExerciseStartWallClockMillis = currentExerciseStartWallClockMillis,
        currentRestStartTimeMillis = currentRestStartTime?.inWholeMilliseconds,
        currentRestStartWallClockMillis = currentRestStartWallClockMillis,
        currentPlannedRestTimeMillis = currentPlannedRestTime?.inWholeMilliseconds,
        overallRpe = overallRpe?.score,
        notes = notes
    )

private fun PersistedMetricsAccumulatorDto.toDomain(): PersistedMetricsAccumulator =
    PersistedMetricsAccumulator(
        statisticsId = TrainingStatisticsId(statisticsId),
        trainingPlanId = TrainingPlanId(trainingPlanId),
        sessionDate = Instant.fromEpochMilliseconds(sessionDateEpochMillis),
        startElapsed = startElapsedMillis.milliseconds,
        startWallClockMillis = startWallClockMillis,
        stopElapsed = stopElapsedMillis?.milliseconds,
        stopWallClockMillis = stopWallClockMillis,
        attempts = attempts.map { it.toDomain() },
        exerciseStatisticsIds =
        exerciseStatisticsIds.entries.associate { (k, v) ->
            TrainingExerciseId(k) to ExerciseStatisticsId(v)
        },
        exerciseSnapshots =
        exerciseSnapshots.entries.associate { (k, v) ->
            TrainingExerciseId(k) to v.toDomain()
        },
        setCountsByExercise = setCountsByExercise.mapKeys { TrainingExerciseId(it.key) },
        currentExerciseStartTime = currentExerciseStartTimeMillis?.milliseconds,
        currentExerciseStartWallClockMillis = currentExerciseStartWallClockMillis,
        currentRestStartTime = currentRestStartTimeMillis?.milliseconds,
        currentRestStartWallClockMillis = currentRestStartWallClockMillis,
        currentPlannedRestTime = currentPlannedRestTimeMillis?.milliseconds,
        overallRpe = SessionRpe.fromScore(overallRpe),
        notes = notes
    )

private fun ExerciseAttemptStatistics.toDto(): ExerciseAttemptStatisticsDto =
    ExerciseAttemptStatisticsDto(
        id = id.toString(),
        trainingExerciseId = trainingExerciseId.toString(),
        timeMillis = time.inWholeMilliseconds,
        set = set,
        completed = completed,
        actualReps = actualReps,
        actualWeightKg = actualWeight?.inKilograms,
        actualTimeMillis = actualTime?.inWholeMilliseconds,
        effort = effort?.name,
        restTimeMillis = restTime?.inWholeMilliseconds,
        plannedRestTimeMillis = plannedRestTime?.inWholeMilliseconds
    )

private fun ExerciseAttemptStatisticsDto.toDomain(): ExerciseAttemptStatistics =
    ExerciseAttemptStatistics(
        id = ExerciseAttemptStatisticsId(id),
        trainingExerciseId = TrainingExerciseId(trainingExerciseId),
        time = timeMillis.milliseconds,
        set = set,
        completed = completed,
        actualReps = actualReps,
        actualWeight = actualWeightKg?.let(Weight::ofKilograms),
        actualTime = actualTimeMillis?.milliseconds,
        effort = effort?.let(SetEffort::valueOf),
        restTime = restTimeMillis?.milliseconds,
        plannedRestTime = plannedRestTimeMillis?.milliseconds
    )
