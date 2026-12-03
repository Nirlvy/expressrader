package com.expressradar.hyper.data.local

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import kotlinx.serialization.Serializable

@Serializable
enum class LogisticsStatus(val label: String, val progress: Int) {
    UNKNOWN("状态未知", 0), COLLECTED("已揽收", 1), IN_TRANSIT("运输中", 2),
    DELIVERING("派送中", 4), ARRIVED_STATION("已到驿站", 4), SIGNED("已签收", 5),
    EXCEPTION("物流异常", 0)
}

enum class UserPickupState(val label: String) {
    NOT_APPLICABLE("无需核销"), WAITING_PICKUP("待取件"), PICKED_UP("已取件"), ARCHIVED("已归档")
}

enum class SourceType { MANUAL, CLIPBOARD, SHARE, SMS, NOTIFICATION, ACCESSIBILITY, TRACKING, DEMO }
enum class LookupState { NEVER, UPDATED, EMPTY, UNAVAILABLE }

@Entity(
    tableName = "parcels",
    indices = [Index(value = ["isDemo", "confirmedCarrierCode", "normalizedTrackingNumber"], unique = true)]
)
data class ParcelEntity(
    @PrimaryKey val parcelId: String,
    val isDemo: Boolean,
    val title: String?,
    val confirmedCarrierCode: String?,
    val normalizedTrackingNumber: String?,
    val pickupCode: String?,
    val pickupStation: String?,
    val pickupShelf: String?,
    val pickupEvidenceAt: Long,
    val logisticsStatus: LogisticsStatus,
    val logisticsAt: Long,
    val userPickupState: UserPickupState,
    val createdAt: Long,
    val updatedAt: Long,
    val lookupState: LookupState = LookupState.NEVER,
    val lookupAt: Long = 0,
    val sourceAppPackage: String? = null,
    @ColumnInfo(defaultValue = "0") val pickupRevision: Long = 0
)

@Entity(
    tableName = "capture_events",
    indices = [Index(value = ["sourceType", "sourceKey", "contentFingerprint"], unique = true), Index("parcelId")],
    foreignKeys = [ForeignKey(
        entity = ParcelEntity::class, parentColumns = ["parcelId"], childColumns = ["parcelId"],
        onDelete = ForeignKey.SET_NULL
    )]
)
data class CaptureEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceType: SourceType,
    val sourceKey: String,
    val contentFingerprint: String,
    val eventAt: Long,
    val receivedAt: Long,
    val parcelId: String? = null,
    val isDemo: Boolean = false
)

@Entity(
    tableName = "tracking_nodes",
    indices = [Index(value = ["parcelId", "fingerprint"], unique = true)],
    foreignKeys = [ForeignKey(
        entity = ParcelEntity::class, parentColumns = ["parcelId"], childColumns = ["parcelId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class TrackingNodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val parcelId: String,
    val fingerprint: String,
    val eventAt: Long,
    val status: LogisticsStatus,
    val description: String,
    val city: String?
)

data class ParcelWithNodes(
    @Embedded val parcel: ParcelEntity,
    @Relation(parentColumn = "parcelId", entityColumn = "parcelId")
    val nodes: List<TrackingNodeEntity>
) {
    val chronologicalNodes get() = nodes.sortedWith(compareBy({ it.eventAt }, { it.id }))
}

data class WidgetParcel(
    val parcelId: String,
    val pickupCode: String?,
    val pickupStation: String?,
    val pickupShelf: String?,
    val logisticsStatus: LogisticsStatus,
    val isPickup: Boolean,
    val latestCity: String?,
    val pickupRevision: Long
)

data class SmsSourceLink(val parcelId: String?, val sourceKey: String)

fun isParcelWaitingPickup(parcel: ParcelEntity): Boolean =
    parcel.userPickupState == UserPickupState.WAITING_PICKUP

fun isParcelProcessed(parcel: ParcelEntity): Boolean =
    !isParcelWaitingPickup(parcel) &&
        (parcel.userPickupState == UserPickupState.PICKED_UP ||
            parcel.userPickupState == UserPickupState.ARCHIVED || parcel.logisticsStatus == LogisticsStatus.SIGNED)

internal val waitingPickupOrder = compareByDescending<ParcelWithNodes> { it.parcel.pickupEvidenceAt }
    .thenByDescending { it.parcel.updatedAt }
    .thenBy { it.parcel.parcelId }
