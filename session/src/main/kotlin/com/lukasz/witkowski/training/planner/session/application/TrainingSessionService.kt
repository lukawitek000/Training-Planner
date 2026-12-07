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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class RehydrationResult(
    val trainingPlanId: TrainingPlanId,
    val wasRehydratedFromDisk: Boolean,
    val restoredFromExpiredRest: Boolean
)

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions")
class TrainingSessionService internal constructor(
    private val sessionCompletedListener: SessionCompletedListener = SessionCompletedListener.NoOp,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val timerFactory: TimerFactory = TimerFactory(timeProvider = timeProvider),
    private val trainingSetsStrategy: TrainingSetsPolicy = StraightSetsPolicy(),
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
    private var currentSessionScope: CoroutineScope? = null
    private var eagerSaveJob: Job? = null
    private val rehydrationMutex = Mutex()
    private val persistMutex = Mutex()
    private val sessionGeneration = AtomicLong(0L)
    private val persistRequests = Channel<Long>(Channel.CONFLATED)

    @Volatile
    private var summaryPersisted = false

    private val activeSession = MutableStateFlow<TrainingSession?>(null)
    private lateinit var trainingSession: TrainingSession

    init {
        serviceScope.launch(ioDispatcher) {
            for (requestedGen in persistRequests) {
                persistIfCurrentGeneration(requestedGen)
            }
        }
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

    var trainingPlan: TrainingPlan? = null
        private set

    var activeTrainingPlanId: TrainingPlanId? = null
        private set

    val hasActiveSession: Boolean
        get() = activeSession.value != null

    suspend fun ensureRehydrated(): TrainingPlanId? = ensureRehydratedWithDetails()?.trainingPlanId

    suspend fun ensureRehydratedWithDetails(): RehydrationResult? {
        if (hasActiveSession) {
            return activeTrainingPlanId?.let {
                RehydrationResult(
                    trainingPlanId = it,
                    wasRehydratedFromDisk = false,
                    restoredFromExpiredRest = false
                )
            }
        }
        return rehydrationMutex.withLock {
            if (hasActiveSession) {
                return@withLock activeTrainingPlanId?.let {
                    RehydrationResult(
                        trainingPlanId = it,
                        wasRehydratedFromDisk = false,
                        restoredFromExpiredRest = false
                    )
                }
            }
            val genBeforeLoad = sessionGeneration.get()
            val snapshot =
                withContext(ioDispatcher) {
                    activeSessionRepository.load()
                } ?: return@withLock null

            if (sessionGeneration.get() != genBeforeLoad || hasActiveSession) {
                return@withLock activeTrainingPlanId?.let {
                    RehydrationResult(
                        trainingPlanId = it,
                        wasRehydratedFromDisk = false,
                        restoredFromExpiredRest = false
                    )
                }
            }

            val newGen = sessionGeneration.incrementAndGet()
            summaryPersisted = snapshot.summaryPersisted
            val restoredFromExpiredRest = snapshot.isExpiredRest(timeProvider)

            currentSessionScope?.cancel()
            val newSessionScope =
                CoroutineScope(
                    SupervisorJob(serviceScope.coroutineContext.job) + backgroundDispatcher
                )
            currentSessionScope = newSessionScope
            eagerSaveJob = null
            activeTrainingPlanId = snapshot.trainingPlanId

            trainingSession =
                TrainingSessionFactory.restore(
                    snapshot = snapshot,
                    statisticsRecorder = sessionStatisticsRecorder,
                    timeProvider = timeProvider,
                    timerFactory = timerFactory,
                    scope = newSessionScope,
                    onStateMutated = ::persistActiveSessionAsync
                )
            activeSession.value = trainingSession
            val skipEagerSave =
                snapshot.phase is PersistedPhase.Summary && snapshot.summaryPersisted
            if (!skipEagerSave) {
                observeSummaryEagerSave(trainingSession, newSessionScope, newGen)
            }
            backgroundSessionExecutor.startExecution()
            trainingSessionState.first { it !is TrainingSessionState.IdleState }
            if (restoredFromExpiredRest) {
                withTimeoutOrNull(REST_AUTO_ADVANCE_TIMEOUT_MS) {
                    trainingSessionState.first {
                        it is TrainingSessionState.ExerciseState ||
                            it is TrainingSessionState.SummaryState
                    }
                }
            }
            RehydrationResult(
                trainingPlanId = snapshot.trainingPlanId,
                wasRehydratedFromDisk = true,
                restoredFromExpiredRest = restoredFromExpiredRest
            )
        }
    }

    fun startTraining(trainingPlan: TrainingPlan) {
        val newGen = sessionGeneration.incrementAndGet()
        summaryPersisted = false
        currentSessionScope?.cancel()
        val newSessionScope =
            CoroutineScope(
                SupervisorJob(serviceScope.coroutineContext.job) + backgroundDispatcher
            )
        currentSessionScope = newSessionScope

        eagerSaveJob = null
        this.trainingPlan = trainingPlan
        this.activeTrainingPlanId = trainingPlan.id

        trainingSession =
            TrainingSessionFactory.create(
                trainingPlan = trainingPlan,
                policy = trainingSetsStrategy,
                statisticsRecorder = sessionStatisticsRecorder,
                timeProvider = timeProvider,
                timerFactory = timerFactory,
                scope = newSessionScope,
                onStateMutated = ::persistActiveSessionAsync
            )
        activeSession.value = trainingSession
        observeSummaryEagerSave(trainingSession, newSessionScope, newGen)

        trainingSession.start()
        backgroundSessionExecutor.startExecution()
    }

    fun finishWorkout() {
        val session = activeSession.value ?: return
        val summaryState = session.state.value as? TrainingSessionState.SummaryState
        val statistics = summaryState?.statistics ?: return
        val rpe = summaryState.selectedOverallRpe
        val note = summaryState.notes.ifBlank { null }
        val alreadySaved = summaryPersisted
        val pendingEagerSaveJob = eagerSaveJob

        val clearedGen = sessionGeneration.incrementAndGet()
        currentSessionScope?.cancel()
        currentSessionScope = null
        eagerSaveJob = null
        activeSession.value = null
        this.trainingPlan = null
        this.activeTrainingPlanId = null
        summaryPersisted = false

        session.complete()
        backgroundSessionExecutor.stopExecution()

        serviceScope.launch(ioDispatcher) {
            if (pendingEagerSaveJob != null) {
                pendingEagerSaveJob.join()
            } else if (!alreadySaved) {
                sessionCompletedListener.onSessionCompleted(statistics)
            }
            sessionCompletedListener.onSessionMetadataUpdated(
                id = statistics.id,
                rpe = rpe,
                note = note
            )
            persistMutex.withLock {
                if (sessionGeneration.get() == clearedGen) {
                    activeSessionRepository.clear()
                }
            }
        }
    }

    fun skip() {
        requireActiveSession().skip()
    }

    fun completed() {
        requireActiveSession().complete()
    }

    fun changeReps(newReps: Int) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateReps(newReps))
    }

    fun changeWeight(weight: Weight) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateWeight(weight))
    }

    fun addExtraSet() {
        requireActiveSession().addExtraSet()
    }

    fun removeExtraSet() {
        requireActiveSession().removeExtraSet()
    }

    fun setExerciseSetFeedback(effort: SetEffort) {
        requireActiveSession().handle(SessionCommand.RestTime.UpdateFeedback(effort))
    }

    fun updateHoldTime(time: Duration) {
        requireActiveSession().handle(SessionCommand.Exercise.UpdateHoldDuration(time))
    }

    fun startTimer() {
        requireActiveSession().handle(SessionCommand.Exercise.StartTimer)
    }

    fun resetTimer() {
        requireActiveSession().handle(SessionCommand.Exercise.ResetTimer)
    }

    fun updateSessionNotes(notes: String) {
        requireActiveSession().handle(SessionCommand.Summary.UpdateNotes(notes))
    }

    fun updateSessionFeedback(rpe: SessionRpe) {
        requireActiveSession().handle(SessionCommand.Summary.UpdateOverallRpe(rpe))
    }

    fun endEarly() {
        val session = requireActiveSession()
        val clearedGen = sessionGeneration.incrementAndGet()
        session.endEarly()
        backgroundSessionExecutor.stopExecution()
        currentSessionScope?.cancel()
        currentSessionScope = null
        eagerSaveJob = null
        activeSession.value = null
        this.trainingPlan = null
        this.activeTrainingPlanId = null
        summaryPersisted = false
        serviceScope.launch(ioDispatcher) {
            persistMutex.withLock {
                if (sessionGeneration.get() == clearedGen) {
                    activeSessionRepository.clear()
                }
            }
        }
    }

    fun handle(command: SessionCommand) {
        requireActiveSession().handle(command)
    }

    suspend fun flushActiveSessionSnapshot() {
        val requestedGen = sessionGeneration.get()
        withContext(ioDispatcher) {
            persistIfCurrentGeneration(requestedGen)
        }
    }

    private fun observeSummaryEagerSave(
        session: TrainingSession,
        scope: CoroutineScope,
        sessionGen: Long
    ) {
        session.state
            .filterIsInstance<TrainingSessionState.SummaryState>()
            .take(1)
            .onEach { summaryState ->
                eagerSaveJob =
                    serviceScope.launch(ioDispatcher) {
                        sessionCompletedListener.onSessionCompleted(summaryState.statistics)
                        if (sessionGeneration.get() == sessionGen) {
                            summaryPersisted = true
                            persistRequests.trySend(sessionGen)
                        }
                    }
            }
            .launchIn(scope)
    }

    private fun persistActiveSessionAsync() {
        persistRequests.trySend(sessionGeneration.get())
    }

    private suspend fun persistIfCurrentGeneration(requestedGen: Long) {
        persistMutex.withLock {
            if (sessionGeneration.get() != requestedGen) return@withLock
            val session = activeSession.value ?: return@withLock
            val snapshot =
                session.exportSnapshot(
                    nowEpochMillis = timeProvider.currentInstant().toEpochMilliseconds(),
                    summaryPersisted = summaryPersisted
                ) ?: return@withLock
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
    }
}
