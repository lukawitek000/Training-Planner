package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.lukasz.witkowski.training.planner.session.application.ActiveSessionRepository
import com.lukasz.witkowski.training.planner.session.application.BackgroundSessionExecutor
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.createTrainingExercise
import com.lukasz.witkowski.training.planner.session.createTrainingPlan
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionFactory
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RestTimerAlarmReceiverTest {
    private val timeProvider = TestTimeProvider()
    private val notificationController: TrainingSessionNotificationController =
        mockk(relaxed = true)
    private lateinit var repository: InMemoryActiveSessionRepository
    private lateinit var service: TrainingSessionService
    private lateinit var context: Context

    @BeforeTest
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        repository = InMemoryActiveSessionRepository()
        service =
            TrainingSessionService(
                timeProvider = timeProvider,
                timerFactory = TimerFactory(timeProvider = timeProvider, tickDelay = 1.seconds),
                backgroundDispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO,
                backgroundSessionExecutor =
                object : BackgroundSessionExecutor {
                    override fun startExecution() = Unit

                    override fun stopExecution() = Unit
                },
                activeSessionRepository = repository
            )
    }

    @AfterTest
    fun tearDown() {
        if (service.hasActiveSession) {
            runBlocking { service.endEarly() }
        }
    }

    private fun createReceiver(): RestTimerAlarmReceiver = RestTimerAlarmReceiver().apply {
        trainingSessionServiceOverride = service
        notificationControllerOverride = notificationController
    }

    @Test
    fun `expired rest alarm auto-advances, flushes snapshot, and shows rest alert`(): Unit =
        runBlocking {
            val plan =
                createTrainingPlan(
                    listOf(createTrainingExercise(sets = 2, restTime = 30.seconds))
                )
            repository.stored = createPersistedRestSnapshot(plan)
            timeProvider.advanceBy(45.seconds)

            val receiver = createReceiver()
            receiver.onReceive(
                context,
                Intent(RestTimerAlarmScheduler.ACTION_REST_FINISHED).apply {
                    putExtra(RestTimerAlarmScheduler.EXTRA_NEXT_EXERCISE_NAME, "Bench Press")
                }
            )

            withTimeout(3_000L) {
                while (
                    repository.stored?.phase !is PersistedPhase.Exercise ||
                    service.trainingSessionState.value !is TrainingSessionState.ExerciseState
                ) {
                    delay(10L)
                }
            }

            assertIs<TrainingSessionState.ExerciseState>(service.trainingSessionState.value)
            verify(timeout = 3_000L, exactly = 1) {
                notificationController.showRestFinishedAlert("Bench Press")
            }
        }

    @Test
    fun `stale rest alarm in SummaryState does not fire rest finished alert`(): Unit = runBlocking {
        val plan = createTrainingPlan(listOf(createTrainingExercise(sets = 1)))
        runBlocking {
            service.startTraining(plan)
            service.completed()
        }
        withTimeout(3_000L) {
            while (service.trainingSessionState.value !is TrainingSessionState.SummaryState) {
                delay(10L)
            }
        }

        val receiver = createReceiver()
        receiver.onReceive(
            context,
            Intent(RestTimerAlarmScheduler.ACTION_REST_FINISHED).apply {
                putExtra(RestTimerAlarmScheduler.EXTRA_NEXT_EXERCISE_NAME, "Bench Press")
            }
        )

        delay(150L)
        verify(exactly = 0) { notificationController.showRestFinishedAlert(any()) }
    }

    @Test
    fun `cancels all notifications when no active session exists`(): Unit = runBlocking {
        repository.stored = null

        val receiver = createReceiver()
        receiver.onReceive(
            context,
            Intent(RestTimerAlarmScheduler.ACTION_REST_FINISHED).apply {
                putExtra(RestTimerAlarmScheduler.EXTRA_NEXT_EXERCISE_NAME, "Bench Press")
            }
        )

        verify(timeout = 3_000L, exactly = 1) { notificationController.cancelAll() }
        verify(exactly = 0) { notificationController.showRestFinishedAlert(any()) }
    }

    private fun createPersistedRestSnapshot(
        plan: com.lukasz.witkowski.training.planner.training.domain.TrainingPlan
    ): ActiveSessionSnapshot {
        val tempScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session =
            TrainingSessionFactory.create(
                trainingPlan = plan,
                timeProvider = timeProvider,
                timerFactory = TimerFactory(timeProvider = timeProvider),
                scope = tempScope
            )
        session.start()
        session.complete()
        val snapshot =
            session.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())!!
        session.endEarly()
        tempScope.cancel()
        return snapshot
    }

    private class InMemoryActiveSessionRepository : ActiveSessionRepository {
        @Volatile
        var stored: ActiveSessionSnapshot? = null

        override suspend fun load(): ActiveSessionSnapshot? = stored

        override suspend fun save(snapshot: ActiveSessionSnapshot) {
            stored = snapshot
        }

        override suspend fun clear() {
            stored = null
        }
    }
}
