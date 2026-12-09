package com.lukasz.witkowski.training.planner.session.domain.session

import com.lukasz.witkowski.training.planner.session.TRAINING_PLAN
import com.lukasz.witkowski.training.planner.session.TrainingSessionTest
import com.lukasz.witkowski.training.planner.session.createTrainingExercise
import com.lukasz.witkowski.training.planner.session.createTrainingPlan
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedTimerAnchor
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import com.lukasz.witkowski.training.planner.session.infrastructure.db.ActiveSessionSnapshotDto
import com.lukasz.witkowski.training.planner.session.infrastructure.db.toDomain
import com.lukasz.witkowski.training.planner.session.infrastructure.db.toDto
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json

@OptIn(ExperimentalCoroutinesApi::class)
internal class TrainingSessionRestoreTest : TrainingSessionTest() {
    @Test
    fun `restores ExerciseState with modified reps and continues progression`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)

        val original =
            TrainingSessionFactory.create(
                trainingPlan = TRAINING_PLAN,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        original.handle(SessionCommand.Exercise.UpdateReps(15))
        dispatcher.scheduler.runCurrent()

        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        original.endEarly()
        timeProvider.advanceBy(10.seconds)

        val restoredScope = TestScope(dispatcher)
        val restored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = restoredScope
            )
        dispatcher.scheduler.runCurrent()

        val state = assertIs<TrainingSessionState.ExerciseState>(restored.state.value)
        assertEquals(15, state.sessionExercise.currentConfig.reps)
        restored.endEarly()
        scope.cancel()
        restoredScope.cancel()
    }

    @Test
    fun `restores RestTimeState when rest expired while dead and auto-advances`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)

        val original =
            TrainingSessionFactory.create(
                trainingPlan = TRAINING_PLAN,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        original.complete() // move to RestTimeState
        dispatcher.scheduler.runCurrent()

        val restState = assertIs<TrainingSessionState.RestTimeState>(original.state.value)
        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        original.endEarly()

        // Simulate process death exceeding rest duration
        timeProvider.advanceBy(restState.totalRestTime + 15.seconds)

        val restoredScope = TestScope(dispatcher)
        val restored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = restoredScope
            )
        dispatcher.scheduler.runCurrent()

        // RestPhase timer restored as Finished -> hasAutoFinished triggers complete() -> next ExerciseState
        val nextState = assertIs<TrainingSessionState.ExerciseState>(restored.state.value)
        assertEquals(restState.nextExercise.exerciseId, nextState.sessionExercise.exerciseId)
        restored.endEarly()
        scope.cancel()
        restoredScope.cancel()
    }

    @Test
    fun `restores isometric ExerciseState into Running and OverflowRunning`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)
        val plan =
            createTrainingPlan(
                listOf(createTrainingExercise(sets = 1).copy(time = 20.seconds))
            )

        val original =
            TrainingSessionFactory.create(
                trainingPlan = plan,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        original.handle(SessionCommand.Exercise.StartTimer)
        dispatcher.scheduler.runCurrent()

        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        original.endEarly()

        // 8s elapsed -> Running(12s)
        timeProvider.advanceBy(8.seconds)
        val runningScope = TestScope(dispatcher)
        val runningRestored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = runningScope
            )
        dispatcher.scheduler.runCurrent()
        val runningState = assertIs<TrainingSessionState.ExerciseState>(runningRestored.state.value)
        val runningTimer = assertIs<TimerState.Running>(runningState.timerState)
        assertEquals(12.seconds, runningTimer.remaining)
        runningRestored.endEarly()
        runningScope.cancel()

        // Another 17s elapsed (25s total) -> OverflowRunning(-5s)
        timeProvider.advanceBy(17.seconds)
        val overflowScope = TestScope(dispatcher)
        val overflowRestored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = overflowScope
            )
        dispatcher.scheduler.runCurrent()
        val overflowState =
            assertIs<TrainingSessionState.ExerciseState>(overflowRestored.state.value)
        val overflowTimer = assertIs<TimerState.OverflowRunning>(overflowState.timerState)
        assertEquals((-5).seconds, overflowTimer.overflow)
        overflowRestored.endEarly()
        overflowScope.cancel()
        scope.cancel()
    }

    @Test
    fun `restores unexpired RestTimeState with selectedFeedback`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)

        val original =
            TrainingSessionFactory.create(
                trainingPlan = TRAINING_PLAN,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        original.complete()
        original.handle(SessionCommand.RestTime.UpdateFeedback(SetEffort.HARD))
        dispatcher.scheduler.runCurrent()

        val restState = assertIs<TrainingSessionState.RestTimeState>(original.state.value)
        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        original.endEarly()

        timeProvider.advanceBy(5.seconds)
        val restoredScope = TestScope(dispatcher)
        val restored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = restoredScope
            )
        dispatcher.scheduler.runCurrent()

        val restoredRest = assertIs<TrainingSessionState.RestTimeState>(restored.state.value)
        assertEquals(SetEffort.HARD, restoredRest.selectedFeedback)
        val timer = assertIs<TimerState.Running>(restoredRest.timerState)
        assertEquals(restState.totalRestTime - 5.seconds, timer.remaining)

        restored.endEarly()
        scope.cancel()
        restoredScope.cancel()
    }

    @Test
    fun `restores SummaryState preserving rpe, notes, and totalTime after reboot and delay`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)
        val plan = createTrainingPlan(listOf(createTrainingExercise(sets = 1)))

        val original =
            TrainingSessionFactory.create(
                trainingPlan = plan,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        timeProvider.advanceBy(45.seconds)
        original.complete() // moves to SummaryState, records stopElapsed & stopWallClockMillis
        original.handle(SessionCommand.Summary.UpdateOverallRpe(SessionRpe.VERY_HARD))
        original.handle(SessionCommand.Summary.UpdateNotes("Solid session"))
        dispatcher.scheduler.runCurrent()

        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        original.endEarly()

        // Simulate reboot + 3 hours dead on Summary screen
        timeProvider.elapsedMillis = 5_000L
        timeProvider.instant += 3.hours

        val restoredScope = TestScope(dispatcher)
        val restored =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = restoredScope
            )
        dispatcher.scheduler.runCurrent()

        val summary = assertIs<TrainingSessionState.SummaryState>(restored.state.value)
        assertEquals(SessionRpe.VERY_HARD, summary.selectedOverallRpe)
        assertEquals("Solid session", summary.notes)
        assertEquals(45.seconds, summary.statistics.totalTime)

        restored.endEarly()
        scope.cancel()
        restoredScope.cancel()
    }

    @Test
    fun `boot epoch collision falls back to wall clock and FINISHED reset restores duration`() {
        val timeProvider = TestTimeProvider(elapsedMillis = 10_000L)
        val dispatcher = StandardTestDispatcher()
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)

        // Started at uptime 10s; device rebooted & now uptime is 15s (nowElapsed >= startElapsed!),
        // while 2 hours passed on wall clock.
        val anchor =
            PersistedTimerAnchor(
                status = TimerAnchorStatus.RUNNING,
                initialDuration = 30.seconds,
                startedElapsedMillis = 10_000L,
                startedWallClockMillis = timeProvider.currentInstant().toEpochMilliseconds()
            )
        timeProvider.elapsedMillis = 15_000L
        timeProvider.instant += 2.hours

        val restored = timerFactory.restore(anchor, allowOverflow = true)
        val overflow = assertIs<TimerState.OverflowRunning>(restored.state.value)
        assertEquals(30.seconds - 2.hours, overflow.overflow)
        restored.close()

        // FINISHED timer reset preserves initialDuration
        val finishedAnchor =
            PersistedTimerAnchor(
                status = TimerAnchorStatus.FINISHED,
                initialDuration = 45.seconds
            )
        val finishedTimer = timerFactory.restore(finishedAnchor, allowOverflow = false)
        assertIs<TimerState.Finished>(finishedTimer.state.value)
        finishedTimer.reset()
        val ready = assertIs<TimerState.Ready>(finishedTimer.state.value)
        assertEquals(45.seconds, ready.duration)
        finishedTimer.close()
    }

    @Test
    fun `multi-exercise segment order is preserved across DTO JSON round-trip`() {
        val timeProvider = TestTimeProvider()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val timerFactory = TimerFactory(timeProvider = timeProvider, timerDispatcher = dispatcher)
        val ex1 = createTrainingExercise(sets = 2, name = "Ex 1")
        val ex2 = createTrainingExercise(sets = 4, name = "Ex 2")
        val ex3 = createTrainingExercise(sets = 1, name = "Ex 3")
        val plan = createTrainingPlan(listOf(ex1, ex2, ex3))

        val original =
            TrainingSessionFactory.create(
                trainingPlan = plan,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = scope
            )
        original.start()
        val snapshot =
            assertNotNull(
                original.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            )
        val encoded = Json.encodeToString(ActiveSessionSnapshotDto.serializer(), snapshot.toDto())
        val decoded =
            Json.decodeFromString(ActiveSessionSnapshotDto.serializer(), encoded).toDomain()

        assertEquals(
            listOf(ex1.id, ex2.id, ex3.id),
            decoded.queue.totalSetsByExercise.keys.toList()
        )
        assertEquals(listOf(2, 4, 1), decoded.queue.totalSetsByExercise.values.toList())

        original.endEarly()
        scope.cancel()
    }
}
