package com.lukasz.witkowski.training.planner.session.infrastructure.db

import android.content.Context
import androidx.room3.Room
import androidx.test.core.app.ApplicationProvider
import com.lukasz.witkowski.training.planner.session.createSessionExercise
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatisticsId
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedQueue
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedTimerAnchor
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.shared.time.TestTimeProvider
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomActiveSessionRepositoryTest {
    private lateinit var database: ActiveSessionDatabase
    private lateinit var dao: ActiveSessionDao
    private lateinit var timeProvider: TestTimeProvider
    private lateinit var repository: RoomActiveSessionRepository

    @BeforeTest
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        database =
            Room.inMemoryDatabaseBuilder(context, ActiveSessionDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        dao = database.activeSessionDao()
        timeProvider = TestTimeProvider()
        repository =
            RoomActiveSessionRepository(activeSessionDao = dao, timeProvider = timeProvider)
    }

    @AfterTest
    fun tearDown() {
        database.close()
    }

    @Test
    fun `saves and loads active session snapshot`() = runTest {
        val snapshot =
            createSnapshot(
                updatedAtEpochMillis = timeProvider.currentInstant().toEpochMilliseconds()
            )

        repository.save(snapshot)
        val loaded = repository.load()

        assertEquals(snapshot, loaded)
    }

    @Test
    fun `clear removes saved snapshot`() = runTest {
        val snapshot =
            createSnapshot(
                updatedAtEpochMillis = timeProvider.currentInstant().toEpochMilliseconds()
            )
        repository.save(snapshot)

        repository.clear()

        assertNull(repository.load())
    }

    @Test
    fun `evicts stale snapshot older than TTL`() = runTest {
        val savedAt = timeProvider.currentInstant().toEpochMilliseconds()
        repository.save(createSnapshot(updatedAtEpochMillis = savedAt))

        timeProvider.advanceBy(25.hours)

        assertNull(repository.load())
        assertNull(dao.get())
    }

    @Test
    fun `does not evict Summary snapshot older than TTL`() = runTest {
        val savedAt = timeProvider.currentInstant().toEpochMilliseconds()
        val summarySnapshot =
            createSnapshot(updatedAtEpochMillis = savedAt).copy(
                phase = PersistedPhase.Summary(selectedOverallRpe = null, notes = "Saved")
            )
        repository.save(summarySnapshot)

        timeProvider.advanceBy(25.hours)

        val loaded = repository.load()
        assertEquals(summarySnapshot.trainingPlanId, loaded?.trainingPlanId)
        assertEquals(summarySnapshot.phase, loaded?.phase)
    }

    @Test
    fun `evicts corrupt JSON payload and returns null`() = runTest {
        dao.upsert(
            ActiveSessionEntity(
                trainingPlanId = "plan-1",
                payloadJson = "{not-valid-json",
                updatedAtEpochMillis = timeProvider.currentInstant().toEpochMilliseconds()
            )
        )

        assertNull(repository.load())
        assertNull(dao.get())
    }

    private fun createSnapshot(updatedAtEpochMillis: Long): ActiveSessionSnapshot {
        val exercise = createSessionExercise(name = "Squat")
        val planId = TrainingPlanId.create()
        return ActiveSessionSnapshot(
            trainingPlanId = planId,
            updatedAtEpochMillis = updatedAtEpochMillis,
            phase =
            PersistedPhase.Exercise(
                activeExercise = exercise,
                timer =
                PersistedTimerAnchor(
                    status = TimerAnchorStatus.READY,
                    initialDuration = 45.seconds
                )
            ),
            queue =
            PersistedQueue(
                activeExercise = exercise,
                remainingExercises = emptyList(),
                totalSetsByExercise = mapOf(exercise.exerciseId to 3)
            ),
            metrics =
            PersistedMetricsAccumulator(
                statisticsId = TrainingStatisticsId.create(),
                trainingPlanId = planId,
                sessionDate = timeProvider.currentInstant(),
                startElapsed = timeProvider.elapsedTime(),
                startWallClockMillis = timeProvider.currentInstant().toEpochMilliseconds()
            )
        )
    }
}
