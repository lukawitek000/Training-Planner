package com.lukasz.witkowski.training.planner.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame

class AppSessionNotificationContentIntentProviderTest {
    @AfterTest
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `creates PendingIntent targeting MainActivity with active session extra and singleTop flags`() {
        val context: Context = mockk(relaxed = true)
        val expectedPendingIntent: PendingIntent = mockk()
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setFlags(any()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Boolean>()) } answers {
            self as Intent
        }
        mockkStatic(PendingIntent::class)
        every {
            PendingIntent.getActivity(
                context,
                1,
                any(),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } returns expectedPendingIntent

        val provider = AppSessionNotificationContentIntentProvider(context)
        val result = provider.provideContentIntent()

        assertSame(expectedPendingIntent, result)
        verify(exactly = 1) {
            anyConstructed<Intent>().setFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        verify(exactly = 1) {
            anyConstructed<Intent>().putExtra(
                AppSessionNotificationContentIntentProvider.EXTRA_OPEN_ACTIVE_SESSION,
                true
            )
        }
    }
}
