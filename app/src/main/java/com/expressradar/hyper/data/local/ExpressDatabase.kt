package com.expressradar.hyper.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Database(entities = [ParcelEntity::class, CaptureEventEntity::class, TrackingNodeEntity::class], version = 3)
abstract class ExpressDatabase : RoomDatabase() {
    abstract fun parcels(): ParcelDao
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE parcels ADD COLUMN sourceAppPackage TEXT")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE parcels ADD COLUMN pickupRevision INTEGER NOT NULL DEFAULT 0")
    }
}

@Dao
interface ParcelDao {
    @Transaction
    @Query("SELECT * FROM parcels ORDER BY updatedAt DESC, parcelId")
    fun observe(): Flow<List<ParcelWithNodes>>

    @Transaction
    @Query("SELECT * FROM parcels ORDER BY updatedAt DESC, parcelId")
    suspend fun snapshot(): List<ParcelWithNodes>

    @Query("""
        SELECT p.parcelId, p.pickupCode, p.pickupStation, p.pickupShelf, p.logisticsStatus, p.pickupRevision,
            p.userPickupState = 'WAITING_PICKUP' AS isPickup,
            CASE WHEN p.userPickupState = 'NOT_APPLICABLE' THEN (
                SELECT city FROM tracking_nodes WHERE parcelId = p.parcelId
                ORDER BY eventAt DESC, id DESC LIMIT 1
            ) END AS latestCity
        FROM parcels p
        WHERE p.parcelId IN (
            SELECT parcelId FROM parcels WHERE NOT isDemo AND pickupCode IS NOT NULL
            AND userPickupState = 'WAITING_PICKUP' ORDER BY pickupEvidenceAt DESC, updatedAt DESC, parcelId LIMIT 2
        ) OR p.parcelId = (
            SELECT parcelId FROM parcels WHERE NOT isDemo AND userPickupState = 'NOT_APPLICABLE'
            AND logisticsStatus NOT IN ('UNKNOWN', 'SIGNED') ORDER BY updatedAt DESC, parcelId LIMIT 1
        )
        ORDER BY isPickup DESC, CASE WHEN p.userPickupState = 'WAITING_PICKUP' THEN p.pickupEvidenceAt END DESC,
            p.updatedAt DESC, p.parcelId
    """)
    fun observeWidgetParcels(): Flow<List<WidgetParcel>>

    @Query("SELECT * FROM parcels WHERE parcelId = :parcelId")
    suspend fun find(parcelId: String): ParcelEntity?

    @Query("""
        SELECT COUNT(*) FROM parcels WHERE NOT isDemo AND userPickupState = 'WAITING_PICKUP' AND pickupCode IS NOT NULL
    """)
    fun observeWaitingCount(): Flow<Int>

    @Query("SELECT * FROM parcels WHERE isDemo = :demo AND normalizedTrackingNumber = :number")
    suspend fun findByTrackingNumber(demo: Boolean, number: String): List<ParcelEntity>

    @Query("""
        SELECT DISTINCT parcels.* FROM capture_events JOIN parcels USING (parcelId)
        WHERE sourceType = :type AND sourceKey IN (:keys) AND parcels.isDemo = :demo
    """)
    suspend fun parcelsBySource(type: SourceType, keys: List<String>, demo: Boolean): List<ParcelEntity>

    @Query("""
        SELECT * FROM capture_events
        WHERE sourceType = 'SMS' AND sourceKey IN (:keys) AND contentFingerprint IN (:fingerprints)
    """)
    suspend fun smsEvents(keys: List<String>, fingerprints: List<String>): List<CaptureEventEntity>

    @Query("""
        SELECT EXISTS (SELECT 1 FROM capture_events WHERE parcelId = :parcelId AND eventAt >= :at
            AND sourceType IN ('SMS', 'NOTIFICATION', 'ACCESSIBILITY', 'MANUAL', 'CLIPBOARD', 'SHARE')
            AND id NOT IN (:replayIds))
    """)
    suspend fun hasOtherPickupEvidence(parcelId: String, at: Long, replayIds: List<Long>): Boolean

    @Query("""
        SELECT parcelId FROM parcels p
        WHERE NOT p.isDemo AND p.userPickupState = 'WAITING_PICKUP'
        AND p.pickupEvidenceAt > 0 AND p.pickupEvidenceAt < :cutoff AND p.normalizedTrackingNumber IS NULL
        AND EXISTS (SELECT 1 FROM capture_events e WHERE e.parcelId = p.parcelId AND e.sourceType = 'SMS')
        AND NOT EXISTS (SELECT 1 FROM capture_events e WHERE e.parcelId = p.parcelId AND e.sourceType != 'SMS')
    """)
    suspend fun expiredSmsCandidateIds(cutoff: Long): List<String>

    @Query("""
        SELECT e.parcelId, e.sourceKey FROM capture_events e WHERE e.sourceType = 'SMS' AND e.sourceKey IN (
            SELECT sourceKey FROM capture_events WHERE parcelId IN (:candidateIds) AND sourceType = 'SMS'
        )
    """)
    suspend fun smsSourceLinks(candidateIds: List<String>): List<SmsSourceLink>

    @Query("DELETE FROM capture_events WHERE parcelId IN (:ids)")
    suspend fun deleteParcelEvents(ids: List<String>)

    @Query("DELETE FROM parcels WHERE parcelId IN (:ids)")
    suspend fun deleteParcels(ids: List<String>): Int

    @Query("""
        SELECT * FROM capture_events WHERE sourceType = :type AND sourceKey = :key
        AND contentFingerprint = :fingerprint LIMIT 1
    """)
    suspend fun event(type: SourceType, key: String, fingerprint: String): CaptureEventEntity?

    @Query("""
        SELECT p.* FROM parcels p WHERE p.isDemo = :demo AND p.pickupCode = :code
        AND p.userPickupState IN ('WAITING_PICKUP', 'PICKED_UP') AND p.pickupEvidenceAt BETWEEN :earliest AND :latest
        AND EXISTS (SELECT 1 FROM capture_events e WHERE e.parcelId = p.parcelId
            AND e.sourceType = :source)
    """)
    suspend fun recentPickupCandidates(
        demo: Boolean, code: String, earliest: Long, latest: Long, source: SourceType
    ): List<ParcelEntity>

    @Query("""
        SELECT * FROM parcels WHERE userPickupState = 'WAITING_PICKUP' AND pickupCode IS NOT NULL
        ORDER BY createdAt, parcelId
    """)
    suspend fun waitingParcels(): List<ParcelEntity>

    @Query("SELECT DISTINCT sourceType FROM capture_events WHERE parcelId = :id")
    suspend fun captureSources(id: String): List<SourceType>

    @Query("UPDATE capture_events SET parcelId = :kept WHERE parcelId = :removed")
    suspend fun moveEvents(removed: String, kept: String)

    @Query("UPDATE OR IGNORE tracking_nodes SET parcelId = :kept WHERE parcelId = :removed")
    suspend fun moveNodes(removed: String, kept: String)

    @Query("""
        UPDATE parcels SET confirmedCarrierCode = :carrier, updatedAt = :now
        WHERE parcelId = :id AND normalizedTrackingNumber = :number AND NOT isDemo
        AND NOT EXISTS (
            SELECT 1 FROM parcels AS other WHERE NOT other.isDemo
            AND other.parcelId != :id AND other.normalizedTrackingNumber = :number
            AND other.confirmedCarrierCode = :carrier
        )
    """)
    suspend fun updateCarrier(id: String, number: String, carrier: String?, now: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: CaptureEventEntity): Long

    @Query("UPDATE capture_events SET parcelId = :parcelId WHERE id = :eventId")
    suspend fun attachEvent(eventId: Long, parcelId: String)

    @Insert
    suspend fun insertParcel(parcel: ParcelEntity)

    @Update
    suspend fun updateParcel(parcel: ParcelEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNode(node: TrackingNodeEntity): Long

    @Query("SELECT EXISTS(SELECT 1 FROM tracking_nodes WHERE parcelId = :parcelId AND eventAt = :time AND status = :status)")
    suspend fun hasTrackingNode(parcelId: String, time: Long, status: LogisticsStatus): Boolean

    @Query("""
        UPDATE parcels SET userPickupState = 'PICKED_UP', pickupRevision = pickupRevision + 1, updatedAt = :now
        WHERE parcelId = :parcelId AND userPickupState = :expected AND pickupRevision = :expectedRevision
    """)
    suspend fun markPickedUp(parcelId: String, expected: UserPickupState, expectedRevision: Long, now: Long): Int

    @Query("""
        UPDATE parcels SET userPickupState = 'WAITING_PICKUP', pickupRevision = pickupRevision + 1, updatedAt = :now
        WHERE parcelId = :parcelId AND userPickupState = 'PICKED_UP' AND pickupCode IS NOT NULL
        AND pickupRevision = :expectedRevision
    """)
    suspend fun undoMarkPickedUp(parcelId: String, expectedRevision: Long, now: Long): Int

    @Query("DELETE FROM parcels WHERE parcelId = :parcelId")
    suspend fun delete(parcelId: String): Int

    @Query("DELETE FROM capture_events WHERE isDemo")
    suspend fun deleteDemoEvents()

    @Query("DELETE FROM parcels WHERE isDemo")
    suspend fun deleteDemoParcels(): Int

    @Query("SELECT COUNT(*) FROM capture_events")
    suspend fun eventCount(): Int
}
