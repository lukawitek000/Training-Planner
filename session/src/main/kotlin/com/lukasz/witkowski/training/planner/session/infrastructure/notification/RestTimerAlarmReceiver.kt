package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

class RestTimerAlarmReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val koinTrainingSessionService: TrainingSessionService by inject()
    private val koinNotificationController: TrainingSessionNotificationController by inject()

    internal var trainingSessionServiceOverride: TrainingSessionService? = null
    internal var notificationControllerOverride: TrainingSessionNotificationController? = null

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != RestTimerAlarmScheduler.ACTION_REST_FINISHED) return
        val nextExerciseName =
            intent.getStringExtra(RestTimerAlarmScheduler.EXTRA_NEXT_EXERCISE_NAME)
                ?.takeIf { it.isNotBlank() }
                ?: return
        val service = trainingSessionServiceOverride ?: koinTrainingSessionService
        val controller = notificationControllerOverride ?: koinNotificationController
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(RECEIVER_TIMEOUT_MS) {
                    val outcome = service.ensureRehydratedWithDetails()
                    if (outcome == null) {
                        controller.cancelAll()
                        return@withTimeoutOrNull
                    }

                    val initialState = service.trainingSessionState.value
                    val wasInRest =
                        outcome.restoredFromExpiredRest ||
                            initialState is TrainingSessionState.RestTimeState
                    if (!wasInRest) return@withTimeoutOrNull

                    val settledState =
                        if (initialState is TrainingSessionState.RestTimeState) {
                            withTimeoutOrNull(REST_TRANSITION_TIMEOUT_MS) {
                                service.trainingSessionState.first {
                                    it !is TrainingSessionState.RestTimeState
                                }
                            } ?: service.trainingSessionState.value
                        } else {
                            initialState
                        }

                    if (settledState is TrainingSessionState.ExerciseState) {
                        service.flushActiveSessionSnapshot()
                        if (outcome.restoredFromExpiredRest ||
                            service.tryClaimRestFinishedAlert()
                        ) {
                            controller.showRestFinishedAlert(nextExerciseName)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "Failed to handle rest timer alarm")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val RECEIVER_TIMEOUT_MS = 8_000L
        const val REST_TRANSITION_TIMEOUT_MS = 2_000L
    }
}
