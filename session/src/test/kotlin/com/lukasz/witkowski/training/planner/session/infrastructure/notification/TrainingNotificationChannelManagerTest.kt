package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrainingNotificationChannelManagerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notificationManager =
        context.getSystemService(NotificationManager::class.java)
    private val manager = TrainingNotificationChannelManager(context, notificationManager)

    @Test
    fun `creates ongoing low-importance channel and default-importance alerts channel`() {
        manager.ensureChannelExists()

        val ongoingChannel =
            notificationManager.getNotificationChannel(
                TrainingNotificationChannelManager.CHANNEL_ID
            )
        assertNotNull(ongoingChannel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, ongoingChannel.importance)
        assertFalse(ongoingChannel.canShowBadge())

        val alertsChannel =
            notificationManager.getNotificationChannel(
                TrainingNotificationChannelManager.ALERTS_CHANNEL_ID
            )
        assertNotNull(alertsChannel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, alertsChannel.importance)
    }
}
