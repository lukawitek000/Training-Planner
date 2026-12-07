package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

class TrainingNotificationActionReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val koinTrainingSessionService: TrainingSessionService by inject()
    private val koinNotificationController: TrainingSessionNotificationController by inject()

    internal var trainingSessionServiceOverride: TrainingSessionService? = null
    internal var notificationControllerOverride: TrainingSessionNotificationController? = null

    override fun onReceive(context: Context, intent: Intent?) {
        val action = TrainingNotificationAction.fromIntentAction(intent?.action) ?: return
        val service = trainingSessionServiceOverride ?: koinTrainingSessionService
        val controller = notificationControllerOverride ?: koinNotificationController
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS) {
                    val activePlanId = service.ensureRehydrated()
                    if (activePlanId == null) {
                        Timber.w("Ignoring notification action %s for idle session", action)
                        return@withTimeoutOrNull
                    }
                    val currentState = service.trainingSessionState.value
                    if (currentState is TrainingSessionState.IdleState) {
                        Timber.w("Ignoring notification action %s for idle session", action)
                        return@withTimeoutOrNull
                    }
                    controller.cancelRestAlert()
                    when (action) {
                        TrainingNotificationAction.SKIP -> service.skip()
                        TrainingNotificationAction.COMPLETE -> service.completed()
                        TrainingNotificationAction.START_TIMER -> {
                            if (
                                currentState is TrainingSessionState.ExerciseState &&
                                currentState.timerState is TimerState.Ready
                            ) {
                                service.startTimer()
                            }
                        }
                        TrainingNotificationAction.RESET_TIMER -> {
                            if (currentState is TrainingSessionState.ExerciseState) {
                                service.resetTimer()
                            }
                        }
                    }
                    service.flushActiveSessionSnapshot()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val RECEIVER_TIMEOUT_MS = 8_000L
    }
}
