package com.expressradar.hyper.widget

import com.expressradar.hyper.data.local.WidgetParcel

data class WidgetDataSnapshot(val pickups: List<WidgetParcel>, val transit: WidgetParcel?, val totalWaitingCount: Int) {
    fun overflowLabel(displayed: Int): String? =
        if (totalWaitingCount > displayed) "还有 ${totalWaitingCount - displayed} 件 · 共 $totalWaitingCount 件" else null

    companion object {
        fun from(parcels: List<WidgetParcel>, totalWaitingCount: Int) =
            WidgetDataSnapshot(parcels.filter { it.isPickup }, parcels.firstOrNull { !it.isPickup }, totalWaitingCount)
    }
}
