package com.expressradar.hyper

import android.app.Notification
import android.app.PendingIntent
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.capture.IncomingNotification
import com.expressradar.hyper.capture.NotificationInbox
import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.capture.fingerprintOf
import com.expressradar.hyper.capture.smsObservations
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.notification.CopyCodeActivity
import com.expressradar.hyper.notification.ParcelActions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineParcelInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test fun notificationAdmissionProtectsRoomAndKeepsOrderedReposts(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ExpressDatabase::class.java).build()
        try {
            val repository = ExpressRepository(db)
            val inbox = NotificationInbox(ownPackage = context.packageName)
            val prefs = UserPreferences(enabled = setOf(CaptureSwitch.NOTIFICATIONS))
            fun notice(body: String): StatusBarNotification {
                val publisher = IncomingNotification.ALIPAY
                val notification = Notification.Builder(context, "fixture").setContentTitle("支付宝 · 菜鸟")
                    .setContentText(body).build()
                return StatusBarNotification(publisher, publisher, 1, null, Process.myUid(), 0, 0,
                    notification, Process.myUserHandle(), 100)
            }
            suspend fun consume() = inbox.process(requireNotNull(inbox.tryTake()), repository, { prefs }, 101)
            val text = "包裹已到，请凭 01-02-0345 取件"
            inbox.offer(notice("$text，交易扣款 20 元"))
            assertNull(consume())
            assertTrue(repository.snapshot().isEmpty())
            assertEquals(0, db.parcels().eventCount())
            val valid = notice(text)
            inbox.offer(valid)
            inbox.offer(valid)
            inbox.remove(valid)
            inbox.offer(valid)
            val first = consume()
            assertEquals(1, first?.second)
            assertEquals(first?.first to 0, consume())
            assertNull(consume())
            val repost = consume()
            assertNotEquals(first?.first, repost?.first)
            assertEquals(1, repost?.second)
            assertEquals(listOf("01-02-0345", "01-02-0345"), repository.snapshot().map { it.parcel.pickupCode })
        } finally {
            db.close()
        }
    }

    @Test fun waybillOnlyAndLegacySmsReplayRoundTripThroughRoom(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ExpressDatabase::class.java).build()
        try {
            val repository = ExpressRepository(db)
            val bare = SmsPickupParser.parseUserImport("78392018472910").single()
            repository.capture(listOf(
                Observation(SourceType.MANUAL, "manual-waybill", bare, 110),
                Observation(SourceType.CLIPBOARD, "clipboard-waybill", bare, 120)
            ))
            val rows = repository.snapshot().map { it.parcel }
            assertEquals(1, rows.size)
            assertTrue(rows.all {
                it.confirmedCarrierCode == null && it.logisticsStatus == LogisticsStatus.UNKNOWN &&
                    it.userPickupState == UserPickupState.NOT_APPLICABLE
            })

            val at = 130L
            val body = "驿站：东门，取件码000623，提件码【3-2-1847】"
            val legacy = CaptureFields(pickupStation = "东门", pickupCode = "000623",
                status = LogisticsStatus.ARRIVED_STATION, nodeDescription = LogisticsStatus.ARRIVED_STATION.label)
            repository.capture(listOf(Observation(SourceType.SMS, "fixture:$at", legacy, at,
                contentFingerprint = fingerprintOf(fingerprintOf(body), legacy.fingerprint()))))
            val original = repository.snapshot().single { it.parcel.pickupCode == "000623" }.parcel
            assertTrue(repository.markPickedUp(original.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(original.parcelId)).pickupRevision))
            assertEquals(2, smsObservations("fixture", body, at).size)
            assertEquals(0, repository.capture(smsObservations("fixture", body, at)))
            assertEquals(2, repository.snapshot().size)
            assertEquals(UserPickupState.PICKED_UP, repository.find(original.parcelId)?.userPickupState)
        } finally {
            db.close()
        }
    }

    @Test fun actionIntentAndRoomHaveExactParcelIdentity(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ExpressDatabase::class.java).build()
        try {
            val repository = ExpressRepository(db)
            val fields = CaptureFields(pickupCode = "001245", status = LogisticsStatus.ARRIVED_STATION)
            repository.capture(listOf(Observation(SourceType.MANUAL, "instrumented", fields, 110)))
            val first = repository.snapshot().single().parcel
            val copy = ParcelActions.copyIntent(context, first.parcelId)
            val action = ParcelActions.markPickedIntent(context, first.parcelId, UserPickupState.WAITING_PICKUP, first.pickupRevision)
            assertEquals(CopyCodeActivity::class.java.name, copy.component?.className)
            assertEquals("WAITING_PICKUP", action.getStringExtra(ParcelActions.EXPECTED))
            assertEquals(first.parcelId, action.getStringExtra(ParcelActions.PARCEL_ID))
            assertEquals(first.pickupRevision, action.getLongExtra(ParcelActions.EXPECTED_REVISION, -1))
            val pending = PendingIntent.getActivity(context, 0, copy, PendingIntent.FLAG_IMMUTABLE)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(pending.isActivity)
            assertTrue(repository.markPickedUp(first.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(first.parcelId)).pickupRevision))
            repository.capture(listOf(Observation(SourceType.MANUAL, "another", fields, 120)))
            assertFalse(repository.markPickedUp(first.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(first.parcelId)).pickupRevision))
            assertEquals(1, repository.snapshot().count { it.parcel.userPickupState == UserPickupState.WAITING_PICKUP })
            pending.cancel()
        } finally {
            db.close()
        }
    }
}
