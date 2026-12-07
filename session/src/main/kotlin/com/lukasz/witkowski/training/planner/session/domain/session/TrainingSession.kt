package com.lukasz.witkowski.training.planner.session.domain.session

import com.lukasz.witkowski.training.planner.session.domain.session.phases.IdlePhase
import com.lukasz.witkowski.training.planner.session.domain.session.phases.NextPhaseProvider
import com.lukasz.witkowski.training.planner.session.domain.session.phases.RestPhase
import com.lukasz.witkowski.training.planner.session.domain.session.phases.SessionPhase
import com.lukasz.witkowski.training.planner.session.domain.session.queue.ExerciseQueue
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.CompositeStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionEvent
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsRecorder
import com.lukasz.witkowski.training.planner.training.domain.TrainingExercise
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlan
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/**
 * Training session aggregate - controls state and progression of the training session.
 * Requires [TrainingPlan] with at least one [TrainingExercise].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions")
internal class TrainingSession(
    private val trainingPlanId: TrainingPlanId,
    private val exerciseQueue: ExerciseQueue,
    private val nextPhaseProvider: NextPhaseProvider,
    private val statisticsRecorder: SessionStatisticsRecorder = CompositeStatisticsRecorder(),
    scope: CoroutineScope,
    initialPhase: SessionPhase = IdlePhase,
    private val exportMetricsSnapshot: () -> SessionMetricsAccumulator? = { null },
    private val onStateMutated: (() -> Unit)? = null
) {
    private val stateLock = Any()
    private val currentPhase = MutableStateFlow(initialPhase)
    private val lastNaturalRestCompletedToken = AtomicLong(0L)

    val naturalRestCompletedToken: Long
        get() = lastNaturalRestCompletedToken.get()

    val state: StateFlow<TrainingSessionState> =
        currentPhase
            .flatMapLatest { phase ->
                combine(phase.state, exerciseQueue.progress) { phaseState, queueProgress ->
                    phaseState.toTrainingSessionState(queueProgress)
                }
            }.stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = TrainingSessionState.IdleState
            )

    init {
        currentPhase
            .flatMapLatest { it.hasAutoFinished }
            .filter { it }
            .onEach {
                if (currentPhase.value is RestPhase) {
                    lastNaturalRestCompletedToken.incrementAndGet()
                }
                complete()
            }
            .launchIn(scope)
    }

    fun start() {
        synchronized(stateLock) {
            if (currentPhase.value !is IdlePhase) return
            statisticsRecorder.onEvent(SessionEvent.SessionStarted(trainingPlanId))
            transitionToNextPhase()
        }
        onStateMutated?.invoke()
    }

    fun complete() {
        val event =
            synchronized(stateLock) {
                currentPhase.value.complete().also { onPhaseFinished(it) }
            }
        if (event != null && event !is SessionEvent.SummaryCompleted) {
            onStateMutated?.invoke()
        }
    }

    fun skip() {
        synchronized(stateLock) {
            onPhaseFinished(currentPhase.value.skip())
        }
        onStateMutated?.invoke()
    }

    fun endEarly() {
        synchronized(stateLock) {
            val event = currentPhase.value.endEarly() ?: return
            recordPhaseEvent(event)
            currentPhase.value.close()
            statisticsRecorder.onEvent(SessionEvent.SessionFinished)
            currentPhase.value = IdlePhase
        }
    }

    fun addExtraSet() {
        synchronized(stateLock) {
            val (exercise, newTotal) = exerciseQueue.addExtraSet()
            statisticsRecorder.onEvent(SessionEvent.ExtraSetAdded(exercise, newTotal))
        }
        onStateMutated?.invoke()
    }

    fun removeExtraSet() {
        val removed =
            synchronized(stateLock) {
                exerciseQueue.removeExtraSet()
            }
        if (removed) {
            onStateMutated?.invoke()
        }
    }

    fun handle(command: SessionCommand) {
        synchronized(stateLock) {
            currentPhase.value.handle(command)
        }
        onStateMutated?.invoke()
    }

    fun exportSnapshot(
        nowEpochMillis: Long,
        summaryPersisted: Boolean = false
    ): ActiveSessionSnapshot? = synchronized(stateLock) {
        val phaseSnapshot = currentPhase.value.exportSnapshot() ?: return@synchronized null
        val metricsSnapshot = exportMetricsSnapshot() ?: return@synchronized null
        ActiveSessionSnapshot(
            trainingPlanId = trainingPlanId,
            updatedAtEpochMillis = nowEpochMillis,
            phase = phaseSnapshot,
            queue = exerciseQueue.exportSnapshot(),
            metrics = metricsSnapshot.toPersisted(),
            summaryPersisted = summaryPersisted
        )
    }

    private fun onPhaseFinished(event: SessionEvent?) {
        if (event == null) return
        recordPhaseEvent(event)
        if (event !is SessionEvent.SummaryCompleted) {
            transitionToNextPhase()
        }
    }

    private fun recordPhaseEvent(event: SessionEvent) {
        if (event is SessionEvent.ExerciseCompleted) {
            exerciseQueue.updateConfigForRemaining(
                event.exercise.exerciseId,
                event.exercise.currentConfig
            )
        }
        statisticsRecorder.onEvent(event)
    }

    private fun transitionToNextPhase() {
        val nextPhase = nextPhaseProvider.nextPhase(currentPhase.value)
        transitionToPhase(nextPhase)
    }

    private fun transitionToPhase(nextPhase: SessionPhase) {
        currentPhase.value.close()
        nextPhase.start()?.let(statisticsRecorder::onEvent)
        currentPhase.value = nextPhase
    }
}
