package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import com.lukasz.witkowski.training.planner.session.application.BackgroundSessionExecutor
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import timber.log.Timber

class NotificationBackgroundSessionExecutor(
    private val sessionStateProvider: () -> StateFlow<TrainingSessionState>,
    private val hasActiveSessionProvider: () -> Boolean,
    private val weightUnitProvider: SessionWeightUnitProvider,
    private val notificationStateMapper: TrainingNotificationUiStateMapper,
    private val notificationController: TrainingSessionNotificationController,
    private val restTimerAlarmScheduler: RestTimerAlarmScheduler,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val tryClaimRestFinishedAlert: () -> Boolean = { true },
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) : BackgroundSessionExecutor {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private var collectionJob: Job? = null

    override fun startExecution() {
        synchronized(lock) {
            notificationStateMapper.resetLatches()
            notificationController.initializeChannel()
            notificationController.cancelCompleted()
            notificationController.cancelHoldAlert()
            collectionJob?.cancel()
            collectionJob =
                scope.launch {
                    var previousUiState: TrainingNotificationUiState? = null
                    combine(
                        sessionStateProvider(),
                        weightUnitProvider.weightUnitFlow()
                    ) { state, weightUnit ->
                        notificationStateMapper.map(state, weightUnit)
                    }
                        .distinctUntilChanged()
                        .collect { uiState ->
                            Timber.d("Notification UI state updated: %s", uiState)
                            val prior = previousUiState
                            previousUiState = uiState
                            when (uiState) {
                                is TrainingNotificationUiState.Idle -> {
                                    if (!hasActiveSessionProvider()) {
                                        stopExecution()
                                    }
                                }
                                is TrainingNotificationUiState.ActiveExercise -> {
                                    restTimerAlarmScheduler.cancel()
                                    if (prior is TrainingNotificationUiState.Rest &&
                                        tryClaimRestFinishedAlert()
                                    ) {
                                        notificationController.showRestFinishedAlert(
                                            uiState.exerciseName
                                        )
                                    } else if (
                                        prior is TrainingNotificationUiState.ActiveExercise
                                    ) {
                                        notificationController.cancelRestAlert()
                                    }
                                    notificationController.update(uiState)
                                    val transitionedToOverflow =
                                        prior is TrainingNotificationUiState.ActiveExercise &&
                                            prior.exerciseName == uiState.exerciseName &&
                                            prior.timer is NotificationTimer.Running &&
                                            uiState.timer is NotificationTimer.Overflow
                                    if (transitionedToOverflow) {
                                        notificationController.showHoldTargetReachedAlert(
                                            uiState.exerciseName
                                        )
                                    } else if (uiState.timer !is NotificationTimer.Overflow) {
                                        notificationController.cancelHoldAlert()
                                    }
                                }
                                is TrainingNotificationUiState.Rest -> {
                                    notificationController.cancelRestAlert()
                                    notificationController.cancelHoldAlert()
                                    notificationController.update(uiState)
                                    val timer = uiState.timer
                                    if (timer is NotificationTimer.Running) {
                                        val nowEpoch =
                                            timeProvider.currentInstant().toEpochMilliseconds()
                                        val remainingMillis =
                                            (timer.endTimeEpochMillis - nowEpoch)
                                                .coerceAtLeast(0L)
                                        restTimerAlarmScheduler.scheduleRestFinished(
                                            triggerAtElapsedMillis =
                                            timeProvider.elapsedTimeMillis() + remainingMillis,
                                            nextExerciseName = uiState.nextExerciseName
                                        )
                                    } else {
                                        restTimerAlarmScheduler.cancel()
                                    }
                                }
                                is TrainingNotificationUiState.Summary -> {
                                    restTimerAlarmScheduler.cancel()
                                    notificationController.cancelRestAlert()
                                    notificationController.cancelHoldAlert()
                                    notificationController.showCompleted(uiState)
                                    notificationController.cancelActive()
                                    synchronized(lock) {
                                        collectionJob?.cancel()
                                        collectionJob = null
                                    }
                                }
                            }
                        }
                }
        }
    }

    override fun stopExecution() {
        synchronized(lock) {
            collectionJob?.cancel()
            collectionJob = null
            restTimerAlarmScheduler.cancel()
            notificationController.cancelAll()
        }
    }
}
