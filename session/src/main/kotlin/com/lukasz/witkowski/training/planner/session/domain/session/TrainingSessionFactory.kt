package com.lukasz.witkowski.training.planner.session.domain.session

import com.lukasz.witkowski.training.planner.session.domain.session.phases.ExercisePhase
import com.lukasz.witkowski.training.planner.session.domain.session.phases.NextPhaseProvider
import com.lukasz.witkowski.training.planner.session.domain.session.phases.RestPhase
import com.lukasz.witkowski.training.planner.session.domain.session.phases.SummaryPhase
import com.lukasz.witkowski.training.planner.session.domain.session.queue.ExerciseQueue
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedPhase
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.BasicStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.CompositeStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionMetricsAccumulator
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsProvider
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlan
import kotlinx.coroutines.CoroutineScope

internal object TrainingSessionFactory {
    fun create(
        trainingPlan: TrainingPlan,
        policy: TrainingSetsPolicy = StraightSetsPolicy(),
        statisticsRecorder: SessionStatisticsRecorder? = null,
        timeProvider: TimeProvider = SystemTimeProvider(),
        timerFactory: TimerFactory = TimerFactory(timeProvider = timeProvider),
        scope: CoroutineScope,
        onStateMutated: (() -> Unit)? = null
    ): TrainingSession {
        require(trainingPlan.exercises.isNotEmpty()) {
            "Cannot start training session without exercises"
        }
        val exerciseQueue =
            ExerciseQueue(
                loadedExercises = policy.loadExercises(trainingPlan)
            )
        val primaryRecorder =
            (statisticsRecorder as? BasicStatisticsRecorder)
                ?: (statisticsRecorder as? SessionStatisticsProvider)
                ?: BasicStatisticsRecorder(timeProvider = timeProvider)
        val compositeRecorder = buildCompositeRecorder(primaryRecorder, statisticsRecorder)

        return TrainingSession(
            trainingPlanId = trainingPlan.id,
            exerciseQueue = exerciseQueue,
            nextPhaseProvider =
            NextPhaseProvider(
                exerciseQueue = exerciseQueue,
                statisticsProvider = primaryRecorder,
                timerFactory = timerFactory
            ),
            statisticsRecorder = compositeRecorder,
            scope = scope,
            exportMetricsSnapshot = {
                (primaryRecorder as? BasicStatisticsRecorder)?.exportSnapshot()
            },
            onStateMutated = onStateMutated
        )
    }

    fun restore(
        snapshot: ActiveSessionSnapshot,
        statisticsRecorder: SessionStatisticsRecorder? = null,
        timeProvider: TimeProvider = SystemTimeProvider(),
        timerFactory: TimerFactory = TimerFactory(timeProvider = timeProvider),
        scope: CoroutineScope,
        onStateMutated: (() -> Unit)? = null
    ): TrainingSession {
        val exerciseQueue = ExerciseQueue.restore(snapshot.queue)
        val basicRecorder =
            BasicStatisticsRecorder(
                timeProvider = timeProvider,
                initialAccumulator = SessionMetricsAccumulator.fromPersisted(snapshot.metrics)
            )
        val compositeRecorder = buildCompositeRecorder(basicRecorder, statisticsRecorder)
        val restoredPhase =
            when (val phase = snapshot.phase) {
                is PersistedPhase.Exercise ->
                    ExercisePhase(
                        loadedExercise = phase.activeExercise,
                        timerFactory = timerFactory,
                        restoredTimer =
                        timerFactory.restore(
                            anchor = phase.timer,
                            allowOverflow = true
                        )
                    )
                is PersistedPhase.RestTime ->
                    RestPhase(
                        initialRestTime = phase.totalRestTime,
                        nextExercise = phase.nextExercise,
                        timerFactory = timerFactory,
                        restoredTimer =
                        timerFactory.restore(
                            anchor = phase.timer,
                            allowOverflow = false
                        ),
                        initialFeedback = phase.selectedFeedback
                    )
                is PersistedPhase.Summary ->
                    SummaryPhase(
                        statisticsProvider = basicRecorder,
                        initialOverallRpe = phase.selectedOverallRpe,
                        initialNotes = phase.notes
                    )
            }

        return TrainingSession(
            trainingPlanId = snapshot.trainingPlanId,
            exerciseQueue = exerciseQueue,
            nextPhaseProvider =
            NextPhaseProvider(
                exerciseQueue = exerciseQueue,
                statisticsProvider = basicRecorder,
                timerFactory = timerFactory
            ),
            statisticsRecorder = compositeRecorder,
            scope = scope,
            initialPhase = restoredPhase,
            exportMetricsSnapshot = { basicRecorder.exportSnapshot() },
            onStateMutated = onStateMutated
        )
    }

    private fun buildCompositeRecorder(
        primaryProvider: SessionStatisticsProvider,
        externalRecorder: SessionStatisticsRecorder?
    ): SessionStatisticsRecorder {
        val allRecorders =
            buildList {
                add(primaryProvider as SessionStatisticsRecorder)
                if (externalRecorder != null && externalRecorder !== primaryProvider) {
                    add(externalRecorder)
                }
            }.distinct()
        return if (allRecorders.size == 1) {
            allRecorders.first()
        } else {
            CompositeStatisticsRecorder(allRecorders)
        }
    }
}
