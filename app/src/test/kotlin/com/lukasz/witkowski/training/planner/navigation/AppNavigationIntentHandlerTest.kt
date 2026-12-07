package com.lukasz.witkowski.training.planner.navigation

import android.content.Intent
import androidx.navigation3.runtime.NavBackStack
import com.lukasz.witkowski.training.planner.notification.AppSessionNotificationContentIntentProvider
import com.lukasz.witkowski.training.planner.session.application.ActiveSessionResumeResult
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.infrastructure.notification.RestTimerAlarmScheduler
import com.lukasz.witkowski.training.planner.session.infrastructure.notification.TrainingSessionNotificationController
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AppNavigationIntentHandlerTest {
    private val trainingSessionService: TrainingSessionService = mockk()
    private val notificationController: TrainingSessionNotificationController = mockk(relaxed = true)
    private val restTimerAlarmScheduler: RestTimerAlarmScheduler = mockk(relaxed = true)
    private val handler =
        AppNavigationIntentHandler(
            trainingSessionService = trainingSessionService,
            notificationController = notificationController,
            restTimerAlarmScheduler = restTimerAlarmScheduler
        )

    @Test
    fun `returns false and leaves backStack untouched when extra is absent`() = runTest {
        val intent: Intent = mockk(relaxed = true)
        every {
            intent.getBooleanExtra(
                AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION,
                false
            )
        } returns false
        val backStack = NavBackStack<TrainingPlannerNavKey>(TrainingPlansList)
        val navigator = TrainingPlannerNavigator(backStack)

        val handled = handler.handle(intent, navigator)

        assertFalse(handled)
        assertEquals(listOf<TrainingPlannerNavKey>(TrainingPlansList), backStack.toList())
        verify(exactly = 0) { intent.removeExtra(any()) }
    }

    @Test
    fun `consumes extra, resumes, and navigates to active session when session is active`() = runTest {
        val planId = TrainingPlanId.create()
        coEvery { trainingSessionService.awaitActiveSession() } returns planId

        val intent: Intent = mockk(relaxed = true)
        every {
            intent.getBooleanExtra(
                AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION,
                false
            )
        } returns true

        val backStack = NavBackStack<TrainingPlannerNavKey>(TrainingPlansList)
        val navigator = TrainingPlannerNavigator(backStack)

        val handled = handler.handle(intent, navigator)

        assertTrue(handled)
        assertEquals(
            listOf(TrainingPlansList, TrainingPlanDetails(planId), TrainingSession(planId)),
            backStack.toList()
        )
        verify(exactly = 1) {
            intent.removeExtra(AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION)
        }
    }

    @Test
    fun `consumes extra, clears orphan notifications, and returns false when session is idle`() = runTest {
        coEvery { trainingSessionService.awaitActiveSession() } returns null

        val intent: Intent = mockk(relaxed = true)
        every {
            intent.getBooleanExtra(
                AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION,
                false
            )
        } returns true

        val backStack = NavBackStack<TrainingPlannerNavKey>(TrainingPlansList)
        val navigator = TrainingPlannerNavigator(backStack)

        val handled = handler.handle(intent, navigator)

        assertFalse(handled)
        assertEquals(listOf<TrainingPlannerNavKey>(TrainingPlansList), backStack.toList())
        verify(exactly = 1) {
            intent.removeExtra(AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION)
        }
        verify(exactly = 1) { restTimerAlarmScheduler.cancel() }
        verify(exactly = 1) { notificationController.cancelActive() }
    }

    @Test
    fun `handleColdStartIfActive opens session only when resumed from disk and clears orphans when null`() = runTest {
        val planId = TrainingPlanId.create()
        val backStack = NavBackStack<TrainingPlannerNavKey>(TrainingPlansList)
        val navigator = TrainingPlannerNavigator(backStack)

        coEvery { trainingSessionService.awaitActiveSessionDetails() } returns
            ActiveSessionResumeResult(
                trainingPlanId = planId,
                wasResumedFromDisk = false,
                resumedFromExpiredRest = false
            )
        assertFalse(handler.handleColdStartIfActive(navigator))
        assertEquals(listOf<TrainingPlannerNavKey>(TrainingPlansList), backStack.toList())

        coEvery { trainingSessionService.awaitActiveSessionDetails() } returns
            ActiveSessionResumeResult(
                trainingPlanId = planId,
                wasResumedFromDisk = true,
                resumedFromExpiredRest = false
            )
        assertTrue(handler.handleColdStartIfActive(navigator))
        assertEquals(
            listOf(TrainingPlansList, TrainingPlanDetails(planId), TrainingSession(planId)),
            backStack.toList()
        )

        coEvery { trainingSessionService.awaitActiveSessionDetails() } returns null
        assertFalse(handler.handleColdStartIfActive(navigator))
        verify(exactly = 1) { notificationController.cancelActive() }
    }
}
