package com.lukasz.witkowski.training.planner.session.application

import com.lukasz.witkowski.training.planner.session.domain.SessionCompletedListener
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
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
    private val summarySaveMutex = Mutex()
    private val sessionLifecycleLock = Any()
    private val sessionGeneration = AtomicLong(0L)
    private val lastRestAlertShownToken = AtomicLong(0L)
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

    @Volatile
    var trainingPlan: TrainingPlan? = null
        private set

    @Volatile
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

            val restoredFromExpiredRest = snapshot.isExpiredRest(timeProvider)
            var earlyReturn: RehydrationResult? = null
            synchronized(sessionLifecycleLock) {
                if (sessionGeneration.get() != genBeforeLoad || hasActiveSession) {
                    earlyReturn =
                        activeTrainingPlanId?.let {
                            RehydrationResult(
                                trainingPlanId = it,
                                wasRehydratedFromDisk = false,
                                restoredFromExpiredRest = false
                            )
                        }
                    return@synchronized
                }

                val newGen = sessionGeneration.incrementAndGet()
                lastRestAlertShownToken.set(0L)
                summaryPersisted = snapshot.summaryPersisted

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
            }
            if (earlyReturn != null) return@withLock earlyReturn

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
        val startedSession =
            synchronized(sessionLifecycleLock) {
                val newGen = sessionGeneration.incrementAndGet()
                lastRestAlertShownToken.set(0L)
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

                val session =
                    TrainingSessionFactory.create(
                        trainingPlan = trainingPlan,
                        policy = trainingSetsStrategy,
                        statisticsRecorder = sessionStatisticsRecorder,
                        timeProvider = timeProvider,
                        timerFactory = timerFactory,
                        scope = newSessionScope,
                        onStateMutated = ::persistActiveSessionAsync
                    )
                trainingSession = session
                activeSession.value = session
                observeSummaryEagerSave(session, newSessionScope, newGen)
                session
            }
        startedSession.start()
        backgroundSessionExecutor.startExecution()
    }

    fun finishWorkout() {
        val (session, statistics, rpe, note, alreadySaved, pendingEagerSaveJob, clearedGen) =
            synchronized(sessionLifecycleLock) {
                val session = activeSession.value ?: return
                val summaryState =
                    session.state.value as? TrainingSessionState.SummaryState ?: return
                val statistics = summaryState.statistics
                val rpe = summaryState.selectedOverallRpe
                val note = summaryState.notes.ifBlank { null }
                val alreadySaved = summaryPersisted
                val pendingEagerSaveJob = eagerSaveJob

                val clearedGen = sessionGeneration.incrementAndGet()
                lastRestAlertShownToken.set(0L)
                currentSessionScope?.cancel()
                currentSessionScope = null
                eagerSaveJob = null
                activeSession.value = null
                this.trainingPlan = null
                this.activeTrainingPlanId = null
                summaryPersisted = false
                FinishParams(
                    session = session,
                    statistics = statistics,
                    rpe = rpe,
                    note = note,
                    alreadySaved = alreadySaved,
                    pendingEagerSaveJob = pendingEagerSaveJob,
                    clearedGen = clearedGen
                )
            }

        session.complete()
        backgroundSessionExecutor.stopExecution()

        serviceScope.launch(ioDispatcher) {
            pendingEagerSaveJob?.join()
            summarySaveMutex.withLock {
                if (!alreadySaved) {
                    sessionCompletedListener.onSessionCompleted(statistics)
                }
                sessionCompletedListener.onSessionMetadataUpdated(
                    id = statistics.id,
                    rpe = rpe,
                    note = note
                )
            }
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
        val (session, clearedGen) =
            synchronized(sessionLifecycleLock) {
                val session = requireActiveSession()
                val clearedGen = sessionGeneration.incrementAndGet()
                lastRestAlertShownToken.set(0L)
                currentSessionScope?.cancel()
                currentSessionScope = null
                eagerSaveJob = null
                activeSession.value = null
                this.trainingPlan = null
                this.activeTrainingPlanId = null
                summaryPersisted = false
                session to clearedGen
            }
        session.endEarly()
        backgroundSessionExecutor.stopExecution()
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

    fun tryClaimRestFinishedAlert(): Boolean {
        val token = activeSession.value?.naturalRestCompletedToken ?: return false
        while (true) {
            val claimed = lastRestAlertShownToken.get()
            if (token <= claimed) return false
            if (lastRestAlertShownToken.compareAndSet(claimed, token)) return true
        }
    }

    suspend fun awaitSummaryEagerSave() {
        eagerSaveJob?.join()
        summarySaveMutex.withLock { }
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
                        summarySaveMutex.withLock {
                            if (sessionGeneration.get() != sessionGen || summaryPersisted) {
                                return@withLock
                            }
                            sessionCompletedListener.onSessionCompleted(summaryState.statistics)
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

    private data class FinishParams(
        val session: TrainingSession,
        val statistics: TrainingStatistics,
        val rpe: SessionRpe?,
        val note: String?,
        val alreadySaved: Boolean,
        val pendingEagerSaveJob: Job?,
        val clearedGen: Long
    )

    private companion object {
        const val REST_AUTO_ADVANCE_TIMEOUT_MS = 2_000L
    }
}
