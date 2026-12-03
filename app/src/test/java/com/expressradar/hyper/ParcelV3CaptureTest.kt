package com.expressradar.hyper

import androidx.room.Room
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.ui.ManualWaybillInput
import com.expressradar.hyper.ui.sourceAppLabel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ParcelV3CaptureTest {
    private fun verify(block: suspend (ExpressDatabase, ExpressRepository) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ExpressDatabase::class.java).build()
        try {
            block(db, ExpressRepository(db))
        } finally {
            db.close()
        }
    }

    @Test fun feedbackDistinguishesCreationEnrichmentAndDuplicateWithoutBlockingRoom() = verify { db, repository ->
        val feedback = CaptureFeedback()
        val fields = CaptureFields(confirmedCarrierCode = "YTO", trackingNumber = "YT0000001234567", pickupCode = "03-2-84",
            status = LogisticsStatus.ARRIVED_STATION, sourceAppPackage = "com.xunmeng.pinduoduo")
        val original = Observation(SourceType.ACCESSIBILITY, "same-logistics", fields, 100)
        val rejected = repository.captureOutcome(listOf(original)) { false }
        assertNull(feedback.message(rejected, "圆通", 0))
        val created = repository.captureOutcome(listOf(original))
        assertEquals(1, created.insertedParcels)
        assertEquals("速递雷达：已捕获圆通快递", feedback.message(created, "圆通", 0))
        val station = "妈妈驿站代收点｜云杉新街45号便利店内"
        val update = Observation(SourceType.ACCESSIBILITY, "same-logistics", fields.copy(pickupStation = station), 200)
        val enriched = repository.captureOutcome(listOf(update))
        assertEquals(1, enriched.updatedParcels)
        assertEquals(created.matchedParcelIds, enriched.matchedParcelIds)
        assertNull(feedback.message(enriched, "圆通", 200))
        assertEquals(station, repository.snapshot().single().parcel.pickupStation)
        assertEquals("拼多多", sourceAppLabel(repository.snapshot().single().parcel.sourceAppPackage))
        val timeOnly = repository.captureOutcome(listOf(update.copy(eventAt = 300, contentFingerprint = "time-only")))
        assertEquals(1, timeOnly.events)
        assertEquals(1, timeOnly.existingParcels)
        assertEquals(0, timeOnly.updatedParcels)
        val duplicate = repository.captureOutcome(listOf(update))
        assertEquals(0, duplicate.events)
        assertEquals(1, duplicate.existingParcels)
        assertNull(feedback.message(duplicate, "圆通", 14_999))
        assertEquals("该快递已经保存过", feedback.message(duplicate, "圆通", 15_000))
        assertEquals(3, db.parcels().eventCount())
    }

    @Test fun manualWaybillRequiresExplicitCarrierAndEditResetsOverride() = verify { _, repository ->
        val input = ManualWaybillInput().edit(" ＹＴ0000001234567 ")
        val fields = requireNotNull(input.waybill())
        repository.capture(listOf(Observation(SourceType.MANUAL, "manual-waybill",
            fields.copy(sourceAppPackage = "com.xunmeng.pinduoduo"), 100)))
        val row = repository.snapshot().single().parcel
        assertNull(row.confirmedCarrierCode)
        assertEquals("YT0000001234567", row.normalizedTrackingNumber)
        assertNull(row.sourceAppPackage)
        assertNull(sourceAppLabel(row.sourceAppPackage))
        assertEquals("SF", input.select(Carrier.SF).waybill()?.confirmedCarrierCode)
        assertNull(input.select(null).waybill()?.confirmedCarrierCode)
        assertNull(input.select(Carrier.SF).edit("JD0123456789012").waybill()?.confirmedCarrierCode)
        assertNull(input.edit("YT***1234567").waybill())
        assertNull(input.edit("00000012345678").waybill()?.confirmedCarrierCode)
        val pasted = SmsPickupParser.parseUserImport("YT0000001234567").single()
        repository.capture(listOf(Observation(SourceType.CLIPBOARD, "clipboard-waybill", pasted, 100)))
        assertEquals(row.parcelId, repository.snapshot().single().parcel.parcelId)
        assertTrue(repository.updateCarrier(row.parcelId, "YT0000001234567", Carrier.YTO))
        val conflict = pasted.copy(confirmedCarrierCode = "SF")
        repository.capture(listOf(Observation(SourceType.MANUAL, "conflicting-carrier", conflict, 100)))
        val second = repository.snapshot().single { it.parcel.parcelId != row.parcelId }.parcel
        assertFalse(repository.updateCarrier(second.parcelId, "YT0000001234567", Carrier.YTO))
        assertTrue(repository.updateCarrier(row.parcelId, "YT0000001234567", null))
        assertNull(repository.find(row.parcelId)?.confirmedCarrierCode)
    }

    @Test fun smsAndNotificationWithOnlySameCodeRetainBothRecordsInBothArrivalOrders() {
        val body = "【星河驿站】快递员提醒您，请凭取件码284817到青禾路向南30米1柜智能柜取您的快递"
        val window = 48 * 60 * 60 * 1000L
        for (smsFirst in listOf(true, false)) verify { db, repository ->
            val sms = smsObservations("fixture", body, window + 1).single()
            assertEquals("284817", sms.fields.pickupCode)
            assertEquals("青禾路向南30米1柜智能柜", sms.fields.pickupStation)
            val notice = IncomingNotification(NotificationIdentity("notice", 1), "com.cainiao.wireless",
                null, "快递已到，请凭取件码284817领取", null, emptyList(), false)
            val inbox = NotificationInbox()
            val prefs = UserPreferences(enabled = setOf(CaptureSwitch.NOTIFICATIONS))
            suspend fun processNotice() { inbox.process(notice, repository, { prefs }, 10L * window) }
            if (smsFirst) {
                repository.capture(listOf(sms))
                processNotice()
            } else {
                processNotice()
                repository.capture(listOf(sms))
            }
            val rows = repository.snapshot().map { it.parcel }
            assertEquals(2, rows.size)
            val smsRow = rows.single { it.pickupStation != null }
            assertEquals(sms.eventAt, smsRow.pickupEvidenceAt)
            assertEquals("青禾路向南30米1柜智能柜", smsRow.pickupStation)
            assertEquals("com.cainiao.wireless", rows.single { it != smsRow }.sourceAppPackage)
            assertEquals(0, repository.deduplicateExistingWaitingParcels())
            assertEquals(2, db.parcels().eventCount())
        }
    }

    @Test fun pickupReconciliationRespectsStationAndWaybillConflictsAndEvidenceTime() = verify { _, repository ->
        val window = 48 * 60 * 60 * 1000L
        val first = CaptureFields(pickupCode = "284817", pickupStation = "青禾路驿站", trackingNumber = "YT0000001234567")
        repository.capture(listOf(Observation(SourceType.SMS, "first", first, window)))
        val late = Observation(SourceType.NOTIFICATION, "outside", first, 2 * window + 1)
        assertEquals(1, repository.captureOutcome(listOf(late)).existingParcels)
        val otherPlace = first.copy(pickupStation = "青禾智能柜")
        val otherNumber = first.copy(trackingNumber = "YT0000001234568")
        assertEquals(1, repository.captureOutcome(listOf(
            Observation(SourceType.ACCESSIBILITY, "same-number", otherPlace, window))).existingParcels)
        assertEquals(1, repository.captureOutcome(listOf(
            Observation(SourceType.ACCESSIBILITY, "other-number", otherNumber, window))).insertedParcels)
        assertEquals(2, repository.snapshot().size)
    }
}
