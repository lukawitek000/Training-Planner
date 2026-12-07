package com.lukasz.witkowski.training.planner.session.application

import com.lukasz.witkowski.training.planner.session.TRAINING_EXERCISES
import com.lukasz.witkowski.training.planner.session.TRAINING_PLAN
import com.lukasz.witkowski.training.planner.session.TrainingSessionTest
import com.lukasz.witkowski.training.planner.session.createDummyExercise
import com.lukasz.witkowski.training.planner.session.createTrainingExercise
import com.lukasz.witkowski.training.planner.session.createTrainingPlan
import com.lukasz.witkowski.training.planner.session.domain.SessionCompletedListener
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.session.SessionCommand
import com.lukasz.witkowski.training.planner.session.domain.session.StraightSetsPolicy
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSetsPolicy
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExercise
import com.lukasz.witkowski.training.planner.session.domain.session.models.SessionExerciseConfiguration
import com.lukasz.witkowski.training.planner.session.domain.session.models.TrainingExerciseSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedQueue
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionEvent
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import com.lukasz.witkowski.training.planner.shared.utils.kg
import com.lukasz.witkowski.training.planner.training.domain.TrainingExercise
import com.lukasz.witkowski.training.planner.training.domain.TrainingExerciseId
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlan
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class TrainingSessionServiceTest : TrainingSessionTest() {
    private val timeProvider: TestTimeProvider = TestTimeProvider()
    private val trainingSetsPolicy: TrainingSetsPolicy = StraightSetsPolicy()
    private val recordedEvents = mutableListOf<SessionEvent>()
    private val completedStatistics = mutableListOf<TrainingStatistics>()
    private val updatedMetadata =
        mutableListOf<Triple<TrainingStatisticsId, SessionRpe?, String?>>()

    private val sessionCompletedListener =
        object : SessionCompletedListener {
            override suspend fun onSessionCompleted(statistics: TrainingStatistics) {
                completedStatistics.add(statistics)
            }

            override suspend fun onSessionMetadataUpdated(
                id: TrainingStatisticsId,
                rpe: SessionRpe?,
                note: String?
            ) {
                updatedMetadata.add(Triple(id, rpe, note))
            }
        }

    private lateinit var trainingExercises: List<TrainingExercise>
    private lateinit var trainingPlan: TrainingPlan
    private lateinit var trainingSessionService: TrainingSessionService

    private val scheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(scheduler)

    @Before
    fun setUp() {
        recordedEvents.clear()
        completedStatistics.clear()
        updatedMetadata.clear()
        trainingExercises = TRAINING_EXERCISES
        trainingPlan = TRAINING_PLAN
        trainingSessionService =
            TrainingSessionService(
                sessionCompletedListener = sessionCompletedListener,
                timeProvider = timeProvider,
                timerFactory =
                TimerFactory(
                    timeProvider = timeProvider,
                    tickDelay = 1.seconds,
                    timerDispatcher = testDispatcher
                ),
                trainingSetsStrategy = trainingSetsPolicy,
                backgroundDispatcher = UnconfinedTestDispatcher(scheduler),
                ioDispatcher = UnconfinedTestDispatcher(scheduler),
                sessionStatisticsRecorder = SessionStatisticsRecorder { recordedEvents.add(it) },
                backgroundSessionExecutor =
                object : BackgroundSessionExecutor {
                    override fun startExecution() = Unit

                    override fun stopExecution() = Unit
                }
            )
    }

    @Test
    fun `initial state before starting session is IdleState and trainingPlan is null`() {
        assertEquals(
            TrainingSessionState.IdleState,
            trainingSessionService.trainingSessionState.value
        )
        assertNull(trainingSessionService.trainingPlan)
    }

    @Test
    fun `calling any action or command without starting session throws IllegalStateException`() =
        runTest(scheduler) {
            val actions: List<suspend () -> Unit> =
                listOf(
                    { trainingSessionService.skip() },
                    { trainingSessionService.completed() },
                    { trainingSessionService.changeReps(10) },
                    { trainingSessionService.changeWeight(50.kg) },
                    { trainingSessionService.addExtraSet() },
                    { trainingSessionService.removeExtraSet() },
                    { trainingSessionService.setExerciseSetFeedback(SetEffort.MODERATE) },
                    { trainingSessionService.updateHoldTime(30.seconds) },
                    { trainingSessionService.startTimer() },
                    { trainingSessionService.resetTimer() },
                    { trainingSessionService.updateSessionNotes("note") },
                    { trainingSessionService.updateSessionFeedback(SessionRpe.MODERATE) },
                    { trainingSessionService.endEarly() },
                    { trainingSessionService.handle(SessionCommand.Exercise.UpdateReps(12)) }
                )

            actions.forEach { action ->
                assertFailsWith<IllegalStateException> {
                    action()
                }
            }
        }

    @Test
    fun `startTraining sets trainingPlan, creates active session, and emits first ExerciseState`() =
        runTest(scheduler) {
            // when
            trainingSessionService.startTraining(trainingPlan)

            // then
            assertEquals(trainingPlan, trainingSessionService.trainingPlan)
            assertExerciseState(
                expectedExerciseId = trainingExercises.first().id,
                trainingSessionState = trainingSessionService.trainingSessionState.value
            )
            assertTrue(recordedEvents.any { it is SessionEvent.SessionStarted })
            assertTrue(recordedEvents.any { it is SessionEvent.ExerciseStarted })
        }

    @Test
    fun `startTraining with a new plan replaces the active session state`() = runTest(scheduler) {
        // given
        val secondExercise = createTrainingExercise(name = "Second Plan Exercise", sets = 1)
        val secondPlan = createTrainingPlan(listOf(secondExercise))
        trainingSessionService.startTraining(trainingPlan)

        // when
        trainingSessionService.startTraining(secondPlan)

        // then
        assertEquals(secondPlan, trainingSessionService.trainingPlan)
        assertExerciseState(
            expectedExerciseId = secondExercise.id,
            trainingSessionState = trainingSessionService.trainingSessionState.value
        )
    }

    @Test
    fun `exercise action and command wrappers delegate to active TrainingSession`() =
        runTest(scheduler) {
            // given: isometric exercise with 1 set so timer and exercise commands can be verified
            val isometricExercise =
                TrainingExercise(
                    id = TrainingExerciseId.create(),
                    repetitions = 10,
                    sets = 1,
                    restTime = 30.seconds,
                    time = 20.seconds,
                    exercise = createDummyExercise("Plank")
                )
            val plan = createTrainingPlan(listOf(isometricExercise))
            trainingSessionService.startTraining(plan)

            // when: delegate reps, weight, holdTime, timer start/reset, add/remove extra set, and handle
            trainingSessionService.changeReps(15)
            trainingSessionService.changeWeight(65.5.kg)
            trainingSessionService.updateHoldTime(35.seconds)
            trainingSessionService.startTimer()
            val runningState =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.ExerciseState
            assertEquals(TimerState.Running(35.seconds), runningState.timerState)
            trainingSessionService.resetTimer()
            trainingSessionService.addExtraSet()
            val stateAfterAdd =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.ExerciseState
            assertEquals(2, stateAfterAdd.progress.currentExerciseTotalSets)
            trainingSessionService.removeExtraSet()
            trainingSessionService.handle(SessionCommand.Exercise.UpdateReps(18))

            // then
            val exerciseState =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.ExerciseState
            assertEquals(18, exerciseState.sessionExercise.currentConfig.reps)
            assertEquals(65.5.kg, exerciseState.sessionExercise.currentConfig.weight!!)
            assertEquals(35.seconds, exerciseState.sessionExercise.currentConfig.holdTime)
            assertEquals(TimerState.Ready(35.seconds), exerciseState.timerState)
            assertEquals(1, exerciseState.progress.currentExerciseTotalSets)
        }

    @Test
    fun `rest, summary, complete, skip, and endEarly wrappers delegate to active session`() =
        runTest(scheduler) {
            // given: 1 exercise with 2 sets
            val exercise = createTrainingExercise(sets = 2, restTime = 30.seconds)
            val plan = createTrainingPlan(listOf(exercise))
            trainingSessionService.startTraining(plan)

            // when: complete Set 1 -> enters RestTimeState, set feedback, and skip rest -> Set 2
            trainingSessionService.completed()
            trainingSessionService.setExerciseSetFeedback(SetEffort.HARD)
            val restState =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.RestTimeState
            assertEquals(SetEffort.HARD, restState.selectedFeedback)

            trainingSessionService.skip() // skip rest -> Set 2
            trainingSessionService.completed() // complete Set 2 -> SummaryState

            // when: update summary notes and RPE
            trainingSessionService.updateSessionNotes("Felt great")
            trainingSessionService.updateSessionFeedback(SessionRpe.HARD)
            val summaryState =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.SummaryState
            assertEquals("Felt great", summaryState.notes)
            assertEquals(SessionRpe.HARD, summaryState.selectedOverallRpe)

            // when: start a new session and call endEarly
            trainingSessionService.startTraining(plan)
            trainingSessionService.endEarly()
            assertEquals(
                TrainingSessionState.IdleState,
                trainingSessionService.trainingSessionState.value
            )
        }

    @Test
    fun `reaching summary state does not save statistics until finishWorkout`() =
        runTest(scheduler) {
            val exercise = createTrainingExercise(sets = 1)
            val plan = createTrainingPlan(listOf(exercise))
            trainingSessionService.startTraining(plan)

            trainingSessionService.completed()

            assertTrue(
                trainingSessionService.trainingSessionState.value
                    is TrainingSessionState.SummaryState
            )
            assertEquals(0, completedStatistics.size)
        }

    @Test
    fun `finishWorkout saves final statistics with rpe and notes once and resets to IdleState`() =
        runTest(scheduler) {
            val exercise = createTrainingExercise(sets = 1)
            val plan = createTrainingPlan(listOf(exercise))
            trainingSessionService.startTraining(plan)
            trainingSessionService.completed()
            val summaryState =
                trainingSessionService.trainingSessionState.value
                    as TrainingSessionState.SummaryState
            val statsId = summaryState.statistics.id

            trainingSessionService.updateSessionFeedback(SessionRpe.VERY_HARD)
            trainingSessionService.updateSessionNotes("Challenging workout")
            trainingSessionService.finishWorkout()

            assertEquals(1, completedStatistics.size)
            val savedStats = completedStatistics.first()
            assertEquals(statsId, savedStats.id)
            assertEquals(SessionRpe.VERY_HARD, savedStats.rpe)
            assertEquals("Challenging workout", savedStats.note)
            assertEquals(
                TrainingSessionState.IdleState,
                trainingSessionService.trainingSessionState.value
            )
            assertNull(trainingSessionService.trainingPlan)
        }

    @Test
    fun `finishWorkout does not resurrect persisted snapshot after clear`() = runTest(scheduler) {
        val repo = FakeActiveSessionRepository()
        val service = createServiceWithRepo(repo)
        val plan = createTrainingPlan(listOf(createTrainingExercise(sets = 1)))

        service.startTraining(plan)
        service.completed()
        service.updateSessionNotes("Final note")
        service.finishWorkout()

        assertNull(repo.stored)
        assertEquals(0, repo.saveCallsAfterClear)
    }

    @Test
    fun `startTraining cancels pending initialResume so stale snapshot cannot clobber it`() =
        runTest(scheduler) {
            val loadGate = CompletableDeferred<Unit>()
            val oldPlan = createTrainingPlan(listOf(createTrainingExercise(sets = 1)))
            val newPlan = createTrainingPlan(listOf(createTrainingExercise(sets = 2)))
            val repo =
                object : ActiveSessionRepository {
                    override suspend fun load(): ActiveSessionSnapshot? {
                        loadGate.await()
                        return createSummarySnapshot(oldPlan)
                    }

                    override suspend fun save(snapshot: ActiveSessionSnapshot) = Unit

                    override suspend fun clear() = Unit
                }
            val service = createServiceWithRepo(repo)

            val resumeDeferred = async { service.awaitActiveSession() }
            scheduler.runCurrent()

            service.startTraining(newPlan)
            loadGate.complete(Unit)
            scheduler.runCurrent()

            assertEquals(newPlan.id, resumeDeferred.await())
            assertEquals(newPlan.id, service.activeTrainingPlanId)
            service.endEarly()
        }

    @Test
    fun `resuming SummaryState preserves summary and saves once on finishWorkout`() =
        runTest(scheduler) {
            val plan = createTrainingPlan(listOf(createTrainingExercise(sets = 1)))
            val repo = FakeActiveSessionRepository()
            repo.stored = createSummarySnapshot(plan)
            val service = createServiceWithRepo(repo)

            service.awaitActiveSession()

            assertTrue(
                service.trainingSessionState.value is TrainingSessionState.SummaryState
            )
            assertEquals(0, completedStatistics.size)

            service.finishWorkout()
            assertEquals(1, completedStatistics.size)
            assertNull(repo.stored)
        }

    private fun createServiceWithRepo(repo: ActiveSessionRepository): TrainingSessionService =
        TrainingSessionService(
            sessionCompletedListener = sessionCompletedListener,
            timeProvider = timeProvider,
            timerFactory =
            TimerFactory(
                timeProvider = timeProvider,
                tickDelay = 1.seconds,
                timerDispatcher = testDispatcher
            ),
            trainingSetsStrategy = trainingSetsPolicy,
            backgroundDispatcher = UnconfinedTestDispatcher(scheduler),
            ioDispatcher = UnconfinedTestDispatcher(scheduler),
            sessionStatisticsRecorder = SessionStatisticsRecorder { recordedEvents.add(it) },
            backgroundSessionExecutor =
            object : BackgroundSessionExecutor {
                override fun startExecution() = Unit

                override fun stopExecution() = Unit
            },
            activeSessionRepository = repo
        )

    private fun createSummarySnapshot(plan: TrainingPlan): ActiveSessionSnapshot {
        val exId = TrainingExerciseId.create()
        val snapshot =
            TrainingExerciseSnapshot(
                id = exId,
                name = "Squat",
                description = "",
                categories = emptySet(),
                plannedConfig = SessionExerciseConfiguration(reps = 5),
                plannedSets = 1
            )
        val sessionExercise =
            SessionExercise(
                snapshot = snapshot,
                currentConfig = SessionExerciseConfiguration(reps = 5),
                restTime = 30.seconds
            )
        return ActiveSessionSnapshot(
            trainingPlanId = plan.id,
            updatedAtEpochMillis = timeProvider.currentInstant().toEpochMilliseconds(),
            phase = PersistedPhase.Summary(selectedOverallRpe = null, notes = ""),
            queue =
            PersistedQueue(
                activeExercise = sessionExercise,
                remainingExercises = emptyList(),
                totalSetsByExercise = mapOf(exId to 1)
            ),
            metrics =
            PersistedMetricsAccumulator(
                statisticsId = TrainingStatisticsId.create(),
                trainingPlanId = plan.id,
                sessionDate = timeProvider.currentInstant(),
                startElapsed = 0.seconds,
                startWallClockMillis = timeProvider.currentInstant().toEpochMilliseconds(),
                stopElapsed = 60.seconds,
                stopWallClockMillis =
                timeProvider.currentInstant().toEpochMilliseconds() + 60_000L
            )
        )
    }

    private class FakeActiveSessionRepository : ActiveSessionRepository {
        var stored: ActiveSessionSnapshot? = null
        var cleared = false
        var saveCallsAfterClear = 0

        override suspend fun load(): ActiveSessionSnapshot? = stored

        override suspend fun save(snapshot: ActiveSessionSnapshot) {
            if (cleared) saveCallsAfterClear++
            stored = snapshot
        }

        override suspend fun clear() {
            cleared = true
            stored = null
        }
    }
}
