package com.expressradar.hyper

import android.app.Notification
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.CustomPickupRule
import com.expressradar.hyper.capture.NotificationInbox
import com.expressradar.hyper.capture.IncomingNotification
import com.expressradar.hyper.capture.NotificationInstances
import com.expressradar.hyper.capture.NotificationSessionStore
import com.expressradar.hyper.capture.ScreenNode
import com.expressradar.hyper.capture.ScreenTextLogisticsExtractor
import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.capture.StationSanitizer
import com.expressradar.hyper.capture.fingerprintOf
import com.expressradar.hyper.capture.smsObservations
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.data.repository.PruneResult
import com.expressradar.hyper.ui.pickupParcels
import com.expressradar.hyper.ui.sameWaitingCode
import com.expressradar.hyper.ui.stationMapIntent
import com.expressradar.hyper.widget.WidgetDataSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ExpressRepositoryTest {
    private lateinit var database: ExpressDatabase
    private lateinit var repository: ExpressRepository
    private val pickup = CaptureFields(pickupCode = "000623", pickupStation = "青禾路驿站",
        status = LogisticsStatus.ARRIVED_STATION)
    private val identified = pickup.copy(confirmedCarrierCode = "SF", trackingNumber = "00000012345678")

    @Before fun createDatabase() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ExpressDatabase::class.java).build()
        repository = ExpressRepository(database)
    }

    @After fun closeDatabase() { database.close() }

    private fun observation(source: SourceType, key: String, value: CaptureFields = pickup, at: Long = 100L) =
        Observation(source, key, value, at, at + 50)

    @Test fun inboxAndBroadcastReplayAcrossEitherTimestampInBothOrders() = runBlocking {
        val body = "取件码 123456、654321"
        val date = 300_000L
        for (historyFirst in listOf(true, false)) {
            for (dateSent in listOf(0L, date - 10_000L)) {
                for (broadcastAt in listOf(date, dateSent.takeIf { it > 0 } ?: date).distinct()) {
                    val address = "fixture-$historyFirst-$dateSent-$broadcastAt"
                    val history = smsObservations(address, body, date, sourceKeyAt = dateSent.takeIf { it > 0 } ?: date,
                        receivedAt = date, fromHistory = true)
                    val broadcast = smsObservations(address, body, broadcastAt)
                    val (first, second) = if (historyFirst) history to broadcast else broadcast to history
                    assertEquals(2, repository.capture(first))
                    val original = repository.captureOutcome(first).matchedParcelIds
                    assertEquals(2, original.size)
                    val picked = original.first()
                    assertTrue(repository.markPickedUp(picked, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(picked)).pickupRevision))
                    val replay = repository.captureOutcome(second)
                    assertEquals(0, replay.events)
                    assertEquals(original, replay.matchedParcelIds)
                    assertEquals(UserPickupState.PICKED_UP, repository.find(picked)?.userPickupState)
                    val waiting = repository.find((original - picked).single())
                    assertEquals(date, waiting?.pickupEvidenceAt)
                    assertEquals(UserPickupState.WAITING_PICKUP, waiting?.userPickupState)
                }
            }
        }
        assertEquals(12, repository.snapshot().size)
    }

    @Test fun historicalReplayCorrectsOldWaitingEvidenceAndPreservesAnIdenticalSmsSentAnotherDay() = runBlocking {
        val sender = "106fixture"
        val body = "取件码123456，1000米"
        val date = 10_000L
        val dateSent = date - 500
        val previous = SmsPickupParser.parsePreviousSms(body, false).first()
        repository.capture(listOf(Observation(SourceType.SMS, "$sender:$dateSent", previous, dateSent,
            contentFingerprint = fingerprintOf(fingerprintOf(body), previous.fingerprint()))))
        val old = repository.snapshot().single().parcel
        val history = smsObservations(sender, body, date, sourceKeyAt = dateSent, receivedAt = date, fromHistory = true)
        val replay = repository.captureOutcome(history)
        assertEquals(0, replay.events)
        assertEquals(1, replay.updatedParcels)
        assertEquals(setOf(old.parcelId), replay.matchedParcelIds)
        assertEquals(date, repository.find(old.parcelId)?.pickupEvidenceAt)
        assertEquals(UserPickupState.WAITING_PICKUP, repository.find(old.parcelId)?.userPickupState)
        val tomorrow = date + 86_400_000L
        assertEquals(1, repository.capture(smsObservations(sender, body, tomorrow)))
        assertEquals(2, repository.snapshot().size)
    }

    @Test fun historicalSmsWithLegitimateXReusesLegacyPickedUpRecord() = runBlocking {
        val sender = "fixture"
        val body = "【邮政】运单号 EX012345678CN，驿站：东门，取件码000623"
        val previous = SmsPickupParser.parsePreviousSms(body, false).single()
        assertNull(previous.trackingNumber)
        repository.capture(listOf(Observation(SourceType.SMS, "$sender:100", previous, 100,
            contentFingerprint = fingerprintOf(fingerprintOf(body), previous.fingerprint()))))
        val saved = repository.snapshot().single().parcel
        assertTrue(repository.markPickedUp(saved.parcelId, saved.userPickupState, saved.pickupRevision))
        val replay = repository.captureOutcome(smsObservations(sender, body, 100, fromHistory = true))
        assertEquals(0, replay.events)
        assertEquals(1, replay.updatedParcels)
        val row = repository.snapshot().single().parcel
        assertEquals(saved.parcelId, row.parcelId)
        assertEquals("EX012345678CN", row.normalizedTrackingNumber)
        assertEquals(UserPickupState.PICKED_UP, row.userPickupState)
        assertEquals(saved.pickupRevision + 1, row.pickupRevision)
    }

    @Test fun expiredSmsCleanupDeletesOnlyRecoverableGroupsAndPreservesOrdinaryDeletionTombstones() = runBlocking {
        var refreshes = 0
        repository = ExpressRepository(database, onChanged = { refreshes++ })
        val cutoff = 100L
        fun sms(body: String, at: Long = 50L, sent: Long = at) = smsObservations(
            "106fixture", body, at, sourceKeyAt = sent, receivedAt = at, fromHistory = true
        )
        val expired = sms("取件码 100101", sent = 40L)
        val multi = sms("取件码 100102、100103", at = 51L, sent = 41L)
        val manuallyDeleted = sms("取件码 100104", at = 52L, sent = 42L)
        val recent = sms("取件码 100105", at = cutoff)
        val tracked = sms("顺丰快递 运单号 SF1490827361542，取件码100108", at = 53L)
        val mixed = sms("取件码100109", at = 54L)
        for (batch in listOf(expired, multi, manuallyDeleted, recent, tracked, mixed)) repository.capture(batch)
        repository.capture(listOf(
            observation(SourceType.MANUAL, "manual", pickup.copy(pickupCode = "100106"), 60L),
            observation(SourceType.ACCESSIBILITY, "screen", pickup.copy(pickupCode = "100107"), 61L),
            observation(SourceType.NOTIFICATION, "mixed", mixed.single().fields, 54L),
            observation(SourceType.DEMO, "demo", pickup.copy(pickupCode = "100110"), 62L)
        ))
        val oldMixed = repository.snapshot().filter { it.parcel.pickupCode == "100109" }
        val smsMixed = oldMixed.single { database.parcels().captureSources(it.parcel.parcelId) == listOf(SourceType.SMS) }
        val noticeMixed = oldMixed.single { it != smsMixed }
        database.parcels().moveEvents(noticeMixed.parcel.parcelId, smsMixed.parcel.parcelId)
        database.parcels().delete(noticeMixed.parcel.parcelId)
        val before = repository.snapshot().associateBy { it.parcel.pickupCode }
        assertNotNull(before.getValue("100108").parcel.normalizedTrackingNumber)
        assertEquals(setOf(SourceType.SMS, SourceType.NOTIFICATION),
            database.parcels().captureSources(before.getValue("100109").parcel.parcelId).toSet())
        val picked = before.getValue("100102").parcel.parcelId
        assertTrue(repository.markPickedUp(picked, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(picked)).pickupRevision))
        repository.delete(before.getValue("100104").parcel.parcelId)
        val tombstone = manuallyDeleted.single()
        val key = fingerprintOf(tombstone.sourceKey)
        assertNull(database.parcels().event(SourceType.SMS, key, tombstone.contentFingerprint)?.parcelId)
        refreshes = 0
        assertEquals(PruneResult(1, 1), repository.pruneExpiredSmsWaitingParcels(cutoff))
        assertEquals(1, refreshes)
        val kept = repository.snapshot().map { it.parcel }
        assertEquals(before.keys - setOf("100101", "100104"), kept.map { it.pickupCode }.toSet())
        assertEquals(UserPickupState.PICKED_UP, repository.find(picked)?.userPickupState)
        assertEquals(UserPickupState.WAITING_PICKUP, repository.find(before.getValue("100103").parcel.parcelId)?.userPickupState)
        assertNotNull(database.parcels().event(SourceType.SMS, key, tombstone.contentFingerprint))
        assertEquals(0, repository.capture(manuallyDeleted))
        assertEquals(PruneResult(0, 1), repository.pruneExpiredSmsWaitingParcels(cutoff))
        assertEquals(1, refreshes)
        assertEquals(1, repository.capture(expired))
        val restored = repository.snapshot().single { it.parcel.pickupCode == "100101" }.parcel
        assertNotEquals(before.getValue("100101").parcel.parcelId, restored.parcelId)
        assertEquals(50L, restored.pickupEvidenceAt)
    }

    @Test fun widgetUsesPickupTimeBeforeUpdatedAtForSelectionAndOrdering() = runBlocking {
        repository.capture(listOf(
            observation(SourceType.MANUAL, "old", pickup.copy(pickupCode = "100101"), 100L).copy(receivedAt = 900L),
            observation(SourceType.MANUAL, "middle", pickup.copy(pickupCode = "100102"), 200L).copy(receivedAt = 800L),
            observation(SourceType.MANUAL, "latest", pickup.copy(pickupCode = "100103"), 300L).copy(receivedAt = 400L),
            observation(SourceType.MANUAL, "transit", CaptureFields(status = LogisticsStatus.IN_TRANSIT), 1000L)
        ))
        val widget = repository.widgetParcels.first()
        assertEquals(listOf("100103", "100102"), widget.map { it.pickupCode })
    }

    @Test fun manualClipboardAndSharedTextCompleteOfflineLifecycle() = runBlocking {
        val clip = SmsPickupParser.parseUserImport("００５１８８").single()
        val shared = SmsPickupParser.parseUserImport("【菜鸟驿站】驿站：东门服务台，取件码：017318").single()
        repository.capture(listOf(
            observation(SourceType.MANUAL, "manual", pickup),
            observation(SourceType.CLIPBOARD, "clipboard", clip),
            observation(SourceType.SHARE, "share", shared)
        ))
        val rows = repository.snapshot()
        assertEquals(setOf("000623", "005188", "017318"), rows.mapNotNull { it.parcel.pickupCode }.toSet())
        for (row in rows) {
            val id = row.parcel.parcelId
            assertTrue(repository.markPickedUp(id, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(id)).pickupRevision))
            assertEquals(UserPickupState.PICKED_UP, repository.find(id)?.userPickupState)
            repository.delete(id)
        }
        assertTrue(repository.snapshot().isEmpty())
    }

    @Test fun sameStationSameCodeAndSameOrderSplitRemainDistinct() = runBlocking {
        repository.capture(listOf(
            observation(SourceType.SMS, "sms-A"),
            observation(SourceType.SMS, "sms-B"),
            observation(SourceType.ACCESSIBILITY, "same-order", identified),
            observation(SourceType.ACCESSIBILITY, "same-order", identified.copy(trackingNumber = "00000012345679"))
        ))
        val rows = repository.snapshot()
        assertEquals(4, rows.size)
        assertEquals(4, rows.map { it.parcel.parcelId }.toSet().size)
        assertTrue(rows.all { it.nodes.size == 1 && it.parcel.userPickupState == UserPickupState.WAITING_PICKUP })
        assertEquals(4, database.parcels().eventCount())
    }

    @Test fun noEvidenceSameCodeRemainsDistinctDuringCaptureAndUpgrade() = runBlocking {
        repository.capture(listOf(
            observation(SourceType.SMS, "short-first", pickup.copy(pickupCode = "4321")),
            observation(SourceType.NOTIFICATION, "short-second", pickup.copy(pickupCode = "4321")),
            observation(SourceType.SMS, "long-first", pickup.copy(pickupCode = "03-2-84")),
            observation(SourceType.NOTIFICATION, "long-second", pickup.copy(pickupCode = "03-2-84", pickupStation = null))
        ))
        val ids = repository.snapshot().map { it.parcel.parcelId }.toSet()
        assertEquals(4, ids.size)
        assertEquals(0, repository.deduplicateExistingWaitingParcels())
        assertEquals(ids, repository.snapshot().map { it.parcel.parcelId }.toSet())

        val definite = observation(SourceType.SMS, "full-waybill", identified)
        repository.capture(listOf(definite))
        val survivor = repository.snapshot().single { it.parcel.normalizedTrackingNumber != null }.parcel
        database.parcels().insertParcel(survivor.copy(parcelId = "v2-duplicate", confirmedCarrierCode = null))
        assertEquals(1, repository.deduplicateExistingWaitingParcels())
        assertEquals(survivor.parcelId, repository.snapshot().single { it.parcel.normalizedTrackingNumber != null }.parcel.parcelId)
        assertEquals(5, repository.snapshot().size)
    }

    @Test fun revisionRejectsOldPickupAndUndoAndLateObservationsKeepPickedUpEvidence() = runBlocking {
        val before = repository.captureOutcome(listOf(observation(SourceType.SMS, "first", identified.copy(pickupStation = null))))
        val id = before.matchedParcelIds.single()
        val original = requireNotNull(repository.find(id))
        assertEquals(1L, original.pickupRevision)

        val corrected = identified.copy(pickupCode = "884921", pickupStation = null)
        repository.capture(listOf(observation(SourceType.NOTIFICATION, "same-instance", corrected)))
        val changed = requireNotNull(repository.find(id))
        assertEquals(original.pickupEvidenceAt, changed.pickupEvidenceAt)
        assertEquals(original.pickupRevision + 1, changed.pickupRevision)
        assertFalse(repository.markPickedUp(id, UserPickupState.WAITING_PICKUP, original.pickupRevision))
        assertTrue(repository.markPickedUp(id, UserPickupState.WAITING_PICKUP, changed.pickupRevision))
        val pickedRevision = changed.pickupRevision + 1

        repository.capture(listOf(
            observation(SourceType.NOTIFICATION, "same-instance", corrected.copy(
                trackingNumber = null, confirmedCarrierCode = null, pickupStation = "东门",
                sourceAppPackage = "com.cainiao.wireless"), 110),
            observation(SourceType.ACCESSIBILITY, "page", corrected.copy(
                confirmedCarrierCode = null, pickupCode = "884922", status = LogisticsStatus.DELIVERING), 120),
            observation(SourceType.SMS, "late", identified.copy(pickupCode = "884923"), 130)
        ))
        val picked = repository.snapshot().single()
        assertEquals(UserPickupState.PICKED_UP, picked.parcel.userPickupState)
        assertEquals("884921", picked.parcel.pickupCode)
        assertEquals(pickedRevision, picked.parcel.pickupRevision)
        assertEquals("东门", picked.parcel.pickupStation)
        assertEquals("com.cainiao.wireless", picked.parcel.sourceAppPackage)
        assertEquals(1, picked.nodes.size)
        assertEquals(5, database.parcels().eventCount())

        assertFalse(repository.undoMarkPickedUp(id, changed.pickupRevision))
        assertTrue(repository.undoMarkPickedUp(id, pickedRevision))
        assertFalse(repository.markPickedUp(id, UserPickupState.WAITING_PICKUP, changed.pickupRevision))
        assertTrue(repository.markPickedUp(id, UserPickupState.WAITING_PICKUP, pickedRevision + 1))
        assertFalse(repository.undoMarkPickedUp(id, pickedRevision))

        repository.capture(listOf(observation(SourceType.NOTIFICATION, "next-week",
            corrected.copy(trackingNumber = null, confirmedCarrierCode = null), 7 * 86_400_000L)))
        assertEquals(2, repository.snapshot().size)
        assertEquals(1, repository.waitingCount.first())
        assertEquals(UserPickupState.PICKED_UP, repository.find(id)?.userPickupState)
    }

    @Test fun conflictingActiveWaybillsDoNotAbsorbUnconfirmedImports() = runBlocking {
        val number = requireNotNull(identified.trackingNumber)
        val sf = pickup.copy(trackingNumber = number, confirmedCarrierCode = "SF")
        val yto = sf.copy(confirmedCarrierCode = "YTO")
        repository.capture(listOf(observation(SourceType.MANUAL, "sf", sf), observation(SourceType.MANUAL, "yto", yto)))
        val original = repository.snapshot().map { it.parcel }.toSet()
        val outcome = repository.captureOutcome(listOf(
            observation(SourceType.CLIPBOARD, "ambiguous", pickup.copy(trackingNumber = number))
        ))
        assertEquals(1, outcome.insertedParcels)
        assertTrue(repository.snapshot().map { it.parcel }.containsAll(original))
        assertNull(repository.find(outcome.matchedParcelIds.single())?.confirmedCarrierCode)
    }

    @Test fun concurrentSmsAndNotificationUseOneStrongIdentityAndTwoEvents() = runBlocking {
        listOf(SourceType.SMS, SourceType.NOTIFICATION).map { source ->
            async(Dispatchers.Default) {
                repeat(4) { repository.capture(listOf(observation(source, "key", identified))) }
            }
        }.awaitAll()
        val row = repository.snapshot().single()
        assertEquals("00000012345678", row.parcel.normalizedTrackingNumber)
        assertEquals(1, row.nodes.size)
        assertEquals(2, database.parcels().eventCount())
    }

    @Test fun notificationUpdatesAndConflictingReuseOfKey() = runBlocking {
        repository.capture(listOf(observation(SourceType.NOTIFICATION, "notify")))
        val original = repository.snapshot().single().parcel.parcelId
        val update = observation(SourceType.NOTIFICATION, "notify", pickup.copy(pickupShelf = "A5"), 200)
        assertEquals(1, repository.capture(listOf(update)))
        assertEquals(0, repository.capture(listOf(update)))
        assertEquals("A5", repository.find(original)?.pickupShelf)
        repository.capture(listOf(observation(SourceType.NOTIFICATION, "notify", pickup.copy(pickupCode = "884921"), 300)))
        assertEquals(2, repository.snapshot().size)
        assertEquals(3, database.parcels().eventCount())
    }

    @Test fun historyReplayOldActionAndLateDeliveryCannotReopenPickedUpParcel() = runBlocking {
        val origin = smsObservations("123456", "【顺丰】驿站：青禾路驿站，取件码000623，运单号00000012345678", 220)
        repository.capture(origin)
        val first = repository.snapshot().single().parcel.parcelId
        assertTrue(repository.markPickedUp(first, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(first)).pickupRevision))
        repository.capture(listOf(observation(SourceType.MANUAL, "next", pickup, 240)))
        val next = repository.snapshot().single { it.parcel.parcelId != first }.parcel.parcelId
        assertEquals(0, repository.capture(smsObservations("123456", "【顺丰】驿站：青禾路驿站，取件码000623，运单号00000012345678", 220)))
        assertFalse(repository.markPickedUp(first, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(first)).pickupRevision))
        assertFalse(repository.markPickedUp(next, UserPickupState.PICKED_UP, requireNotNull(repository.find(next)).pickupRevision))
        val late = identified.copy(pickupCode = null, pickupStation = null, status = LogisticsStatus.DELIVERING)
        repository.capture(listOf(observation(SourceType.NOTIFICATION, "event-1", late, 150)))
        repository.capture(listOf(observation(SourceType.NOTIFICATION, "event-2", late.copy(nodeCity = "杭州"), 260)))
        val rows = repository.snapshot()
        assertEquals(2, rows.size)
        assertEquals(UserPickupState.PICKED_UP, repository.find(first)?.userPickupState)
        assertEquals(UserPickupState.WAITING_PICKUP, repository.find(next)?.userPickupState)
        assertEquals(1, rows.single { it.parcel.parcelId == first }.nodes.size)
        assertEquals(2, database.parcels().eventCount())
        repository.delete(first)
        assertEquals(0, repository.capture(origin))
        assertNull(repository.find(first))
        assertEquals(next, repository.snapshot().single().parcel.parcelId)
    }

    @Test fun signedAtStationStillRequiresPickupAndDemoIsIsolated() = runBlocking {
        val signed = identified.copy(status = LogisticsStatus.SIGNED)
        repository.capture(listOf(
            observation(SourceType.NOTIFICATION, "signed", signed, 700),
            observation(SourceType.SMS, "arrived", identified, 710),
            observation(SourceType.DEMO, "demo", identified, 720)
        ))
        val real = repository.snapshot().single { !it.parcel.isDemo }
        assertEquals(LogisticsStatus.SIGNED, real.parcel.logisticsStatus)
        assertEquals(UserPickupState.WAITING_PICKUP, real.parcel.userPickupState)
        assertTrue(pickupParcels(repository.snapshot()).contains(real))
        assertEquals(real.parcel.parcelId, repository.widgetParcels.first().single().parcelId)
        assertEquals(1, repository.waitingCount.first())
        assertTrue(repository.markPickedUp(real.parcel.parcelId, UserPickupState.WAITING_PICKUP, real.parcel.pickupRevision))
        assertEquals(0, repository.waitingCount.first())
        assertTrue(repository.undoMarkPickedUp(real.parcel.parcelId, real.parcel.pickupRevision + 1))
        assertEquals(1, repository.waitingCount.first())
        repository.clearDemo()
        assertEquals(real.parcel.parcelId, repository.snapshot().single().parcel.parcelId)
    }

    @Test fun maskedParcelsWithTheSameVisiblePrefixNeverMerge() = runBlocking {
        val messages = listOf(
            "【顺丰】运单号：SF00001234…6789，正在派送，驿站取件码000623",
            "【顺丰】运单号：SF00001234...9876，正在派送，驿站取件码000624",
            "【圆通】运单号：YT12345678****9876，驿站取件码000625",
            "【圆通】运单号：YT12345678****6789，驿站取件码000626"
        )
        for ((index, message) in messages.withIndex()) {
            val parsed = SmsPickupParser.parse(message).single()
            assertNotNull(parsed.confirmedCarrierCode)
            assertNull(parsed.trackingNumber)
            assertEquals(1, repository.capture(listOf(observation(SourceType.SMS, "mask-$index", parsed))))
        }
        assertEquals(4, repository.snapshot().size)
        assertTrue(repository.snapshot().all { it.parcel.normalizedTrackingNumber == null })
        assertEquals(4, database.parcels().eventCount())
    }

    @Test fun stationIsCleanAtParseStorageAndMapExitEvenForLegacyRows() = runBlocking {
        val parsed = SmsPickupParser.parse("驿站：东门 取件码000623 手机尾号0051").single()
        assertEquals("东门", parsed.pickupStation)
        val dirty = "东门 取件码000623 手机尾号0051"
        repository.capture(listOf(observation(SourceType.MANUAL, "dirty", parsed.copy(pickupStation = dirty))))
        val stored = repository.snapshot().single().parcel
        assertEquals("东门", stored.pickupStation)
        for (row in listOf(stored, stored.copy(pickupStation = dirty), stored.copy(pickupStation = "东门0006230051"))) {
            database.parcels().updateParcel(row)
            val intent = stationMapIntent(repository.find(row.parcelId)!!, "0051")!!
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("geo:0,0?q=东门", Uri.decode(intent.dataString))
            assertFalse(intent.dataString.orEmpty().contains("000623"))
            assertFalse(intent.dataString.orEmpty().contains("0051"))
        }
        assertNull(stationMapIntent(stored.copy(pickupStation = "000623 0051"), "0051"))
        assertNull(stationMapIntent(stored.copy(pickupStation = "手机尾号0051 东门"), "0051"))
    }

    @Test fun newlineAndTruncatedWaybillsWithTheSamePrefixStaySeparate() = runBlocking {
        val message = "【顺丰】正在派送，驿站：东门，取件码000623，运单号：SF00001234"
        val cut = " ".repeat(SmsPickupParser.MAX_TEXT - message.length) + message
        val fixtures = listOf("$message\n****6789", "$cut…6789")
        for ((index, text) in fixtures.withIndex()) {
            val observation = smsObservations("fixture", text, 100L + index).single()
            assertEquals("SF", observation.fields.confirmedCarrierCode)
            assertNull(observation.fields.trackingNumber)
            assertEquals(1, repository.capture(listOf(observation)))
        }
        val rows = repository.snapshot().map { it.parcel }
        assertEquals(2, rows.map { it.parcelId }.toSet().size)
        assertTrue(rows.all { it.pickupCode == "000623" && it.normalizedTrackingNumber == null })
    }

    @Test fun waybillsWithOnlyTrailingMasksNeverMergeTheTwoRoomParcels() = runBlocking {
        val message = "【顺丰】正在派送，驿站：东门，取件码000623，运单号：SF1234567890"
        val first = SmsPickupParser.parse("$message\n****").single()
        val second = SmsPickupParser.parseUserImport("$message\nxxxx").single()
        assertEquals(2, repository.capture(listOf(
            observation(SourceType.SMS, "first", first),
            observation(SourceType.CLIPBOARD, "second", second)
        )))
        val parcels = repository.snapshot().map { it.parcel }
        assertEquals(2, parcels.size)
        assertEquals(2, parcels.map { it.parcelId }.toSet().size)
        assertTrue(parcels.all {
            it.normalizedTrackingNumber == null && it.confirmedCarrierCode == "SF" && it.pickupCode == "000623"
        })
        assertEquals(2, database.parcels().eventCount())
    }

    @Test fun notificationFieldLimitCannotTurnAMaskedPrefixIntoAWaybill() {
        val message = "【顺丰】正在派送，驿站：东门，取件码000623，运单号：SF00001234"
        val text = " ".repeat(1600 - message.length) + message + "…6789"
        val inbox = NotificationInbox()
        val notification = notice(100, "fixture")
        notification.notification.extras.putCharSequence(Notification.EXTRA_TEXT, text)
        inbox.offer(notification)
        val fields = (inbox.tryTake() as IncomingNotification).fields(emptyList()).single()
        assertEquals("SF", fields.confirmedCarrierCode)
        assertNull(fields.trackingNumber)
    }

    @Test fun smsCutAfterOneMaskKeepsTheParcelsSeparate() = assertMaskedSmsStaySeparateAtCut(1)
    @Test fun smsCutAfterTwoMasksKeepsTheParcelsSeparate() = assertMaskedSmsStaySeparateAtCut(2)
    @Test fun smsCutAfterThreeMasksKeepsTheParcelsSeparate() = assertMaskedSmsStaySeparateAtCut(3)
    @Test fun smsCutAfterFourMasksKeepsTheParcelsSeparate() = assertMaskedSmsStaySeparateAtCut(4)

    private fun assertMaskedSmsStaySeparateAtCut(maskCount: Int) = runBlocking {
        val message = "【顺丰】正在派送，驿站：东门，取件码000623，运单号：SF00001234\n"
        val prefix = message.padStart(SmsPickupParser.MAX_TEXT - maskCount)
        val observations = listOf("6789", "9876").mapIndexed { index, tail ->
            val body = "$prefix****$tail"
            assertEquals("\n" + "*".repeat(maskCount), body.take(SmsPickupParser.MAX_TEXT).takeLast(maskCount + 1))
            smsObservations("fixture", body, 100L + index).single()
        }
        repository.capture(observations)

        val parcels = repository.snapshot().map { it.parcel }
        assertEquals(2, parcels.map { it.parcelId }.toSet().size)
        for (parcel in parcels) {
            assertEquals("000623", parcel.pickupCode)
            assertNull(parcel.normalizedTrackingNumber)
        }
        for (observation in observations) {
            assertEquals("SF", observation.fields.confirmedCarrierCode)
            assertNull(observation.fields.trackingNumber)
        }
    }

    @Test fun credentialsWithExpandedLabelsAndSplitTokensStayOutOfRoomAndMap() = runBlocking {
        repository = ExpressRepository(database, readPhoneTail4 = { "0051" })
        val delivery = SmsPickupParser.parse("【顺丰】运单号：SF0000123456789，正在派送，驿站：东门 柜门密码AB1C，取件码006231").single()
        assertEquals("SF0000123456789", delivery.trackingNumber)
        assertEquals(LogisticsStatus.ARRIVED_STATION, delivery.status)
        assertEquals("东门", delivery.pickupStation)
        val splitCode = SmsPickupParser.parse("驿站：东门 A B 1 C，取件码AB1C").single()
        assertEquals("AB1C", splitCode.pickupCode)
        assertEquals("东门", splitCode.pickupStation)

        val fixtures = listOf(
            delivery to "东门 柜门密码AB1C",
            splitCode to "东门 A B 1 C",
            splitCode to "东门 A·Ｂ_１－Ｃ",
            pickup to "东门 00·51",
            pickup to "东门 0　0 5_1"
        )
        for ((index, fixture) in fixtures.withIndex()) {
            val (parsed, dirty) = fixture
            repository.capture(listOf(observation(SourceType.SMS, "station-$index", parsed.copy(pickupStation = dirty))))
            val row = repository.snapshot().single().parcel
            assertEquals("东门", repository.find(row.parcelId)?.pickupStation)
            assertEquals("geo:0,0?q=东门", Uri.decode(stationMapIntent(row, "0051")!!.dataString))
            database.parcels().updateParcel(row.copy(pickupStation = dirty))
            val legacyIntent = stationMapIntent(repository.find(row.parcelId)!!, "0051")!!
            assertEquals(Intent.ACTION_VIEW, legacyIntent.action)
            assertEquals("geo:0,0?q=东门", Uri.decode(legacyIntent.dataString))
            repository.delete(row.parcelId)
        }
    }

    @Test fun formatControlsCannotSmuggleCredentialsIntoRoomOrTheMapQuery() = runBlocking {
        repository = ExpressRepository(database, readPhoneTail4 = { "0051" })
        for (control in listOf('\u200B', '\u200C', '\u200D', '\u2060', '\uFEFF', '\u00AD')) {
            val fixtures = listOf("东门驿站 00${control}51", "东门驿站 082${control}491")
            for (dirty in fixtures) {
                val fields = pickup.copy(pickupStation = dirty, pickupCode = "082491")
                assertEquals("东门驿站", StationSanitizer.clean(dirty, "0051", fields.pickupCode))
                assertEquals("东门驿站", StationSanitizer.forMapQuery(dirty, "0051", fields.pickupCode))
                repository.capture(listOf(observation(SourceType.MANUAL, "station-$dirty", fields)))
                val stored = repository.snapshot().single().parcel
                assertEquals("东门驿站", stored.pickupStation)
                assertEquals("geo:0,0?q=东门驿站", Uri.decode(stationMapIntent(stored, "0051")!!.dataString))
                database.parcels().updateParcel(stored.copy(pickupStation = dirty))
                val legacy = repository.find(stored.parcelId)!!
                val intent = stationMapIntent(legacy, "0051")!!
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals("geo:0,0?q=东门驿站", Uri.decode(intent.dataString))
                repository.delete(stored.parcelId)
            }
        }
        assertNull(StationSanitizer.forMapQuery("东门驿站 082\u200B491"))
    }

    @Test fun ambiguousCredentialsSuppressTheMapIntent() = runBlocking {
        repository.capture(listOf(observation(SourceType.MANUAL, "station")))
        val row = repository.snapshot().single().parcel
        for (dirty in listOf("东门 AB1C", "东门 A B 1 C", "东门 00·51", "东门 0 0 5 1", "东门\uFFFC")) {
            database.parcels().updateParcel(row.copy(pickupStation = dirty))
            assertNull(dirty, stationMapIntent(repository.find(row.parcelId)!!, ""))
        }
    }

    @Test fun notificationKeyReplaysDuringActivityAndCanBeReusedAfterRemoval() = runBlocking {
        val instances = NotificationInstances()
        val inbox = NotificationInbox(instances = instances)
        val text = "驿站：青禾路驿站，取件码000623"
        val first = notice(123456, text)
        val sameTextUpdate = notice(first.postTime + 200, text)
        val changed = notice(first.postTime + 300, "$text，货架号A5")
        val next = notice(first.postTime + 86_400_000, text)
        assertEquals(first.key, next.key)

        suspend fun capture(notification: StatusBarNotification): Pair<String, Int> {
            inbox.offer(notification)
            return requireNotNull(processNotification(inbox, notification.postTime + 1))
        }
        val (originalSourceKey, inserted) = capture(first)
        assertEquals(1, inserted)
        assertEquals(originalSourceKey to 0, capture(first))
        assertEquals(originalSourceKey to 0, capture(sameTextUpdate))
        assertEquals(originalSourceKey to 1, capture(changed))
        assertEquals(originalSourceKey to 0, capture(changed))
        val original = repository.snapshot().single().parcel
        assertEquals("A5", original.pickupShelf)
        assertTrue(repository.markPickedUp(original.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(repository.find(original.parcelId)).pickupRevision))

        inbox.remove(changed)
        processNotification(inbox, changed.postTime + 1)
        val (newSourceKey, newInsert) = capture(next)
        assertNotEquals(originalSourceKey, newSourceKey)
        assertEquals(1, newInsert)
        assertEquals(newSourceKey to 0, capture(next))
        val newParcel = repository.snapshot().single { it.parcel.parcelId != original.parcelId }.parcel
        assertEquals(original.pickupStation, newParcel.pickupStation)
        assertEquals(original.pickupCode, newParcel.pickupCode)
        assertEquals(UserPickupState.WAITING_PICKUP, newParcel.userPickupState)
        assertEquals(UserPickupState.PICKED_UP, repository.find(original.parcelId)?.userPickupState)
        assertEquals(3, database.parcels().eventCount())

        inbox.remove(next)
        processNotification(inbox, next.postTime + 1)
        val (sameMillisecondKey, sameMillisecondInsert) = capture(next)
        assertNotEquals(newSourceKey, sameMillisecondKey)
        assertEquals(1, sameMillisecondInsert)
        assertEquals(sameMillisecondKey to 0, capture(next))
        assertEquals(3, repository.snapshot().size)
        assertEquals(4, database.parcels().eventCount())
    }

    @Test fun persistedNotificationOriginSurvivesRestartAndOnlyAbsenceStartsANewParcel() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val text = "驿站：青禾路驿站，取件码000623"
        val first = notice(100, text)
        val updated = notice(200, "$text，货架号A5")
        var instances = NotificationInstances(NotificationSessionStore(context))
        var inbox = NotificationInbox(instances = instances)

        suspend fun capture(notification: StatusBarNotification): Pair<String, Int> {
            inbox.offer(notification)
            return requireNotNull(processNotification(inbox, notification.postTime + 1))
        }

        val (sourceKey, inserted) = capture(first)
        assertEquals(1, inserted)
        assertEquals(sourceKey to 1, capture(updated))
        val original = repository.snapshot().single().parcel
        assertNull(original.normalizedTrackingNumber)
        val active = requireNotNull(NotificationSessionStore(context).load().getValue(fingerprintOf(first.key)).active)
        assertEquals(100L, active.originPostTime)
        assertEquals(200L, active.lastSeenPostTime)
        val storage = context.noBackupFilesDir.resolve("notification_sessions.json").readText()
        assertFalse(storage.contains(first.key))
        assertFalse(storage.contains("青禾路驿站"))
        assertFalse(storage.contains("000623"))

        instances = NotificationInstances(NotificationSessionStore(context))
        inbox = NotificationInbox(instances = instances)
        inbox.reconcile(arrayOf(updated))
        processNotification(inbox, 201)
        assertEquals(sourceKey to 0, capture(updated))
        val unseenUpdate = notice(300, "$text，货架号A5")
        inbox.reconcile(arrayOf(unseenUpdate))
        processNotification(inbox, 301)
        assertEquals(sourceKey to 0, capture(unseenUpdate))
        assertEquals(original.parcelId, repository.snapshot().single().parcel.parcelId)
        assertEquals(2, database.parcels().eventCount())

        inbox.reconcile(emptyArray())
        processNotification(inbox, 302)
        instances = NotificationInstances(NotificationSessionStore(context))
        inbox = NotificationInbox(instances = instances)
        assertEquals(1L, NotificationSessionStore(context).load().getValue(fingerprintOf(first.key)).generation)
        val (newKey, newInsert) = capture(unseenUpdate)
        assertNotEquals(sourceKey, newKey)
        assertEquals(1, newInsert)
        assertEquals(newKey to 0, capture(unseenUpdate))
        val rows = repository.snapshot().map { it.parcel }
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.pickupCode == original.pickupCode && it.pickupStation == original.pickupStation })
        assertEquals(3, database.parcels().eventCount())
    }

    @Test fun notificationBackfillOffersActiveAllowlistedBodiesAfterReconciliationAndIsIdempotent() = runBlocking {
        val inbox = NotificationInbox()
        val active = arrayOf(
            notice(100, "取件码000623，驿站：东门"),
            notice(101, "取件码000624，驿站：东门", publisher = "com.unverified.express")
        )
        repeat(2) { run ->
            inbox.backfill(active)
            val reconciliation = requireNotNull(inbox.tryTake())
            assertTrue(reconciliation is com.expressradar.hyper.capture.NotificationEvent.Reconciled)
            assertNull(inbox.process(reconciliation, repository, { UserPreferences() }, 200))
            assertEquals(if (run == 0) 1 else 0, processNotification(inbox, 200)?.second)
            assertNull(inbox.tryTake())
        }
        assertEquals("000623", repository.snapshot().single().parcel.pickupCode)
    }

    @Test fun notificationInboxCountsOnlyOverloadAndPreservesQueuedEvents() {
        val inbox = NotificationInbox(capacity = 2)
        repeat(5) { inbox.offer(notice(it.toLong(), "驿站：东门，取件码000623", id = it)) }
        assertEquals(3L, inbox.droppedCount)
        assertEquals(0L, (inbox.tryTake() as IncomingNotification).identity.postTime)
        assertEquals(1L, (inbox.tryTake() as IncomingNotification).identity.postTime)
        inbox.offer(notice(6, "驿站：东门，取件码000624"))
        assertEquals(6L, (inbox.tryTake() as IncomingNotification).identity.postTime)
        inbox.close()
        inbox.offer(notice(7, "驿站：东门，取件码000625"))
        assertEquals(3L, inbox.droppedCount)
    }

    @Test fun notificationAdmissionKeepsPrivateAndDisabledPostsOutOfRoomAndSessions() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = NotificationSessionStore(app)
        val inbox = NotificationInbox(ownPackage = app.packageName, instances = NotificationInstances(store))
        val alipay = IncomingNotification.ALIPAY
        val zto = "cn.beekee.zhongtong"
        val yunda = "com.yunda.app"
        val logistics = "【菜鸟驿站】包裹已到，取件码 003651，驿站：东门"
        val enabled = UserPreferences(enabled = setOf(CaptureSwitch.NOTIFICATIONS))
        val rejected = listOf(
            notice(1, "付款成功，金额 18.80 元", publisher = alipay),
            notice(2, "花呗账单自动扣款，余额已更新", publisher = alipay),
            notice(3, "实付 ￥18.00", publisher = alipay),
            notice(4, "请在小程序输入登录验证码 003651", publisher = alipay),
            notice(5, "$logistics，已收款 5 元", publisher = alipay),
            notice(6, logistics, publisher = alipay, title = "账单提醒"),
            notice(7, logistics, publisher = alipay, bigText = "消费 19.90 元"),
            notice(8, logistics, publisher = alipay, lines = listOf("红包到账")),
            notice(9, "待取件，取件码 ****51", publisher = alipay, title = "丰巢"),
            notice(10, "003651", publisher = alipay, title = "菜鸟取件码"),
            notice(11, "包裹消息已隐藏", publisher = alipay, title = "支付宝"),
            notice(12, "包裹已到，取件码 003651，登录验证 887633", publisher = zto),
            notice(13, "包裹已到，取件码 003651，运费待付", publisher = yunda),
            notice(14, logistics, publisher = app.packageName),
            notice(15, logistics, publisher = "com.unverified.express"),
            notice(16, logistics, publisher = alipay, groupSummary = true),
            notice(17, logistics, publisher = alipay, bigText = "片段".repeat(1000) + "转账")
        )
        for (item in rejected) {
            inbox.offer(item)
            inbox.tryTake()?.let { assertNull(inbox.process(it, repository, { enabled }, 100)) }
        }
        inbox.offer(notice(18, logistics, publisher = alipay))
        assertNull(inbox.process(requireNotNull(inbox.tryTake()), repository, { UserPreferences() }, 100))
        inbox.offer(notice(19, logistics, publisher = alipay))
        var reads = 0
        val revoked = inbox.process(requireNotNull(inbox.tryTake()), repository, {
            if (reads++ == 0) enabled else UserPreferences()
        }, 100)
        assertEquals(0, revoked?.second)
        assertEquals(0, database.parcels().eventCount())
        assertEquals(0, nodeCount())
        assertTrue(repository.snapshot().isEmpty())
        assertTrue(store.load().isEmpty())

        val admitted = listOf(
            notice(100, logistics, id = 100, publisher = alipay, title = "支付宝 · 菜鸟"),
            notice(101, "【支付宝】丰巢快递已入柜，取件码 003652", id = 101, publisher = alipay, title = "支付宝 · 丰巢"),
            notice(102, "【中通快递】已到驿站，取件码 003653", publisher = zto),
            notice(103, "【韵达快递】包裹已到，3-2-1894 请及时取件", publisher = yunda)
        )
        for (item in admitted) {
            inbox.offer(item)
            assertEquals(1, inbox.process(requireNotNull(inbox.tryTake()), repository, { enabled }, 200)?.second)
        }
        assertEquals(setOf("003651", "003652", "003653", "3-2-1894"),
            repository.snapshot().mapNotNull { it.parcel.pickupCode }.toSet())
        assertEquals(4, database.parcels().eventCount())
        assertEquals(4, nodeCount())
        assertEquals(4, store.load().values.count { it.active != null })
    }

    @Test fun notificationOrderingAndTemplateRulesSurviveRapidRemovalAndRepost() = runBlocking {
        val store = NotificationSessionStore(RuntimeEnvironment.getApplication())
        val inbox = NotificationInbox(instances = NotificationInstances(store))
        val rule = CustomPickupRule(name = "物流模板", keyword = "包裹", codePrefix = "凭证：", codeSuffix = "领取")
        val prefs = UserPreferences(enabled = setOf(CaptureSwitch.NOTIFICATIONS), customRules = listOf(rule))
        val notice = notice(100, "包裹已到，凭证：001923领取", publisher = "cn.beekee.zhongtong")
        inbox.offer(notice)
        inbox.remove(notice)
        inbox.offer(notice)
        val first = inbox.process(requireNotNull(inbox.tryTake()), repository, { prefs }, 200)
        assertNull(inbox.process(requireNotNull(inbox.tryTake()), repository, { prefs }, 201))
        val second = inbox.process(requireNotNull(inbox.tryTake()), repository, { prefs }, 202)
        assertNotEquals(first?.first, second?.first)
        assertEquals(1, first?.second)
        assertEquals(1, second?.second)
        assertEquals(2, database.parcels().eventCount())
        assertEquals(2, repository.snapshot().size)
        assertEquals(1L, store.load().values.single().generation)
    }

    @Test fun alipayMixedFinancialPostsNeverWriteRoomOrStartASession() = runBlocking {
        val store = NotificationSessionStore(RuntimeEnvironment.getApplication())
        val inbox = NotificationInbox(instances = NotificationInstances(store))
        val publisher = IncomingNotification.ALIPAY
        val logistics = "包裹已到，取件码 003651"
        val mixedBodies = listOf(
            "本期还款已结清。菜鸟包裹已到，取件码 003651",
            "包裹已到，取件码 003651，实付 USD 18.80",
            "$logistics，usd 18.80",
            "$logistics，18.80 港币",
            "$logistics，\$18.80"
        )
        suspend fun assertCounts(expected: Int) {
            val parcels = database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM parcels").use {
                check(it.moveToFirst())
                it.getInt(0)
            }
            assertEquals(expected, parcels)
            assertEquals(expected, nodeCount())
            assertEquals(expected, database.parcels().eventCount())
            assertEquals(expected, store.load().values.count { it.active != null })
        }
        mixedBodies.forEachIndexed { index, body ->
            inbox.offer(notice(index.toLong(), body, id = index, publisher = publisher))
            assertNull(body, processNotification(inbox, 100))
            assertCounts(0)
        }
        inbox.offer(notice(101, logistics, id = 100, publisher = publisher))
        assertEquals(1, processNotification(inbox, 102)?.second)
        assertCounts(1)
        assertEquals("003651", repository.snapshot().single().parcel.pickupCode)
    }

    @Test fun notificationExpandedBodyPreventsPairingACollapsedPreviewWithMultipleCodes() = runBlocking {
        val inbox = NotificationInbox()
        val first = "取件码 003651，运单号 SF0000123456789"
        val full = "取件码 003651、003652，运单号 SF0000123456789，运单号 JD0000123456789"
        inbox.offer(notice(100, first, publisher = IncomingNotification.ALIPAY, title = "支付宝 · 菜鸟", bigText = full))
        assertEquals(2, processNotification(inbox, 200)?.second)
        val parcels = repository.snapshot().map { it.parcel }
        assertEquals(2, parcels.size)
        assertTrue(parcels.all { it.pickupCode != null && it.normalizedTrackingNumber == null })
        assertTrue(parcels.none { it.confirmedCarrierCode != null })
    }

    private fun nodeCount() = database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM tracking_nodes").use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private suspend fun processNotification(inbox: NotificationInbox, at: Long) =
        inbox.process(requireNotNull(inbox.tryTake()), repository,
            { UserPreferences(enabled = setOf(CaptureSwitch.NOTIFICATIONS)) }, at)

    @Test fun widgetProjectionOnlyContainsWaitingCodesAndCapsTheRows() = runBlocking {
        val dao = database.parcels()
        dao.insertParcel(ParcelEntity("legacy-transit", false, null, "SF", "SF000123456789",
            null, null, null, 0, LogisticsStatus.IN_TRANSIT, 200, UserPickupState.NOT_APPLICABLE, 200, 1000))
        repository.capture(listOf(
            observation(SourceType.MANUAL, "first", pickup, 300),
            observation(SourceType.MANUAL, "second", pickup.copy(pickupCode = "000624"), 400),
            observation(SourceType.MANUAL, "third", pickup.copy(pickupCode = "000625"), 500),
            observation(SourceType.DEMO, "demo", pickup, 600)
        ))
        val rows = repository.widgetParcels.first()
        val widget = WidgetDataSnapshot.from(rows, repository.waitingCount.first())
        assertEquals(listOf("000625", "000624"), widget.pickups.map { it.pickupCode })
        assertEquals(3, widget.totalWaitingCount)
        assertEquals("还有 1 件 · 共 3 件", widget.overflowLabel(2))
        assertEquals("还有 2 件 · 共 3 件", widget.overflowLabel(1))
        assertNull(widget.overflowLabel(3))
        assertTrue(repository.markPickedUp(rows.first().parcelId, UserPickupState.WAITING_PICKUP, rows.first().pickupRevision))
        assertEquals(listOf("000624", "000623"), repository.widgetParcels.first().map { it.pickupCode })
        assertEquals(4, pickupParcels(repository.snapshot()).size)
        assertNotNull(repository.find("legacy-transit"))
    }

    @Test fun customRuleSafelyCompletesOneLegacySmsButRespectsDeletion() = runBlocking {
        val at = 100L
        val body = "快件已发出，运单号 SF1490827361542，青禾驿站凭证：060821领取"
        val old = SmsPickupParser.parsePreviousSms(body, false).single()
        assertNull(old.pickupCode)
        val rule = CustomPickupRule(name = "青禾", keyword = "青禾驿站", codePrefix = "凭证：")
        for (deleted in listOf(false, true)) {
            val sender = "legacy-$deleted"
            val id = "legacy-$deleted"
            if (!deleted) database.parcels().insertParcel(ParcelEntity(
                id, false, null, null, old.trackingNumber, null, null, null, 0,
                old.status, at, UserPickupState.NOT_APPLICABLE, at, at
            ))
            database.parcels().insertEvent(CaptureEventEntity(
                sourceType = SourceType.SMS, sourceKey = fingerprintOf("$sender:$at"),
                contentFingerprint = fingerprintOf(fingerprintOf(body), old.fingerprint()),
                eventAt = at, receivedAt = at, parcelId = id.takeUnless { deleted }
            ))
            val scan = smsObservations(sender, body, at + 20, customRules = listOf(rule),
                sourceKeyAt = at, receivedAt = at + 20, fromHistory = true)
            assertEquals("060821", scan.single().fields.pickupCode)
            val result = repository.captureOutcome(scan)
            assertEquals(0, result.events)
            assertEquals(if (deleted) 0 else 1, result.updatedParcels)
            val broadcast = smsObservations(sender, body, at + 20, customRules = listOf(rule))
            assertEquals(0, repository.capture(broadcast))
        }
        val row = repository.snapshot().single().parcel
        assertEquals("legacy-false", row.parcelId)
        assertEquals("060821", row.pickupCode)
        assertEquals("SF1490827361542", row.normalizedTrackingNumber)
        assertEquals(120L, row.pickupEvidenceAt)
        assertEquals(UserPickupState.WAITING_PICKUP, row.userPickupState)
        assertEquals(1L, row.pickupRevision)
    }

    @Test fun transitOnlyAcrossCaptureSourcesWritesNeitherParcelNorEvent() = runBlocking {
        val body = "运单号：SF1490827361542，杭州市正在派送"
        assertTrue(smsObservations("106", body, 100L).isEmpty())
        assertTrue(SmsPickupParser.parseUserImport(body).isEmpty())
        assertTrue(SmsPickupParser.parseAutomaticImport(body).isEmpty())
        val app = ScreenTextLogisticsExtractor.PINDUODUO
        val screen = ScreenNode("物流详情", listOf(ScreenNode(body)))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, screen).isEmpty())
        val inbox = NotificationInbox()
        inbox.backfill(arrayOf(notice(100, body)))
        assertNull(processNotification(inbox, 200))
        assertNull(processNotification(inbox, 200))
        val fields = CaptureFields(trackingNumber = "SF1490827361542", status = LogisticsStatus.DELIVERING)
        assertEquals(0, repository.capture(SourceType.entries.map { observation(it, "transit", fields) }))
        assertEquals(0, database.parcels().eventCount())
        assertTrue(repository.snapshot().isEmpty())
    }

    @Test fun multiCodeLegacyNotificationReconnectPreservesPickedUpAndDeletedParcels() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = NotificationSessionStore(app)
        val active = notice(100, "杭州市驿站待取件，取件码 003651、003652，运单号 SF1490827361542")
        val incoming = NotificationInbox().let { inbox ->
            inbox.offer(active)
            inbox.tryTake() as IncomingNotification
        }
        val instances = NotificationInstances(store)
        val key = instances.previewKey(incoming.identity)
        assertTrue(instances.post(incoming.identity, key))
        val first = pickup.copy(pickupCode = "003651", pickupStation = null, nodeCity = "杭州",
            sourceAppPackage = incoming.packageName)
        val deleted = first.copy(pickupCode = "003652")
        val version = incoming.contentVersion()
        // Reproduce main's split events with the city in their opaque fingerprints.
        repository.capture(listOf(first, deleted).map {
            Observation(SourceType.NOTIFICATION, key, it, 100, 100, fingerprintOf(version, it.fingerprint()))
        })
        val rows = repository.snapshot().associateBy { it.parcel.pickupCode }
        val picked = rows.getValue(first.pickupCode).parcel
        assertTrue(repository.markPickedUp(picked.parcelId, picked.userPickupState, picked.pickupRevision))
        assertTrue(repository.delete(rows.getValue(deleted.pickupCode).parcel.parcelId))
        repeat(2) {
            val inbox = NotificationInbox(instances = NotificationInstances(store))
            inbox.backfill(arrayOf(active))
            assertNull(processNotification(inbox, 200))
            assertEquals(key to 0, processNotification(inbox, 200))
        }
        val saved = repository.snapshot().single().parcel
        assertEquals(picked.parcelId, saved.parcelId)
        assertEquals(UserPickupState.PICKED_UP, saved.userPickupState)
        assertEquals(picked.pickupRevision + 1, saved.pickupRevision)
        assertEquals(2, database.parcels().eventCount())
    }

    @Test fun independentNoticeFieldsKeepUnambiguousCodeAndWaybillPairs() = runBlocking {
        val inbox = NotificationInbox()
        inbox.offer(notice(100, "包裹待取件", lines = listOf(
            "取件码 003651，运单号 SF1490827361542",
            "取件码 003652，运单号 YT0000001234567"
        )))
        assertEquals(2, processNotification(inbox, 101)?.second)
        assertEquals(mapOf("003651" to "SF1490827361542", "003652" to "YT0000001234567"),
            repository.snapshot().associate { it.parcel.pickupCode to it.parcel.normalizedTrackingNumber })
    }

    @Test fun sameCodeInTwoIndependentNoticeLinesKeepsBothStations() = runBlocking {
        val inbox = NotificationInbox()
        inbox.offer(notice(100, "取件码 003651", lines = listOf(
            "驿站：东门驿站，取件码 003651",
            "驿站：西门驿站，取件码 003651"
        )))
        assertEquals(2, processNotification(inbox, 101)?.second)
        val rows = repository.snapshot()
        assertEquals(setOf("东门驿站", "西门驿站"), rows.map { it.parcel.pickupStation }.toSet())
        assertTrue(rows.all { sameWaitingCode(rows, it.parcel) })
    }

    @Test fun noWaybillAccessibilityRefreshKeepsTwoCardsAndShowsSameCodeCollision() = runBlocking {
        val app = ScreenTextLogisticsExtractor.TAOBAO
        fun card(station: String, shelf: String) = ScreenNode("待取件", listOf(
            ScreenNode("取件码 001234"), ScreenNode(station), ScreenNode("货架：$shelf")
        ), isCollectionItem = true)
        fun page(shelf: String) = ScreenNode("待收货",
            listOf(card("东门驿站", shelf), card("西门驿站", "B2")), isCollection = true)
        val observations = ScreenTextLogisticsExtractor.observations(app, page("A1"), false, 100)
        assertEquals(2, repository.captureOutcome(observations).insertedParcels)
        val updated = ScreenTextLogisticsExtractor.observations(app, page("A2"), false, 200)
        assertEquals(0, repository.captureOutcome(updated).insertedParcels)
        val rows = repository.snapshot()
        assertEquals(2, rows.size)
        assertTrue(rows.all { sameWaitingCode(rows, it.parcel) })
        assertEquals(2, database.parcels().eventCount())
    }

    private fun notice(
        time: Long, text: String, id: Int = 1, publisher: String = "com.cainiao.wireless",
        title: String? = null, bigText: String? = null, lines: List<String> = emptyList(),
        groupSummary: Boolean = false
    ): StatusBarNotification {
        val notification = Notification.Builder(RuntimeEnvironment.getApplication(), "fixture")
            .setContentText(text).setContentTitle(title)
            .apply { if (groupSummary) setGroup("logistics").setGroupSummary(true) }.build()
        if (bigText != null) notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, bigText)
        if (lines.isNotEmpty()) notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, lines.toTypedArray())
        return StatusBarNotification(publisher, publisher, id, "parcel", 1000, 0, 0,
            notification, Process.myUserHandle(), time)
    }
}
