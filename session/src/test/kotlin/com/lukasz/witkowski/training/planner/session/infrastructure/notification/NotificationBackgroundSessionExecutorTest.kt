package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import com.lukasz.witkowski.training.planner.session.TRAINING_PLAN
import com.lukasz.witkowski.training.planner.session.createSessionExercise
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.queue.ExerciseQueueProgress
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import com.lukasz.witkowski.training.planner.shared.utils.WeightUnit
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationBackgroundSessionExecutorTest {
    private val timeProvider = TestTimeProvider()
    private val mapper = TrainingNotificationUiStateMapper(timeProvider = timeProvider)
    private val notificationController: TrainingSessionNotificationController =
        mockk(relaxed = true)
    private val restTimerAlarmScheduler: RestTimerAlarmScheduler = mockk(relaxed = true)

    @Test
    fun `updates notifications and schedules rest alarm across session lifecycle`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val stateFlow = MutableStateFlow<TrainingSessionState>(TrainingSessionState.IdleState)
        var hasActiveSession = true

        val executor =
            NotificationBackgroundSessionExecutor(
                sessionStateProvider = { stateFlow },
                hasActiveSessionProvider = { hasActiveSession },
                weightUnitProvider = SessionWeightUnitProvider { flowOf(WeightUnit.KG) },
                notificationStateMapper = mapper,
                notificationController = notificationController,
                restTimerAlarmScheduler = restTimerAlarmScheduler,
                timeProvider = timeProvider,
                tryClaimRestFinishedAlert = { false },
                dispatcher = dispatcher
            )

        executor.startExecution()
        verify(exactly = 1) { notificationController.initializeChannel() }

        val exercise = createSessionExercise(name = "Bench Press")
        val progress =
            ExerciseQueueProgress(
                remainingExerciseSets = 1,
                currentExerciseTotalSets = 2,
                totalExercises = 1,
                remainingExercises = 1,
                remainingSetsInWorkout = 1,
                nextSetQueueProgress = null,
                exerciseSetCounts = listOf(2)
            )
        stateFlow.value =
            TrainingSessionState.ExerciseState(
                sessionExercise = exercise,
                timerState = TimerState.NotSet,
                progress = progress
            )
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { restTimerAlarmScheduler.cancel() }
        verify(exactly = 1) {
            notificationController.update(
                match {
                    it is TrainingNotificationUiState.ActiveExercise
                }
            )
        }

        val restEndElapsed = timeProvider.elapsedTimeMillis() + 60_000L
        stateFlow.value =
            TrainingSessionState.RestTimeState(
                nextExercise = exercise,
                timerState = TimerState.Running(60.seconds),
                totalRestTime = 60.seconds,
                nextSetQueueProgress = progress
            )
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) {
            notificationController.update(match { it is TrainingNotificationUiState.Rest })
        }
        verify(exactly = 1) {
            restTimerAlarmScheduler.scheduleRestFinished(restEndElapsed, "Bench Press")
        }

        stateFlow.value =
            TrainingSessionState.SummaryState(
                statistics =
                TrainingStatistics(
                    trainingPlanId = TRAINING_PLAN.id,
                    totalTime = 600.seconds,
                    date = Instant.fromEpochMilliseconds(0L),
                    exercisesStatistics = emptyList()
                )
            )
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { notificationController.showCompleted(any()) }
        verify(exactly = 1) { notificationController.cancelActive() }

        hasActiveSession = false
        executor.stopExecution()
        verify(atLeast = 1) { notificationController.cancelAll() }
    }

    @Test
    fun `triggers hold alert once on Overflow and preserves rest alert across auto-advance`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val exercise = createSessionExercise(name = "Plank", holdTime = 30.seconds)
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
            val stateFlow =
                MutableStateFlow<TrainingSessionState>(
                    TrainingSessionState.RestTimeState(
                        nextExercise = exercise,
                        timerState = TimerState.Running(5.seconds),
                        totalRestTime = 5.seconds,
                        nextSetQueueProgress = progress
                    )
                )
            val executor =
                NotificationBackgroundSessionExecutor(
                    sessionStateProvider = { stateFlow },
                    hasActiveSessionProvider = { true },
                    weightUnitProvider = SessionWeightUnitProvider { flowOf(WeightUnit.KG) },
                    notificationStateMapper = mapper,
                    notificationController = notificationController,
                    restTimerAlarmScheduler = restTimerAlarmScheduler,
                    timeProvider = timeProvider,
                    tryClaimRestFinishedAlert = { true },
                    dispatcher = dispatcher
                )

            executor.startExecution()
            testScheduler.advanceUntilIdle()

            // Rest -> ActiveExercise auto-advance fires rest alert when claimed
            stateFlow.value =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Ready(30.seconds),
                    progress = progress
                )
            testScheduler.advanceUntilIdle()
            verify(exactly = 1) { notificationController.showRestFinishedAlert("Plank") }
            verify(exactly = 1) { notificationController.cancelRestAlert() } // only from Rest state

            // Running -> Overflow triggers hold alert once; subsequent Overflow ticks do not repeat
            stateFlow.value =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Running(1.seconds),
                    progress = progress
                )
            testScheduler.advanceUntilIdle()
            stateFlow.value =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.OverflowRunning((-1).seconds),
                    progress = progress
                )
            testScheduler.advanceUntilIdle()
            stateFlow.value =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.OverflowRunning((-2).seconds),
                    progress = progress
                )
            testScheduler.advanceUntilIdle()

            verify(exactly = 1) { notificationController.showHoldTargetReachedAlert("Plank") }

            // Resetting timer cancels hold alert
            stateFlow.value =
                TrainingSessionState.ExerciseState(
                    sessionExercise = exercise,
                    timerState = TimerState.Ready(30.seconds),
                    progress = progress
                )
            testScheduler.advanceUntilIdle()
            verify(atLeast = 1) { notificationController.cancelHoldAlert() }

            executor.stopExecution()
        }
}
