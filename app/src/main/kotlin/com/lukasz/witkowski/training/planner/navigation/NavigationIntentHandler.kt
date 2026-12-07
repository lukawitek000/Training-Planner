package com.lukasz.witkowski.training.planner.navigation

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.core.util.Consumer
import com.lukasz.witkowski.training.planner.notification.AppSessionNotificationContentIntentProvider
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.infrastructure.notification.RestTimerAlarmScheduler
import com.lukasz.witkowski.training.planner.session.infrastructure.notification.TrainingSessionNotificationController
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

class AppNavigationIntentHandler(
    private val trainingSessionService: TrainingSessionService,
    private val notificationController: TrainingSessionNotificationController,
    private val restTimerAlarmScheduler: RestTimerAlarmScheduler
) {
    suspend fun handle(intent: Intent?, navigator: TrainingPlannerNavigator): Boolean {
        if (
            intent?.getBooleanExtra(
                AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION,
                false
            ) != true
        ) {
            return false
        }
        intent.removeExtra(AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION)
        val activePlanId = trainingSessionService.ensureRehydrated()
        if (activePlanId == null) {
            clearOrphanedSessionArtifacts()
            return false
        }
        navigator.openActiveTrainingSession(activePlanId)
        return true
    }

    suspend fun handleColdStartIfActive(navigator: TrainingPlannerNavigator): Boolean {
        val outcome = trainingSessionService.ensureRehydratedWithDetails()
        if (outcome == null) {
            clearOrphanedSessionArtifacts()
            return false
        }
        if (!outcome.wasRehydratedFromDisk) {
            return false
        }
        navigator.openActiveTrainingSession(outcome.trainingPlanId)
        return true
    }

    private fun clearOrphanedSessionArtifacts() {
        restTimerAlarmScheduler.cancel()
        notificationController.cancelActive()
        notificationController.cancelRestAlert()
        notificationController.cancelHoldAlert()
    }
}

@Composable
fun HandleNavigationIntents(navigator: TrainingPlannerNavigator) {
    if (LocalInspectionMode.current) return
    val activity = LocalActivity.current as? ComponentActivity ?: return
    val intentHandler: AppNavigationIntentHandler = koinInject()
    val currentNavigator by rememberUpdatedState(navigator)
    val coroutineScope = rememberCoroutineScope()
    var coldStartHandled by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(activity) {
        val handled = intentHandler.handle(activity.intent, currentNavigator)
        if (!handled && !coldStartHandled) {
            coldStartHandled = true
            intentHandler.handleColdStartIfActive(currentNavigator)
        } else if (handled) {
            coldStartHandled = true
        }
    }

    DisposableEffect(activity) {
        val listener = Consumer<Intent> { newIntent ->
            activity.setIntent(newIntent)
            coroutineScope.launch {
                intentHandler.handle(newIntent, currentNavigator)
            }
        }
        activity.addOnNewIntentListener(listener)
        onDispose {
            activity.removeOnNewIntentListener(listener)
        }
    }
}
