package com.expressradar.hyper

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.ExperimentalGlanceApi
import androidx.glance.appwidget.runComposition
import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.widget.ExpressCompactWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowToast
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ExpressRadarApp::class)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@OptIn(ExperimentalGlanceApi::class)
class WidgetPickupActionTest {
    @Test fun oldRenderedPickupTokenStillTargetsAAfterTheSameWidgetPositionDisplaysB() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val repository = app.radar.repository
        shadowOf(app.getSystemService(KeyguardManager::class.java)).apply {
            setKeyguardLocked(false)
            setIsDeviceLocked(false)
        }
        val fields = CaptureFields(pickupCode = "000623", pickupStation = "东门", status = LogisticsStatus.ARRIVED_STATION)
        repository.capture(listOf(Observation(SourceType.MANUAL, "widget-A", fields, 100, 100)))
        val a = repository.snapshot().single().parcel
        val size = DpSize(150.dp, 120.dp)
        val rendered = ExpressCompactWidget().runComposition(app, sizes = listOf(size)).produceIn(this)
        try {
            val oldView = withTimeout(20_000) { rendered.receive() }
            val oldToken = tokenForLabel(app, oldView, "已取")
            val details = tokenForLabel(app, oldView, "东门")
            assertEquals(MainActivity.parcelIntent(app, a.parcelId).data, shadowOf(details).savedIntent.data)
            val copy = tokenForLabel(app, oldView, "复制")
            assertEquals(ParcelActions.COPY, shadowOf(copy).savedIntent.action)
            val oldIntent = Intent(shadowOf(oldToken).savedIntent)
            assertEquals(a.parcelId, oldIntent.getStringExtra(ParcelActions.PARCEL_ID))
            assertEquals(a.pickupRevision, oldIntent.getLongExtra(ParcelActions.EXPECTED_REVISION, -1))
            assertTrue(shadowOf(oldToken).isBroadcast)
            assertTrue(oldToken.isImmutable)

            repository.capture(listOf(Observation(SourceType.MANUAL, "widget-B", fields.copy(pickupCode = "000624"), 200, 200)))
            val b = repository.snapshot().first().parcel
            assertNotEquals(a.parcelId, b.parcelId)
            val newToken = withTimeout(20_000) {
                var token: PendingIntent
                do {
                    token = tokenForLabel(app, rendered.receive(), "已取")
                } while (shadowOf(token).savedIntent.getStringExtra(ParcelActions.PARCEL_ID) != b.parcelId)
                token
            }
            val newIntent = shadowOf(newToken).savedIntent
            assertFalse(oldIntent.filterEquals(newIntent))
            assertFalse(ParcelActions.markPickedIntent(app, a.parcelId, UserPickupState.WAITING_PICKUP, a.pickupRevision)
                .filterEquals(ParcelActions.markPickedIntent(app, b.parcelId, UserPickupState.WAITING_PICKUP, b.pickupRevision)))
            assertNotEquals(oldIntent.data, newIntent.data)
            assertNotEquals(oldToken, newToken)
            assertEquals(a.parcelId, shadowOf(oldToken).savedIntent.getStringExtra(ParcelActions.PARCEL_ID))

            oldToken.send()
            awaitPickedUp(app, a.parcelId)
            assertEquals(UserPickupState.WAITING_PICKUP, repository.find(b.parcelId)?.userPickupState)
            newToken.send()
            awaitPickedUp(app, b.parcelId)
        } finally {
            rendered.cancel()
            app.radar.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun receiverRejectsLegacyAndStaleActionsWithoutOpeningAnActivity() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val repository = app.radar.repository
        try {
            app.radar.prepareDatabase()
            shadowOf(app.getSystemService(KeyguardManager::class.java)).apply {
                setKeyguardLocked(false)
                setIsDeviceLocked(false)
            }
            val fields = CaptureFields(trackingNumber = "SF1490827361542", confirmedCarrierCode = "SF",
                pickupCode = "001923", status = LogisticsStatus.ARRIVED_STATION)
            repository.capture(listOf(Observation(SourceType.SMS, "original", fields, 100)))
            val old = repository.snapshot().single().parcel
            val stale = ParcelActions.markPickedIntent(app, old.parcelId, old.userPickupState, old.pickupRevision)
            repository.capture(listOf(Observation(SourceType.NOTIFICATION, "correction", fields.copy(pickupCode = "001924"), 100)))
            val current = requireNotNull(repository.find(old.parcelId))
            val valid = ParcelActions.markPickedIntent(app, current.parcelId, current.userPickupState, current.pickupRevision)
            assertNotEquals(stale.data, valid.data)
            app.sendBroadcast(Intent(valid).apply { removeExtra(ParcelActions.EXPECTED_REVISION) })
            app.sendBroadcast(stale)
            withTimeout(5_000) {
                while (ShadowToast.getTextOfLatestToast() != "取件码已更新或已处理，请点击查看详情") {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(current, repository.find(old.parcelId))
            assertNull(shadowOf(app).nextStartedActivity)
            app.sendBroadcast(valid)
            awaitPickedUp(app, current.parcelId)
        } finally {
            app.radar.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private suspend fun awaitPickedUp(context: Context, parcelId: String) = withTimeout(5_000) {
        while (context.radar.repository.find(parcelId)?.userPickupState != UserPickupState.PICKED_UP) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
    }

    private fun tokenForLabel(context: Context, remoteViews: RemoteViews, label: String): PendingIntent {
        // The platform's host interaction handler reports the actual token bound to the rendered button.
        val handlerClass = Class.forName("android.widget.RemoteViews\$InteractionHandler")
        var captured: PendingIntent? = null
        val handler = Proxy.newProxyInstance(handlerClass.classLoader, arrayOf(handlerClass)) { _, _, args ->
            captured = args[1] as PendingIntent
            true
        }
        val root = RemoteViews::class.java.getMethod("apply", Context::class.java, ViewGroup::class.java, handlerClass)
            .invoke(remoteViews, context, FrameLayout(context), handler) as View
        val buttonLabel = views(root).filterIsInstance<TextView>().single { it.text.toString() == label }
        val clickable = generateSequence<View>(buttonLabel) { it.parent as? View }.first { it.hasOnClickListeners() }
        assertTrue(clickable.performClick())
        return checkNotNull(captured)
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }
}
