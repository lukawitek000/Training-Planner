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
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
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
class TrainingNotificationActionReceiverTest {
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

    private fun createReceiver(): TrainingNotificationActionReceiver =
        TrainingNotificationActionReceiver().apply {
            trainingSessionServiceOverride = service
            notificationControllerOverride = notificationController
        }

    @Test
    fun `cold start COMPLETE action rehydrates settled state and advances to Rest`(): Unit =
        runBlocking {
            val plan =
                createTrainingPlan(
                    listOf(createTrainingExercise(sets = 2, restTime = 30.seconds))
                )
            repository.stored = createPersistedExerciseSnapshot(plan)

            val receiver = createReceiver()
            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.COMPLETE.intentAction)
            )

            withTimeout(3_000L) {
                while (service.trainingSessionState.value !is TrainingSessionState.RestTimeState) {
                    delay(10L)
                }
            }
            assertIs<TrainingSessionState.RestTimeState>(service.trainingSessionState.value)
            verify(atLeast = 1) { notificationController.cancelRestAlert() }
        }

    @Test
    fun `cold start START_TIMER and RESET_TIMER actions work on isometric exercise`(): Unit =
        runBlocking {
            val plan =
                createTrainingPlan(
                    listOf(createTrainingExercise(sets = 1).copy(time = 20.seconds))
                )
            repository.stored = createPersistedExerciseSnapshot(plan)

            val receiver = createReceiver()
            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.START_TIMER.intentAction)
            )

            withTimeout(3_000L) {
                while (
                    (service.trainingSessionState.value as? TrainingSessionState.ExerciseState)
                        ?.timerState !is TimerState.Running
                ) {
                    delay(10L)
                }
            }

            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.RESET_TIMER.intentAction)
            )

            withTimeout(3_000L) {
                while (
                    (service.trainingSessionState.value as? TrainingSessionState.ExerciseState)
                        ?.timerState !is TimerState.Ready
                ) {
                    delay(10L)
                }
            }
            val state = assertIs<TrainingSessionState.ExerciseState>(
                service.trainingSessionState.value
            )
            assertIs<TimerState.Ready>(state.timerState)
        }

    @Test
    fun `SKIP_REST is ignored during ExerciseState and skips when in RestTimeState`(): Unit =
        runBlocking {
            val plan =
                createTrainingPlan(
                    listOf(createTrainingExercise(sets = 2, restTime = 30.seconds))
                )
            repository.stored = createPersistedExerciseSnapshot(plan)

            val receiver = createReceiver()
            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.SKIP_REST.intentAction)
            )
            delay(150L)
            assertIs<TrainingSessionState.ExerciseState>(service.trainingSessionState.value)

            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.COMPLETE.intentAction)
            )
            withTimeout(3_000L) {
                while (service.trainingSessionState.value !is TrainingSessionState.RestTimeState) {
                    delay(10L)
                }
            }

            receiver.onReceive(
                context,
                Intent(TrainingNotificationAction.SKIP_REST.intentAction)
            )
            withTimeout(3_000L) {
                while (
                    service.trainingSessionState.value !is TrainingSessionState.ExerciseState
                ) {
                    delay(10L)
                }
            }
            assertIs<TrainingSessionState.ExerciseState>(service.trainingSessionState.value)
        }

    @Test
    fun `double-tap START_TIMER does not crash`(): Unit = runBlocking {
        val plan =
            createTrainingPlan(
                listOf(createTrainingExercise(sets = 1).copy(time = 20.seconds))
            )
        repository.stored = createPersistedExerciseSnapshot(plan)

        val receiver = createReceiver()
        val intent = Intent(TrainingNotificationAction.START_TIMER.intentAction)
        receiver.onReceive(context, intent)
        receiver.onReceive(context, intent)

        withTimeout(3_000L) {
            while (
                (service.trainingSessionState.value as? TrainingSessionState.ExerciseState)
                    ?.timerState !is TimerState.Running
            ) {
                delay(10L)
            }
        }
        val state = assertIs<TrainingSessionState.ExerciseState>(service.trainingSessionState.value)
        assertIs<TimerState.Running>(state.timerState)
    }

    private fun createPersistedExerciseSnapshot(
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
