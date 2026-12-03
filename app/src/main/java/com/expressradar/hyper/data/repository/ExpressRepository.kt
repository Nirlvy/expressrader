package com.expressradar.hyper.data.repository

import androidx.room.withTransaction
import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.CarrierDetector
import com.expressradar.hyper.capture.StationSanitizer
import com.expressradar.hyper.capture.fingerprintOf
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.tracking.ParsedWebNode
import com.expressradar.hyper.tracking.ParsedWebParcel
import java.util.UUID

data class Observation(
    val sourceType: SourceType,
    val sourceKey: String,
    val fields: CaptureFields,
    val eventAt: Long,
    val receivedAt: Long = System.currentTimeMillis(),
    val contentFingerprint: String = fields.fingerprint(),
    val legacySmsFingerprints: List<String> = emptyList(),
    val smsInboxSourceKey: String? = null
)

data class CaptureOutcome(
    val events: Int = 0,
    val insertedParcelIds: Set<String> = emptySet(),
    val updatedParcelIds: Set<String> = emptySet(),
    val existingParcels: Int = 0,
    val matchedParcelIds: Set<String> = emptySet()
) {
    val insertedParcels: Int get() = insertedParcelIds.size
    val updatedParcels: Int get() = updatedParcelIds.size
}

data class PruneResult(val deletedParcels: Int, val skippedMultiCode: Int)

private enum class ParcelChange { EXISTING, UPDATED, INSERTED }
private data class ObservationResult(val parcelId: String?, val change: ParcelChange, val insertedEvent: Boolean)

private const val PICKUP_WINDOW = 48 * 60 * 60 * 1000L

private fun compatible(first: String?, second: String?) = first == null || second == null || first == second

private fun matchesParcelIdentity(
    parcel: ParcelEntity, number: String?, carrier: String?, verifiedSource: Boolean = false
): Boolean = compatible(parcel.confirmedCarrierCode, carrier) &&
    compatible(parcel.normalizedTrackingNumber, number) &&
    (verifiedSource || (number != null && number == parcel.normalizedTrackingNumber))

private val userImportSources = setOf(SourceType.MANUAL, SourceType.CLIPBOARD, SourceType.SHARE)

internal fun uniqueActiveWaybill(
    parcels: List<ParcelEntity>, number: String, carrier: String?
): ParcelEntity? = parcels.filter {
    !it.isDemo && it.normalizedTrackingNumber == number && !isParcelProcessed(it)
}.singleOrNull()?.takeIf { matchesParcelIdentity(it, number, carrier) }

data class WebImportOutcome(val parcelId: String, val addedNodes: Int)

object ParcelUpdates {
    fun visibleChange(old: ParcelEntity, new: ParcelEntity): Boolean =
        old.title != new.title || old.confirmedCarrierCode != new.confirmedCarrierCode ||
            old.normalizedTrackingNumber != new.normalizedTrackingNumber || old.pickupCode != new.pickupCode ||
            old.pickupStation != new.pickupStation || old.pickupShelf != new.pickupShelf ||
            old.logisticsStatus != new.logisticsStatus || old.userPickupState != new.userPickupState ||
            old.sourceAppPackage != new.sourceAppPackage

    fun canReuseNotification(old: ParcelEntity, fields: CaptureFields, phoneTail4: String): Boolean =
        fields.pickupCode != null && old.pickupCode == fields.pickupCode &&
            compatible(StationSanitizer.clean(old.pickupStation, old.pickupCode, phoneTail4), fields.pickupStation) &&
            compatible(old.sourceAppPackage, fields.sourceAppPackage) &&
            compatible(old.title, fields.title)

    fun fillMissing(old: ParcelEntity, fields: CaptureFields): ParcelEntity = old.copy(
        title = old.title ?: fields.title,
        confirmedCarrierCode = old.confirmedCarrierCode ?: fields.confirmedCarrierCode,
        normalizedTrackingNumber = old.normalizedTrackingNumber ?: fields.trackingNumber,
        pickupStation = old.pickupStation ?: fields.pickupStation,
        pickupShelf = old.pickupShelf ?: fields.pickupShelf.takeIf { fields.pickupCode == old.pickupCode },
        sourceAppPackage = old.sourceAppPackage ?: fields.sourceAppPackage
    )

    fun merge(old: ParcelEntity, fields: CaptureFields, at: Long, receivedAt: Long, phoneTail4: String): ParcelEntity {
        if (old.userPickupState == UserPickupState.PICKED_UP) {
            val filled = fillMissing(old, fields)
            return if (filled == old) old else filled.copy(updatedAt = maxOf(old.updatedAt, receivedAt))
        }
        val setPickup = fields.pickupCode != null && (old.pickupCode == null || at >= old.pickupEvidenceAt)
        val setLogistics = fields.status != LogisticsStatus.UNKNOWN &&
            (old.logisticsStatus == LogisticsStatus.UNKNOWN || at >= old.logisticsAt) &&
            !(old.logisticsStatus == LogisticsStatus.SIGNED && fields.status.progress in 1..4)
        val pickupState = if (fields.pickupCode != null && old.userPickupState == UserPickupState.NOT_APPLICABLE) {
            UserPickupState.WAITING_PICKUP
        } else old.userPickupState
        val merged = old.copy(
            title = old.title ?: fields.title,
            confirmedCarrierCode = old.confirmedCarrierCode ?: fields.confirmedCarrierCode,
            normalizedTrackingNumber = old.normalizedTrackingNumber ?: fields.trackingNumber,
            pickupCode = if (setPickup) fields.pickupCode else old.pickupCode,
            pickupStation = (if (setPickup) fields.pickupStation else null)
                ?: StationSanitizer.clean(old.pickupStation, old.pickupCode, fields.pickupCode, phoneTail4)
                ?: fields.pickupStation.takeIf { old.pickupCode == null || old.pickupCode == fields.pickupCode },
            sourceAppPackage = old.sourceAppPackage ?: fields.sourceAppPackage,
            pickupShelf = if (setPickup || (old.pickupCode == fields.pickupCode && old.pickupShelf == null)) {
                fields.pickupShelf ?: old.pickupShelf
            } else old.pickupShelf,
            pickupEvidenceAt = if (setPickup) at else old.pickupEvidenceAt,
            pickupRevision = old.pickupRevision + if (setPickup && old.pickupCode != fields.pickupCode) 1 else 0,
            logisticsStatus = if (setLogistics) fields.status else old.logisticsStatus,
            logisticsAt = if (setLogistics) at else old.logisticsAt,
            userPickupState = pickupState
        )
        return if (merged == old) old else merged.copy(updatedAt = maxOf(old.updatedAt, receivedAt))
    }
}

class ExpressRepository(
    private val database: ExpressDatabase,
    private val onChanged: () -> Unit = {},
    private val readPhoneTail4: suspend () -> String = { "" }
) {
    private val dao = database.parcels()
    val parcels = dao.observe()
    val widgetParcels = dao.observeWidgetParcels()
    val waitingCount = dao.observeWaitingCount()

    suspend fun snapshot() = dao.snapshot()
    suspend fun find(parcelId: String) = dao.find(parcelId)

    suspend fun capture(observations: List<Observation>, beforeWrite: suspend () -> Boolean = { true }): Int =
        captureOutcome(observations, beforeWrite).events

    suspend fun captureOutcome(
        observations: List<Observation>, beforeWrite: suspend () -> Boolean = { true }
    ): CaptureOutcome {
        if (observations.isEmpty()) return CaptureOutcome()
        val phoneTail4 = readPhoneTail4()
        val outcome = database.withTransaction {
            if (!beforeWrite()) return@withTransaction CaptureOutcome()
            // Resolve replays before this batch writes any of a multi-code SMS's events.
            val smsGroups = observations.filter { it.sourceType == SourceType.SMS && it.legacySmsFingerprints.isNotEmpty() }
                .groupBy { it.sourceKey to it.smsInboxSourceKey }
            val fingerprints = smsGroups.mapValues { (_, group) ->
                group.flatMap { it.legacySmsFingerprints + it.contentFingerprint }.distinct()
            }
            val keys = smsGroups.keys.associateWith { (sourceKey, inboxKey) ->
                listOfNotNull(sourceKey, inboxKey).distinct().map { fingerprintOf(it) }
            }
            val replays = fingerprints.mapValues { (identity, values) -> dao.smsEvents(keys.getValue(identity), values) }
            val results = observations.map { observation ->
                val prior = if (observation.sourceType == SourceType.SMS) {
                    replays[observation.sourceKey to observation.smsInboxSourceKey].orEmpty()
                } else emptyList()
                if (prior.isEmpty()) insertObservation(observation, phoneTail4)
                else supplementReplayedSms(observation, prior, phoneTail4)
            }
            for ((identity, sourceKeys) in keys) {
                if (sourceKeys.size == 1) continue
                // Persist both timestamps so a later broadcast can find this SMS using either one.
                // Copy linked events and tombstones together, without counting aliases as new captures.
                val prior = replays.getValue(identity).ifEmpty {
                    dao.smsEvents(sourceKeys, fingerprints.getValue(identity))
                }
                for (event in prior) {
                    val alias = sourceKeys.first { it != event.sourceKey }
                    if (prior.none { it.sourceKey == alias && it.contentFingerprint == event.contentFingerprint }) {
                        dao.insertEvent(event.copy(id = 0, sourceKey = alias))
                    }
                }
            }
            val byParcel = results.filter { it.parcelId != null }.groupBy { requireNotNull(it.parcelId) }
                .mapValues { (_, results) -> results.maxOf { it.change } }
            CaptureOutcome(
                events = results.count { it.insertedEvent },
                insertedParcelIds = byParcel.filterValues { it == ParcelChange.INSERTED }.keys,
                updatedParcelIds = byParcel.filterValues { it == ParcelChange.UPDATED }.keys,
                existingParcels = byParcel.count { it.value == ParcelChange.EXISTING },
                matchedParcelIds = byParcel.keys
            )
        }
        if (outcome.events > 0 || outcome.updatedParcels > 0) onChanged()
        return outcome
    }

    private suspend fun supplementReplayedSms(
        observation: Observation, prior: List<CaptureEventEntity>, phoneTail4: String
    ): ObservationResult {
        val fields = observation.fields
        val carrier = Carrier.fromCode(fields.confirmedCarrierCode)?.name
        val candidates = prior.mapNotNull { it.parcelId }.distinct().mapNotNull { dao.find(it) }
        val parcel = candidates.singleOrNull {
            it.pickupCode == fields.pickupCode && matchesParcelIdentity(it, fields.trackingNumber, carrier, verifiedSource = true)
        }
            ?: return ObservationResult(null, ParcelChange.EXISTING, false)
        val station = parcel.pickupStation ?: StationSanitizer.clean(fields.pickupStation, fields.pickupCode, phoneTail4)
        val evidenceAt = parcel.pickupEvidenceAt
        val correctTime = observation.smsInboxSourceKey != null &&
            parcel.userPickupState == UserPickupState.WAITING_PICKUP && evidenceAt != observation.eventAt &&
            prior.any { it.parcelId == parcel.parcelId && it.eventAt == evidenceAt } &&
            !dao.hasOtherPickupEvidence(parcel.parcelId, evidenceAt, prior.map { it.id })
        val number = CarrierDetector.normalizeNumber(fields.trackingNumber)
        val canFillNumber = parcel.normalizedTrackingNumber == null && number != null &&
            dao.findByTrackingNumber(parcel.isDemo, number).isEmpty()
        if (station != parcel.pickupStation || correctTime || canFillNumber) {
            dao.updateParcel(parcel.copy(
                normalizedTrackingNumber = if (canFillNumber) number else parcel.normalizedTrackingNumber,
                confirmedCarrierCode = parcel.confirmedCarrierCode ?: carrier.takeIf { canFillNumber },
                pickupStation = station,
                pickupEvidenceAt = if (correctTime) observation.eventAt else evidenceAt,
                updatedAt = maxOf(parcel.updatedAt, observation.receivedAt)
            ))
            return ObservationResult(parcel.parcelId, ParcelChange.UPDATED, false)
        }
        return ObservationResult(parcel.parcelId, ParcelChange.EXISTING, false)
    }

    private suspend fun insertObservation(observation: Observation, phoneTail4: String): ObservationResult {
        val demo = observation.sourceType == SourceType.DEMO
        val fields = observation.fields.copy(
            confirmedCarrierCode = Carrier.fromCode(observation.fields.confirmedCarrierCode)?.name,
            trackingNumber = CarrierDetector.normalizeNumber(observation.fields.trackingNumber),
            sourceAppPackage = observation.fields.sourceAppPackage.takeIf {
                observation.sourceType in setOf(SourceType.NOTIFICATION, SourceType.ACCESSIBILITY)
            },
            pickupStation = StationSanitizer.clean(observation.fields.pickupStation, observation.fields.pickupCode, phoneTail4)
        )
        val key = fingerprintOf(observation.sourceKey)
        val eventId = dao.insertEvent(CaptureEventEntity(
            sourceType = observation.sourceType, sourceKey = key,
            contentFingerprint = observation.contentFingerprint,
            eventAt = observation.eventAt, receivedAt = observation.receivedAt, isDemo = demo
        ))
        if (eventId == -1L) {
            val event = dao.event(observation.sourceType, key, observation.contentFingerprint)
            val parcel = event?.parcelId?.let { dao.find(it) }
            if (parcel != null) {
                val filled = ParcelUpdates.fillMissing(parcel, fields.copy(confirmedCarrierCode = null, trackingNumber = null))
                if (filled != parcel) {
                    dao.updateParcel(filled.copy(updatedAt = maxOf(parcel.updatedAt, observation.receivedAt)))
                    return ObservationResult(parcel.parcelId, ParcelChange.UPDATED, false)
                }
            }
            return ObservationResult(parcel?.parcelId, ParcelChange.EXISTING, false)
        }

        val carrier = fields.confirmedCarrierCode
        val number = fields.trackingNumber
        val byNumber = number?.let { dao.findByTrackingNumber(demo, it) }.orEmpty()
        val exact = byNumber.singleOrNull { carrier != null && it.confirmedCarrierCode == carrier }
        val numberMatch = when {
            exact != null || number == null -> exact
            observation.sourceType in userImportSources && byNumber.any { !isParcelProcessed(it) } ->
                uniqueActiveWaybill(byNumber, number, carrier)
            observation.sourceType in userImportSources && fields.pickupCode == null -> null
            else -> byNumber.singleOrNull()?.takeIf { matchesParcelIdentity(it, number, carrier) }
        }
        val verifiedSourceMatches = if (exact != null) emptyList() else when (observation.sourceType) {
            SourceType.NOTIFICATION -> {
                val linked = dao.parcelsBySource(observation.sourceType, listOf(key), demo)
                val pickup = fields.pickupCode
                if (pickup == null || linked.isEmpty()) emptyList() else {
                    val at = observation.eventAt
                    val recent = dao.recentPickupCandidates(demo, pickup, at - PICKUP_WINDOW, at + PICKUP_WINDOW,
                        observation.sourceType).mapTo(hashSetOf()) { it.parcelId }
                    linked.filter {
                        it.parcelId in recent && matchesParcelIdentity(it, number, carrier, verifiedSource = true) &&
                            ParcelUpdates.canReuseNotification(it, fields, phoneTail4)
                    }
                }
            }
            SourceType.ACCESSIBILITY -> {
                val app = fields.sourceAppPackage
                val keys = listOfNotNull(key, app?.let { fingerprintOf("$it:$carrier:$number") },
                    app?.let { fingerprintOf("$it:null:$number") }).distinct()
                dao.parcelsBySource(observation.sourceType, keys, demo).filter {
                    matchesParcelIdentity(it, number, carrier) && compatible(it.sourceAppPackage, app)
                }
            }
            else -> emptyList()
        }
        val existing = exact ?: (verifiedSourceMatches + listOfNotNull(numberMatch)).distinctBy { it.parcelId }.singleOrNull()
        val base = existing ?: ParcelEntity(
            parcelId = UUID.randomUUID().toString(), isDemo = demo,
            title = null, confirmedCarrierCode = null, normalizedTrackingNumber = null,
            pickupCode = null, pickupStation = null, pickupShelf = null, pickupEvidenceAt = 0,
            logisticsStatus = LogisticsStatus.UNKNOWN, logisticsAt = 0,
            userPickupState = UserPickupState.NOT_APPLICABLE,
            createdAt = observation.receivedAt, updatedAt = observation.receivedAt
        )
        val merged = ParcelUpdates.merge(base, fields, observation.eventAt, observation.receivedAt, phoneTail4)
        if (existing == null) dao.insertParcel(merged)
        else if (merged != existing) dao.updateParcel(merged)
        dao.attachEvent(eventId, merged.parcelId)
        var newVisibleNode = false
        if (existing?.userPickupState != UserPickupState.PICKED_UP &&
            (fields.status != LogisticsStatus.UNKNOWN || fields.nodeDescription != null)) {
            val description = fields.nodeDescription ?: fields.status.label
            newVisibleNode = dao.insertNode(TrackingNodeEntity(
                parcelId = merged.parcelId,
                fingerprint = fingerprintOf(fields.status.name, description, fields.nodeCity,
                    observation.eventAt.takeIf { observation.sourceType == SourceType.TRACKING }?.toString()),
                eventAt = observation.eventAt, status = fields.status, description = description, city = fields.nodeCity
            )) != -1L
        }
        val change = when {
            existing == null -> ParcelChange.INSERTED
            ParcelUpdates.visibleChange(existing, merged) || newVisibleNode -> ParcelChange.UPDATED
            else -> ParcelChange.EXISTING
        }
        return ObservationResult(merged.parcelId, change, true)
    }

    suspend fun deduplicateExistingWaitingParcels(): Int {
        val phoneTail4 = readPhoneTail4()
        val removed = database.withTransaction {
            val groups = dao.waitingParcels().mapNotNull { parcel ->
                parcel.normalizedTrackingNumber?.let { (parcel.isDemo to it) to parcel }
            }.groupBy({ it.first }, { it.second })
            var count = 0
            for ((identity, group) in groups.filterValues { it.size > 1 }) {
                val (demo, number) = identity
                val peers = dao.findByTrackingNumber(demo, number)
                val unique = group.associateWith { first ->
                    peers.singleOrNull {
                        it.parcelId != first.parcelId &&
                            matchesParcelIdentity(it, CarrierDetector.normalizeNumber(number), first.confirmedCarrierCode)
                    }
                }
                for (first in group) {
                    val second = unique[first] ?: continue
                    if (unique[second] != first || group.indexOf(first) >= group.indexOf(second)) continue
                    val kept = listOf(first, second).firstOrNull {
                        it.confirmedCarrierCode != null && it.normalizedTrackingNumber != null
                    } ?: first
                    val duplicate = if (kept == first) second else first
                    val combined = ParcelUpdates.merge(kept, CaptureFields(
                        title = duplicate.title, confirmedCarrierCode = duplicate.confirmedCarrierCode,
                        trackingNumber = duplicate.normalizedTrackingNumber, pickupCode = duplicate.pickupCode,
                        pickupStation = StationSanitizer.clean(duplicate.pickupStation, duplicate.pickupCode, phoneTail4),
                        pickupShelf = duplicate.pickupShelf, sourceAppPackage = duplicate.sourceAppPackage
                    ), duplicate.pickupEvidenceAt, maxOf(kept.updatedAt, duplicate.updatedAt), phoneTail4)
                    val latest = listOf(kept, duplicate).filter { it.logisticsStatus != LogisticsStatus.UNKNOWN }
                        .maxWithOrNull(compareBy<ParcelEntity> { it.logisticsStatus == LogisticsStatus.SIGNED }
                            .thenBy { it.logisticsAt })
                    val lookup = maxOf(kept, duplicate, compareBy { it.lookupAt })
                    dao.moveEvents(duplicate.parcelId, kept.parcelId)
                    dao.moveNodes(duplicate.parcelId, kept.parcelId)
                    dao.delete(duplicate.parcelId)
                    dao.updateParcel(combined.copy(
                        createdAt = minOf(kept.createdAt, duplicate.createdAt),
                        updatedAt = maxOf(kept.updatedAt, duplicate.updatedAt),
                        logisticsStatus = latest?.logisticsStatus ?: kept.logisticsStatus,
                        logisticsAt = latest?.logisticsAt ?: kept.logisticsAt,
                        lookupState = lookup.lookupState, lookupAt = lookup.lookupAt
                    ))
                    count++
                }
            }
            count
        }
        if (removed > 0) onChanged()
        return removed
    }

    suspend fun updateCarrier(parcelId: String, number: String, carrier: Carrier?): Boolean {
        val changed = dao.updateCarrier(parcelId, number, carrier?.name, System.currentTimeMillis()) > 0
        if (changed) onChanged()
        return changed
    }

    suspend fun markPickedUp(parcelId: String, expected: UserPickupState, expectedRevision: Long): Boolean {
        if (expected != UserPickupState.WAITING_PICKUP) return false
        val changed = dao.markPickedUp(parcelId, expected, expectedRevision, System.currentTimeMillis()) > 0
        if (changed) onChanged()
        return changed
    }

    suspend fun undoMarkPickedUp(parcelId: String, expectedRevision: Long): Boolean {
        val changed = dao.undoMarkPickedUp(parcelId, expectedRevision, System.currentTimeMillis()) > 0
        if (changed) onChanged()
        return changed
    }

    suspend fun delete(parcelId: String): Boolean {
        val deleted = dao.delete(parcelId) > 0
        if (deleted) onChanged()
        return deleted
    }

    suspend fun pruneExpiredSmsWaitingParcels(cutoff: Long): PruneResult {
        val result = database.withTransaction {
            val candidates = dao.expiredSmsCandidateIds(cutoff).toSet()
            if (candidates.isEmpty()) return@withTransaction PruneResult(0, 0)
            val links = candidates.chunked(500).flatMap { dao.smsSourceLinks(it) }.distinct()
            val parcelsByKey = links.groupBy({ it.sourceKey }, { it.parcelId })
            val keysByParcel = links.groupBy({ it.parcelId }, { it.sourceKey })
            // A remaining parcel or tombstone would suppress a rescan of this whole SMS.
            val blocked = ArrayDeque(parcelsByKey.filterValues { ids -> ids.any { it !in candidates } }.keys)
            val seenKeys = blocked.toMutableSet()
            val skipped = mutableSetOf<String>()
            while (blocked.isNotEmpty()) {
                for (id in parcelsByKey.getValue(blocked.removeFirst())) {
                    if (id != null && id in candidates && skipped.add(id)) {
                        for (key in keysByParcel.getValue(id)) if (seenKeys.add(key)) blocked.addLast(key)
                    }
                }
            }
            val batches = (candidates - skipped).chunked(500)
            for (ids in batches) dao.deleteParcelEvents(ids)
            PruneResult(batches.sumOf { dao.deleteParcels(it) }, skipped.size)
        }
        if (result.deletedParcels > 0) onChanged()
        return result
    }

    suspend fun clearDemo() {
        val changed = database.withTransaction {
            dao.deleteDemoEvents()
            dao.deleteDemoParcels()
        }
        if (changed > 0) onChanged()
    }

    internal suspend fun importWebParcel(
        preview: ParsedWebParcel, sessionCurrent: suspend () -> Boolean
    ): WebImportOutcome? {
        val number = preview.number
        if (CarrierDetector.normalizeNumber(number) != number || preview.nodes.isEmpty()) return null
        val result = database.withTransaction {
            val carrier = preview.carrier?.name
            val candidates = dao.findByTrackingNumber(false, number)
            val existing = candidates.singleOrNull { carrier != null && it.confirmedCarrierCode == carrier }
                ?: candidates.singleOrNull()?.takeIf { matchesParcelIdentity(it, number, carrier) }
            if (existing == null && candidates.any { compatible(it.confirmedCarrierCode, carrier) }) {
                return@withTransaction null
            }
            if (!sessionCurrent()) return@withTransaction null
            val now = System.currentTimeMillis()
            val parcel = existing?.copy(confirmedCarrierCode = existing.confirmedCarrierCode ?: carrier)
                ?: ParcelEntity(UUID.randomUUID().toString(), false, null, carrier, number,
                    null, null, null, 0, LogisticsStatus.UNKNOWN, 0, UserPickupState.NOT_APPLICABLE, now, now)
            if (existing == null) dao.insertParcel(parcel)
            else if (parcel != existing) dao.updateParcel(parcel.copy(updatedAt = now))
            val (count, updated) = saveTrackingNodes(parcel, preview.nodes, preview.nodes.last().status)
            WebImportOutcome(parcel.parcelId, count) to (existing != parcel || count > 0 || updated)
        } ?: return null
        if (result.second) onChanged()
        return result.first
    }

    suspend fun recordManualWebSync(
        parcelId: String, expectedTrackingNumber: String, nodes: List<ParsedWebNode>, latestStatus: LogisticsStatus,
        automatic: Boolean = false, beforeWrite: suspend () -> Boolean = { true }
    ): Int? {
        val (count, updated) = database.withTransaction {
            val parcel = dao.find(parcelId) ?: return@withTransaction null
            if (parcel.normalizedTrackingNumber != expectedTrackingNumber || expectedTrackingNumber.isBlank()) {
                return@withTransaction null
            }
            if (automatic && (parcel.isDemo || parcel.userPickupState in
                    setOf(UserPickupState.PICKED_UP, UserPickupState.ARCHIVED))) return@withTransaction null
            if (!beforeWrite()) return@withTransaction null
            saveTrackingNodes(parcel, nodes, latestStatus)
        } ?: return null
        if (count > 0 || updated) onChanged()
        return count
    }

    private suspend fun saveTrackingNodes(
        parcel: ParcelEntity, nodes: List<ParsedWebNode>, latestStatus: LogisticsStatus
    ): Pair<Int, Boolean> {
        val latestAt = nodes.maxOfOrNull { it.eventAt } ?: return 0 to false
        val count = nodes.count { node ->
            !dao.hasTrackingNode(parcel.parcelId, node.eventAt, node.status) &&
                dao.insertNode(TrackingNodeEntity(
                    parcelId = parcel.parcelId,
                    fingerprint = fingerprintOf(node.eventAt.toString(), node.status.name),
                    eventAt = node.eventAt, status = node.status, description = node.description, city = node.city
                )) != -1L
        }
        val updated = latestStatus != LogisticsStatus.UNKNOWN &&
            nodes.any { it.eventAt == latestAt && it.status == latestStatus } &&
            (parcel.logisticsStatus == LogisticsStatus.UNKNOWN || latestAt >= parcel.logisticsAt) &&
            !(parcel.logisticsStatus == LogisticsStatus.SIGNED && latestStatus.progress in 1..4) &&
            (parcel.logisticsStatus != latestStatus || parcel.logisticsAt != latestAt)
        if (updated || count > 0) {
            dao.updateParcel(parcel.copy(
                logisticsStatus = if (updated) latestStatus else parcel.logisticsStatus,
                logisticsAt = if (updated) latestAt else parcel.logisticsAt,
                updatedAt = System.currentTimeMillis()
            ))
        }
        return count to updated
    }
}
