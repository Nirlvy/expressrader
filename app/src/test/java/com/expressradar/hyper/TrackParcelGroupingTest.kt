package com.expressradar.hyper

import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.ui.ParcelFilter
import com.expressradar.hyper.ui.homeParcelSection
import com.expressradar.hyper.ui.partitionTrackParcels
import org.junit.Assert.assertEquals
import org.junit.Test

class TrackParcelGroupingTest {
    @Test fun waitingPickupTakesPriorityOverSignedInBothScreens() {
        val signed = parcel("signed", UserPickupState.NOT_APPLICABLE, LogisticsStatus.SIGNED)
        val waiting = parcel("waiting", UserPickupState.WAITING_PICKUP, LogisticsStatus.SIGNED)
        val archived = parcel("archived", UserPickupState.ARCHIVED, LogisticsStatus.UNKNOWN)
        val picked = parcel("picked", UserPickupState.PICKED_UP, LogisticsStatus.SIGNED)
        val (active, archive) = partitionTrackParcels(listOf(signed, archived, waiting, picked))
        assertEquals(listOf(waiting), active)
        assertEquals(ParcelFilter.PICKUP, homeParcelSection(waiting.parcel))
        assertEquals(listOf(signed, archived, picked), archive)
        assertEquals(UserPickupState.PICKED_UP, archive.last().parcel.userPickupState)
        assertEquals(ParcelFilter.DONE, homeParcelSection(signed.parcel))
        assertEquals(emptyList<ParcelWithNodes>() to emptyList<ParcelWithNodes>(), partitionTrackParcels(emptyList()))
    }

    private fun parcel(id: String, state: UserPickupState, status: LogisticsStatus) = ParcelWithNodes(
        ParcelEntity(parcelId = id, isDemo = false, title = null, confirmedCarrierCode = null,
            normalizedTrackingNumber = null, pickupCode = null, pickupStation = null, pickupShelf = null,
            pickupEvidenceAt = 0, logisticsStatus = status, logisticsAt = 1, userPickupState = state,
            createdAt = 1, updatedAt = 1),
        emptyList()
    )
}
