package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import com.lukasz.witkowski.training.planner.session.TRAINING_PLAN
import com.lukasz.witkowski.training.planner.session.createSessionExercise
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.queue.ExerciseQueueProgress
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import com.lukasz.witkowski.training.planner.shared.utils.WeightUnit
import com.lukasz.witkowski.training.planner.shared.utils.kg
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import org.junit.Test

class TrainingNotificationUiStateMapperTest {
    private val timeProvider = TestTimeProvider()
    private val mapper = TrainingNotificationUiStateMapper(timeProvider = timeProvider)

    @Test
    fun `maps IdleState to Idle`() {
        val result = mapper.map(TrainingSessionState.IdleState)

        assertEquals(TrainingNotificationUiState.Idle, result)
    }

    @Test
    fun `maps ExerciseState to ActiveExercise with reps, weight, and workout segments`() {
        val exercise =
            createSessionExercise(
                name = "Bench Press",
                reps = 10,
                weight = 60.kg
            )
        val progress =
            ExerciseQueueProgress(
                remainingExerciseSets = 2,
                currentExerciseTotalSets = 3,
                totalExercises = 2,
                remainingExercises = 2,
                remainingSetsInWorkout = 6,
                nextSetQueueProgress = null,
                exerciseSetCounts = listOf(3, 4)
            )

        val result =
            mapper.map(
                state =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.NotSet,
                    progress = progress
                ),
                weightUnit = WeightUnit.LBS
            )

        assertEquals(
            TrainingNotificationUiState.ActiveExercise(
                exerciseName = "Bench Press",
                currentSet = 1,
                totalSets = 3,
                reps = 10,
                weight = 60.kg,
                weightUnit = WeightUnit.LBS,
                holdSeconds = null,
                timer = NotificationTimer.None,
                progress =
                NotificationProgress.WorkoutSegments(
                    completedSets = 0,
                    exerciseSetCounts = listOf(3, 4)
                )
            ),
            result
        )
    }

    @Test
    fun `maps isometric ExerciseState with holdSeconds and latched Running anchor`() {
        val exercise =
            createSessionExercise(
                name = "Plank",
                reps = 1,
                weight = null,
                holdTime = 45.seconds
            )
        val progress =
            ExerciseQueueProgress(
                remainingExerciseSets = 1,
                currentExerciseTotalSets = 4,
                totalExercises = 2,
                remainingExercises = 1,
                remainingSetsInWorkout = 1,
                nextSetQueueProgress = null,
                exerciseSetCounts = listOf(3, 4)
            )
        val expectedEndEpoch = timeProvider.currentInstant().toEpochMilliseconds() + 14_200L

        val result =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Running(remaining = 14_200.milliseconds),
                    progress = progress
                )
            )

        assertEquals(
            TrainingNotificationUiState.ActiveExercise(
                exerciseName = "Plank",
                currentSet = 3,
                totalSets = 4,
                reps = 1,
                weight = null,
                weightUnit = WeightUnit.KG,
                holdSeconds = 45L,
                timer = NotificationTimer.Running(endTimeEpochMillis = expectedEndEpoch),
                progress =
                NotificationProgress.WorkoutSegments(
                    completedSets = 5,
                    exerciseSetCounts = listOf(3, 4)
                )
            ),
            result
        )
    }

    @Test
    fun `maps RestTimeState with RestCountdown progress and Running Chronometer`() {
        val nextExercise = createSessionExercise(name = "Squat")
        val nextProgress =
            ExerciseQueueProgress(
                remainingExerciseSets = 1,
                currentExerciseTotalSets = 4,
                totalExercises = 2,
                remainingExercises = 1,
                remainingSetsInWorkout = 1,
                nextSetQueueProgress = null,
                exerciseSetCounts = listOf(3, 4)
            )
        val expectedEndEpoch = timeProvider.currentInstant().toEpochMilliseconds() + 40_000L

        val runningRest =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.Running(remaining = 40.seconds),
                    totalRestTime = 60.seconds,
                    nextSetQueueProgress = nextProgress
                )
            )

        assertEquals(
            TrainingNotificationUiState.Rest(
                nextExerciseName = "Squat",
                nextSet = 3,
                nextTotalSets = 4,
                timer = NotificationTimer.Running(endTimeEpochMillis = expectedEndEpoch),
                progress = NotificationProgress.RestCountdown(
                    elapsedSeconds = 20,
                    totalSeconds = 60
                )
            ),
            runningRest
        )
    }

    @Test
    fun `maps RestTimeState with ceiling seconds and null for zero rest`() {
        val nextExercise = createSessionExercise(name = "Squat")

        val tick1 =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.Running(remaining = 59_900.milliseconds),
                    totalRestTime = 60.seconds,
                    nextSetQueueProgress = null
                )
            ) as TrainingNotificationUiState.Rest
        timeProvider.advanceBy(800.milliseconds)
        val tick2 =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.Running(remaining = 59_100.milliseconds),
                    totalRestTime = 60.seconds,
                    nextSetQueueProgress = null
                )
            ) as TrainingNotificationUiState.Rest
        assertEquals(
            NotificationProgress.RestCountdown(elapsedSeconds = 0, totalSeconds = 60),
            tick1.progress
        )
        assertEquals(tick1, tick2)

        timeProvider.advanceBy(100.milliseconds)
        val tick3 =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.Running(remaining = 59_000.milliseconds),
                    totalRestTime = 60.seconds,
                    nextSetQueueProgress = null
                )
            ) as TrainingNotificationUiState.Rest
        assertEquals(
            NotificationProgress.RestCountdown(elapsedSeconds = 1, totalSeconds = 60),
            tick3.progress
        )
        assertEquals(tick1.timer, tick3.timer)

        val finishedRest =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.Finished,
                    totalRestTime = 60.seconds,
                    nextSetQueueProgress = null
                )
            ) as TrainingNotificationUiState.Rest
        assertEquals(
            NotificationProgress.RestCountdown(elapsedSeconds = 60, totalSeconds = 60),
            finishedRest.progress
        )

        val zeroRest =
            mapper.map(
                TrainingSessionState.RestTimeState(
                    nextExercise = nextExercise,
                    timerState = TimerState.NotSet,
                    totalRestTime = 0.seconds,
                    nextSetQueueProgress = null
                )
            ) as TrainingNotificationUiState.Rest
        assertEquals(null, zeroRest.progress)
    }

    @Test
    fun `maps SummaryState to Summary with Completed progress`() {
        val summaryState =
            TrainingSessionState.SummaryState(
                statistics =
                TrainingStatistics(
                    trainingPlanId = TRAINING_PLAN.id,
                    totalTime = 1800.seconds,
                    date = Instant.fromEpochMilliseconds(0L),
                    exercisesStatistics = emptyList()
                )
            )

        val result = mapper.map(summaryState)

        assertEquals(
            TrainingNotificationUiState.Summary(
                progress = NotificationProgress.Completed
            ),
            result
        )
    }

    @Test
    fun `latches Running and Overflow anchors across 100ms ticks and resets on Ready`() {
        val exercise = createSessionExercise(name = "Plank")
        val progress =
            ExerciseQueueProgress(
                remainingExerciseSets = 1,
                currentExerciseTotalSets = 1,
                totalExercises = 1,
                remainingExercises = 1,
                remainingSetsInWorkout = 1,
                nextSetQueueProgress = null,
                exerciseSetCounts = listOf(1)
            )

        val initialEnd = timeProvider.currentInstant().toEpochMilliseconds() + 10_000L
        val tick1 =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Running(10.seconds),
                    progress = progress
                )
            )
        timeProvider.advanceBy(100.milliseconds)
        val tick2 =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Running(9_900.milliseconds),
                    progress = progress
                )
            )
        assertEquals(tick1, tick2)
        assertEquals(
            NotificationTimer.Running(initialEnd),
            (tick1 as TrainingNotificationUiState.ActiveExercise).timer
        )

        val resetState =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Ready(10.seconds),
                    progress = progress
                )
            ) as TrainingNotificationUiState.ActiveExercise
        assertEquals(NotificationTimer.Ready(10L), resetState.timer)

        timeProvider.advanceBy(5.seconds)
        val restartedEnd = timeProvider.currentInstant().toEpochMilliseconds() + 10_000L
        val restarted =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Running(10.seconds),
                    progress = progress
                )
            ) as TrainingNotificationUiState.ActiveExercise
        assertEquals(NotificationTimer.Running(restartedEnd), restarted.timer)

        val overflowStart = timeProvider.currentInstant().toEpochMilliseconds() - 2_300L
        val overflowTick =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.OverflowRunning((-2_300).milliseconds),
                    progress = progress
                )
            ) as TrainingNotificationUiState.ActiveExercise
        assertEquals(NotificationTimer.Overflow(overflowStart), overflowTick.timer)

        val finishedTick =
            mapper.map(
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Finished,
                    progress = progress
                )
            ) as TrainingNotificationUiState.ActiveExercise
        assertEquals(NotificationTimer.Finished, finishedTick.timer)
    }
}
