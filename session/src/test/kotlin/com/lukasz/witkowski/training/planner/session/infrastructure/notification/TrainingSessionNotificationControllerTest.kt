package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.app.Notification
import android.app.NotificationManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrainingSessionNotificationControllerTest {
    private val notificationManager: NotificationManager = mockk(relaxed = true)
    private val channelManager: TrainingNotificationChannelManager = mockk(relaxed = true)
    private val notificationBuilder: TrainingSessionNotificationBuilder = mockk()
    private val controller =
        TrainingSessionNotificationController(
            notificationManager = notificationManager,
            channelManager = channelManager,
            notificationBuilder = notificationBuilder
        )

    @Test
    fun `update, showCompleted, and showRestFinishedAlert post to distinct notification IDs`() {
        val activeNotification = Notification()
        val summaryNotification = Notification()
        val restAlertNotification = Notification()
        val holdAlertNotification = Notification()
        val activeState = TrainingNotificationUiState.Idle
        val summaryState = TrainingNotificationUiState.Summary()
        every { notificationBuilder.build(activeState) } returns activeNotification
        every { notificationBuilder.build(summaryState) } returns summaryNotification
        every { notificationBuilder.buildRestFinishedAlert("Squat") } returns restAlertNotification
        every { notificationBuilder.buildHoldTargetReachedAlert("Plank") } returns
            holdAlertNotification

        val postedIds = mutableListOf<Int>()
        every { notificationManager.notify(any(), any()) } answers {
            postedIds.add(firstArg())
        }

        controller.update(activeState)
        controller.showCompleted(summaryState)
        controller.showRestFinishedAlert("Squat")
        controller.showHoldTargetReachedAlert("Plank")

        assertEquals(4, postedIds.distinct().size)
        verify(exactly = 1) {
            notificationManager.notify(controller.notificationId, activeNotification)
        }
    }

    @Test
    fun `cancelActive, cancelCompleted, cancelRestAlert, and cancelAll cancel expected IDs`() {
        val summaryNotification = Notification()
        val restAlertNotification = Notification()
        val summaryState = TrainingNotificationUiState.Summary()
        every { notificationBuilder.build(summaryState) } returns summaryNotification
        every { notificationBuilder.buildRestFinishedAlert("Squat") } returns restAlertNotification

        var completionId = -1
        var restAlertId = -1
        every { notificationManager.notify(any(), summaryNotification) } answers {
            completionId = firstArg()
        }
        every { notificationManager.notify(any(), restAlertNotification) } answers {
            restAlertId = firstArg()
        }
        controller.showCompleted(summaryState)
        controller.showRestFinishedAlert("Squat")

        controller.cancelActive()
        verify(exactly = 1) { notificationManager.cancel(controller.notificationId) }
        verify(exactly = 0) { notificationManager.cancel(completionId) }

        controller.cancelCompleted()
        verify(exactly = 1) { notificationManager.cancel(completionId) }

        controller.cancelRestAlert()
        verify(exactly = 1) { notificationManager.cancel(restAlertId) }

        controller.cancelAll()
        verify(exactly = 2) { notificationManager.cancel(controller.notificationId) }
        verify(exactly = 2) { notificationManager.cancel(completionId) }
        verify(exactly = 2) { notificationManager.cancel(restAlertId) }
    }
}
