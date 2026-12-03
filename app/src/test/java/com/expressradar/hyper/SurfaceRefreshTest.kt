package com.expressradar.hyper

import android.app.Application
import com.expressradar.hyper.widget.WidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SurfaceRefreshTest {
    @Test fun failingNotificationAndWidgetProviderDoNotInterruptLaterRefreshes() = runTest {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val called = mutableListOf<String>()
        val receivers = WidgetUpdater.receivers.map { it.simpleName }
        var notificationAttempt = 0
        val loop = launch {
            runSurfaceRefreshes(changes, refreshNotifications = {
                called += "notifications"
                if (++notificationAttempt == 1) throw IllegalStateException("notification host")
            }, refreshWidgets = {
                WidgetUpdater.refreshProviders { receiver, _ ->
                    called += receiver.simpleName
                    if (notificationAttempt == 1 && receiver == WidgetUpdater.receivers.first()) {
                        throw SecurityException("widget host")
                    }
                }
            })
        }
        repeat(2) { round ->
            changes.send(Unit)
            advanceTimeBy(150)
            runCurrent()
            assertEquals(List(round + 1) { listOf("notifications") + receivers }.flatten(), called)
            assertTrue(loop.isActive)
        }
        changes.close()
        loop.join()
    }

    @Test fun refreshCancellationStillPropagates() = runTest {
        val cancelled = CancellationException("shutdown")
        val changes = Channel<Unit>(capacity = 1)
        changes.send(Unit)
        val observed = runCatching {
            runSurfaceRefreshes(changes, refreshNotifications = { throw cancelled },
                refreshWidgets = { fail("Cancelled refresh reached the widgets") })
        }.exceptionOrNull()
        assertSame(cancelled, observed)
        val fromWidget = runCatching {
            WidgetUpdater.refreshProviders { receiver, _ ->
                assertEquals(WidgetUpdater.receivers.first(), receiver)
                throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, fromWidget)
    }
}
