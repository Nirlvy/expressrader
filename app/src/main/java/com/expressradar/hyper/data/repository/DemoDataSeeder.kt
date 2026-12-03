package com.expressradar.hyper.data.repository

import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.SourceType

suspend fun ExpressRepository.enableDemo() {
    val now = System.currentTimeMillis()
    val samples = listOf(
        CaptureFields(title = "演示 · 日用品", pickupCode = "7-2-3156", pickupStation = "青禾路菜鸟驿站",
            pickupShelf = "7-2", status = LogisticsStatus.ARRIVED_STATION),
        CaptureFields(title = "演示 · 图书", pickupCode = "052781", pickupStation = "云杉路丰巢智能柜",
            pickupShelf = "A06", status = LogisticsStatus.ARRIVED_STATION),
        CaptureFields(title = "演示 · 运动鞋", confirmedCarrierCode = "SF", trackingNumber = "SF0000123456789",
            status = LogisticsStatus.IN_TRANSIT, nodeDescription = "已离开武汉分拨中心", nodeCity = "武汉"),
        CaptureFields(title = "演示 · 运动鞋", confirmedCarrierCode = "SF", trackingNumber = "SF0000123456789",
            status = LogisticsStatus.DELIVERING, nodeDescription = "杭州站点正在派送", nodeCity = "杭州")
    )
    capture(samples.mapIndexed { index, fields ->
        Observation(SourceType.DEMO, "sample-$index", fields, now - (samples.size - index) * 60000L, now)
    })
}
