package com.lukasz.witkowski.training.planner.session.application

import com.lukasz.witkowski.training.planner.session.domain.SessionCompletedListener
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.session.SessionCommand
import com.lukasz.witkowski.training.planner.session.domain.session.StraightSetsPolicy
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSession
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionFactory
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSetsPolicy
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.time.computeSafeElapsedMillis
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import com.lukasz.witkowski.training.planner.shared.utils.Weight
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlan
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class ActiveSessionResumeResult(
    val trainingPlanId: TrainingPlanId,
    val wasResumedFromDisk: Boolean,
    val resumedFromExpiredRest: Boolean
)

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions")
class TrainingSessionService internal constructor(
    private val sessionCompletedListener: SessionCompletedListener = SessionCompletedListener.NoOp,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val timerFactory: TimerFactory = TimerFactory(timeProvider = timeProvider),
    private val trainingSetsStrategy: TrainingSetsPolicy = StraightSetsPolicy(),
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val sessionStatisticsRecorder: SessionStatisticsRecorder? = null,
    private val backgroundSessionExecutor: BackgroundSessionExecutor,
    private val activeSessionRepository: ActiveSessionRepository = ActiveSessionRepository.NoOp
) {
    constructor(
        sessionCompletedListener: SessionCompletedListener = SessionCompletedListener.NoOp,
        timeProvider: TimeProvider = SystemTimeProvider(),
        timerFactory: TimerFactory = TimerFactory(timeProvider = timeProvider),
        trainingSetsStrategy: TrainingSetsPolicy = StraightSetsPolicy(),
        backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
        sessionStatisticsRecorder: SessionStatisticsRecorder? = null,
        backgroundSessionExecutor: BackgroundSessionExecutor
    ) : this(
        sessionCompletedListener = sessionCompletedListener,
        timeProvider = timeProvider,
        timerFactory = timerFactory,
        trainingSetsStrategy = trainingSetsStrategy,
        backgroundDispatcher = backgroundDispatcher,
        ioDispatcher = ioDispatcher,
        sessionStatisticsRecorder = sessionStatisticsRecorder,
        backgroundSessionExecutor = backgroundSessionExecutor,
        activeSessionRepository = ActiveSessionRepository.NoOp
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
    private val persistenceDispatcher: CoroutineDispatcher = ioDispatcher
    private var currentSessionScope: CoroutineScope? = null
    private var debounceSaveJob: Job? = null
    private val lastRestAlertShownToken = AtomicLong(0L)

    private val activeSession = MutableStateFlow<TrainingSession?>(null)
    private lateinit var trainingSession: TrainingSession

    private val initialResume: Deferred<ActiveSessionResumeResult?> =
        serviceScope.async(persistenceDispatcher, start = CoroutineStart.LAZY) {
            resumeFromDiskIfPresent()
        }

    val trainingSessionState: StateFlow<TrainingSessionState> =
        activeSession
            .flatMapLatest { session ->
                session?.state ?: flowOf(TrainingSessionState.IdleState)
            }.stateIn(
                scope = serviceScope,
                started = SharingStarted.Eagerly,
                initialValue = TrainingSessionState.IdleState
            )

    @Volatile
    var trainingPlan: TrainingPlan? = null
        private set

    @Volatile
    var activeTrainingPlanId: TrainingPlanId? = null
        private set

    val hasActiveSession: Boolean
        get() = activeSession.value != null

    suspend fun awaitActiveSession(): TrainingPlanId? = awaitActiveSessionDetails()?.trainingPlanId

    suspend fun awaitActiveSessionDetails(): ActiveSessionResumeResult? {
        if (hasActiveSession) {
            return activeTrainingPlanId?.let {
                ActiveSessionResumeResult(
                    trainingPlanId = it,
                    wasResumedFromDisk = false,
                    resumedFromExpiredRest = false
                )
            }
        }
        val resumed =
            runCatching { initialResume.await() }
                .getOrNull()
        if (resumed != null && hasActiveSession) {
            return resumed
        }
        return activeTrainingPlanId?.takeIf { hasActiveSession }?.let {
            ActiveSessionResumeResult(
                trainingPlanId = it,
                wasResumedFromDisk = false,
                resumedFromExpiredRest = false
            )
        }
    }

    suspend fun startTraining(trainingPlan: TrainingPlan) {
        initialResume.cancel()
        debounceSaveJob?.cancel()
        debounceSaveJob = null
        lastRestAlertShownToken.set(0L)

        currentSessionScope?.cancel()
        val newSessionScope =
            CoroutineScope(
                SupervisorJob(serviceScope.coroutineContext.job) + backgroundDispatcher
            )
        currentSessionScope = newSessionScope
        this.trainingPlan = trainingPlan
        this.activeTrainingPlanId = trainingPlan.id

        val session =
            TrainingSessionFactory.create(
                trainingPlan = trainingPlan,
                policy = trainingSetsStrategy,
                statisticsRecorder = sessionStatisticsRecorder,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = newSessionScope,
                onStateMutated = ::persistOnAutoFinish
            )
        trainingSession = session
        activeSession.value = session

        session.start()
        backgroundSessionExecutor.startExecution()
        saveActiveSnapshot(session)
    }

    suspend fun completed() {
        val session = requireActiveSession()
        session.complete()
        saveActiveSnapshot(session)
    }

    suspend fun skip() {
        val session = requireActiveSession()
        session.skip()
        saveActiveSnapshot(session)
    }

    suspend fun addExtraSet() {
        val session = requireActiveSession()
        session.addExtraSet()
        saveActiveSnapshot(session)
    }

    suspend fun removeExtraSet() {
        val session = requireActiveSession()
        session.removeExtraSet()
        saveActiveSnapshot(session)
    }

    suspend fun startTimer() {
        val session = requireActiveSession()
        session.handle(SessionCommand.Exercise.StartTimer)
        saveActiveSnapshot(session)
    }

    suspend fun resetTimer() {
        val session = requireActiveSession()
        session.handle(SessionCommand.Exercise.ResetTimer)
        saveActiveSnapshot(session)
    }

    fun changeReps(newReps: Int) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateReps(newReps))
        scheduleDebouncedSave()
    }

    fun changeWeight(weight: Weight) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateWeight(weight))
        scheduleDebouncedSave()
    }

    fun setExerciseSetFeedback(effort: SetEffort) {
        requireActiveSession().handle(SessionCommand.RestTime.UpdateFeedback(effort))
        scheduleDebouncedSave()
    }

    fun updateHoldTime(time: Duration) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateHoldDuration(time))
        scheduleDebouncedSave()
    }

    fun updateSessionNotes(notes: String) {
        requireActiveSession().handle(SessionCommand.Summary.UpdateNotes(notes))
        scheduleDebouncedSave()
    }

    fun updateSessionFeedback(rpe: SessionRpe) {
        requireActiveSession().handle(SessionCommand.Summary.UpdateOverallRpe(rpe))
        scheduleDebouncedSave()
    }

    fun handle(command: SessionCommand) {
        requireActiveSession().handle(command)
        scheduleDebouncedSave()
    }

    suspend fun flushPendingEdits() {
        val session = activeSession.value ?: return
        if (debounceSaveJob?.isActive == true) {
            saveActiveSnapshot(session)
        }
    }

    suspend fun finishWorkout() {
        val session = activeSession.value ?: return
        val summaryState = session.state.value as? TrainingSessionState.SummaryState ?: return
        val finalStatistics =
            summaryState.statistics.copy(
                rpe = summaryState.selectedOverallRpe,
                note = summaryState.notes.ifBlank { null }
            )

        debounceSaveJob?.cancel()
        debounceSaveJob = null
        lastRestAlertShownToken.set(0L)
        currentSessionScope?.cancel()
        currentSessionScope = null
        activeSession.value = null
        this.trainingPlan = null
        this.activeTrainingPlanId = null

        session.complete()
        backgroundSessionExecutor.stopExecution()

        withContext(persistenceDispatcher) {
            sessionCompletedListener.onSessionCompleted(finalStatistics)
            activeSessionRepository.clear()
        }
    }

    suspend fun endEarly() {
        val session = requireActiveSession()
        debounceSaveJob?.cancel()
        debounceSaveJob = null
        lastRestAlertShownToken.set(0L)
        currentSessionScope?.cancel()
        currentSessionScope = null
        activeSession.value = null
        this.trainingPlan = null
        this.activeTrainingPlanId = null

        session.endEarly()
        backgroundSessionExecutor.stopExecution()

        withContext(persistenceDispatcher) {
            activeSessionRepository.clear()
        }
    }

    fun tryClaimRestFinishedAlert(): Boolean {
        val token = activeSession.value?.naturalRestCompletedToken ?: return false
        while (true) {
            val claimed = lastRestAlertShownToken.get()
            if (token <= claimed) return false
            if (lastRestAlertShownToken.compareAndSet(claimed, token)) return true
        }
    }

    private suspend fun resumeFromDiskIfPresent(): ActiveSessionResumeResult? {
        if (hasActiveSession) return null
        val snapshot = activeSessionRepository.load() ?: return null
        if (hasActiveSession) return null

        val resumedFromExpiredRest = snapshot.isExpiredRest(timeProvider)
        lastRestAlertShownToken.set(0L)

        currentSessionScope?.cancel()
        val newSessionScope =
            CoroutineScope(
                SupervisorJob(serviceScope.coroutineContext.job) + backgroundDispatcher
            )
        currentSessionScope = newSessionScope
        activeTrainingPlanId = snapshot.trainingPlanId

        val restoredSession =
            TrainingSessionFactory.restore(
                snapshot = snapshot,
                statisticsRecorder = sessionStatisticsRecorder,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = newSessionScope,
                onStateMutated = ::persistOnAutoFinish
            )
        trainingSession = restoredSession
        activeSession.value = restoredSession

        backgroundSessionExecutor.startExecution()
        trainingSessionState.first { it !is TrainingSessionState.IdleState }
        if (resumedFromExpiredRest) {
            withTimeoutOrNull(REST_AUTO_ADVANCE_TIMEOUT_MS) {
                trainingSessionState.first {
                    it is TrainingSessionState.ExerciseState ||
                        it is TrainingSessionState.SummaryState
                }
            }
            val updatedSnapshot =
                restoredSession.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
            if (updatedSnapshot != null && activeSession.value === restoredSession) {
                activeSessionRepository.save(updatedSnapshot)
            }
        }
        return ActiveSessionResumeResult(
            trainingPlanId = snapshot.trainingPlanId,
            wasResumedFromDisk = true,
            resumedFromExpiredRest = resumedFromExpiredRest
        )
    }

    private suspend fun saveActiveSnapshot(session: TrainingSession) {
        debounceSaveJob?.cancel()
        debounceSaveJob = null
        withContext(persistenceDispatcher) {
            if (activeSession.value !== session) return@withContext
            val snapshot =
                session.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
                    ?: return@withContext
            activeSessionRepository.save(snapshot)
        }
    }

    private fun scheduleDebouncedSave() {
        val session = activeSession.value ?: return
        debounceSaveJob?.cancel()
        debounceSaveJob =
            serviceScope.launch(persistenceDispatcher) {
                delay(EDIT_SAVE_DEBOUNCE_MS)
                if (activeSession.value !== session) return@launch
                val snapshot =
                    session.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
                        ?: return@launch
                activeSessionRepository.save(snapshot)
            }
    }

    private fun persistOnAutoFinish() {
        val session = activeSession.value ?: return
        serviceScope.launch(persistenceDispatcher) {
            if (activeSession.value !== session) return@launch
            val snapshot =
                session.exportSnapshot(timeProvider.currentInstant().toEpochMilliseconds())
                    ?: return@launch
            activeSessionRepository.save(snapshot)
        }
    }

    private fun ActiveSessionSnapshot.isExpiredRest(timeProvider: TimeProvider): Boolean {
        val restPhase = phase as? PersistedPhase.RestTime ?: return false
        return when (restPhase.timer.status) {
            TimerAnchorStatus.FINISHED -> true
            TimerAnchorStatus.RUNNING -> {
                val elapsedMs =
                    computeSafeElapsedMillis(
                        startElapsedMillis = restPhase.timer.startedElapsedMillis,
                        startWallClockMillis = restPhase.timer.startedWallClockMillis,
                        nowElapsedMillis = timeProvider.elapsedTimeMillis(),
                        nowWallClockMillis = timeProvider.currentInstant().toEpochMilliseconds()
                    )
                elapsedMs >= restPhase.timer.initialDuration.inWholeMilliseconds
            }
            else -> false
        }
    }

    private fun requireActiveSession(): TrainingSession {
        check(::trainingSession.isInitialized && activeSession.value != null) {
            "Training session has not been started or was stopped"
        }
        return trainingSession
    }

    private companion object {
        const val REST_AUTO_ADVANCE_TIMEOUT_MS = 2_000L
        const val EDIT_SAVE_DEBOUNCE_MS = 400L
    }
}
