package com.expressradar.hyper

import androidx.sqlite.db.SupportSQLiteDatabase
import com.expressradar.hyper.capture.fingerprintOf
import com.expressradar.hyper.capture.smsObservations
import com.expressradar.hyper.data.local.ExpressDatabase
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.data.repository.ExpressRepository
import org.junit.Assert.*

internal object V3MigrationFixture {
    const val DB_NAME = "parcel-v1-upgrade.db"
    private const val SMS = "【星河驿站】快递员提醒您，请凭取件码284817到青禾路向南30米1柜智能柜取您的快递"
    private const val AT = 10_000L
    private val replay get() = smsObservations("fixture", SMS, AT)

    fun seed(db: SupportSQLiteDatabase) {
        fun parcel(id: String, code: String?, state: String, at: Long, number: String? = null) {
            db.execSQL("""
                INSERT INTO parcels(parcelId, isDemo, confirmedCarrierCode, normalizedTrackingNumber, pickupCode, pickupEvidenceAt,
                    logisticsStatus, logisticsAt, userPickupState, createdAt, updatedAt, lookupState, lookupAt)
                VALUES(?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'NEVER', 0)
            """.trimIndent(), arrayOf<Any?>(id, if (number == null) null else "YTO", number, code, at,
                if (code == null) "IN_TRANSIT" else "ARRIVED_STATION", at, state, at, at))
        }
        parcel("sms", "284817", "WAITING_PICKUP", AT)
        parcel("notice", "284817", "WAITING_PICKUP", AT + 1)
        parcel("picked", "572031", "PICKED_UP", AT + 2)
        parcel("tracked", null, "NOT_APPLICABLE", AT + 3, "YT0000001234567")
        val historical = replay.single()
        db.execSQL("""
            INSERT INTO capture_events(sourceType, sourceKey, contentFingerprint, eventAt, receivedAt, parcelId, isDemo)
            VALUES ('SMS', ?, ?, ?, ?, 'sms', 0), ('NOTIFICATION', 'notice-fixture', 'notice-event', ?, ?, 'notice', 0)
        """.trimIndent(), arrayOf<Any?>(fingerprintOf(historical.sourceKey), historical.legacySmsFingerprints.last(),
            AT, AT, AT + 1, AT + 1))
        fun node(parcel: String, fingerprint: String, time: Long, status: String, city: String) {
            db.execSQL("""
                INSERT INTO tracking_nodes(parcelId, fingerprint, eventAt, status, description, city) VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(), arrayOf<Any?>(parcel, fingerprint, time, status, "fixture", city))
        }
        node("sms", "common", AT, "ARRIVED_STATION", "合肥")
        node("notice", "common", AT, "ARRIVED_STATION", "合肥")
        node("notice", "notice-only", AT - 1, "DELIVERING", "苏州")
        node("tracked", "tracked-1", AT - 1, "COLLECTED", "上海")
        node("tracked", "tracked-2", AT + 3, "IN_TRANSIT", "杭州")
    }

    suspend fun checkUpgrade(db: ExpressDatabase, hasSourcePackage: Boolean = false) {
        val repository = ExpressRepository(db)
        assertEquals(4, repository.snapshot().size)
        assertTrue(repository.snapshot().all { it.parcel.pickupRevision == 0L })
        assertEquals(if (hasSourcePackage) "com.cainiao.wireless" else null, repository.find("notice")?.sourceAppPackage)
        assertEquals(0, repository.deduplicateExistingWaitingParcels())
        assertEquals(0, repository.deduplicateExistingWaitingParcels())

        val beforeReplay = repository.snapshot().single { it.parcel.parcelId == "sms" }
        assertNull(beforeReplay.parcel.pickupStation)
        val replayOutcome = repository.captureOutcome(replay)
        assertEquals(0, replayOutcome.events)
        assertEquals(0, replayOutcome.insertedParcels)
        assertEquals(1, replayOutcome.updatedParcels)
        assertEquals(1, repository.captureOutcome(replay).existingParcels)

        val rows = repository.snapshot()
        assertEquals(4, rows.size)
        val pickup = rows.single { it.parcel.parcelId == "sms" }
        assertEquals("青禾路向南30米1柜智能柜", pickup.parcel.pickupStation)
        assertEquals(UserPickupState.WAITING_PICKUP, pickup.parcel.userPickupState)
        assertEquals(listOf("合肥"), pickup.chronologicalNodes.map { it.city })
        assertEquals(listOf("苏州", "合肥"), rows.single { it.parcel.parcelId == "notice" }.chronologicalNodes.map { it.city })
        assertEquals(UserPickupState.PICKED_UP, rows.single { it.parcel.parcelId == "picked" }.parcel.userPickupState)
        assertEquals(listOf("上海", "杭州"), rows.single { it.parcel.parcelId == "tracked" }.chronologicalNodes.map { it.city })
        assertEquals(2, db.parcels().eventCount())
        assertEquals("notice",
            db.parcels().event(SourceType.NOTIFICATION, "notice-fixture", "notice-event")?.parcelId)
        assertTrue(repository.markPickedUp("sms", UserPickupState.WAITING_PICKUP, 0))
        assertFalse(repository.undoMarkPickedUp("sms", 0))
        assertTrue(repository.undoMarkPickedUp("sms", 1))
        assertEquals(2L, repository.find("sms")?.pickupRevision)
    }
}
