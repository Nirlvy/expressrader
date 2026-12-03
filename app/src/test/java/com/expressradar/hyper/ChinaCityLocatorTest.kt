package com.expressradar.hyper

import com.expressradar.hyper.tracking.ChinaCityLocator
import org.junit.Assert.*
import org.junit.Test

class ChinaCityLocatorTest {
    @Test fun readsCityAndCoordinatesOffline() {
        val found = ChinaCityLocator.locate("浙江省杭州市余杭区转运中心 已离开")!!
        assertEquals("杭州", found.name)
        assertEquals(30.2741, found.latitude, 0.0001)
        assertEquals(120.1551, found.longitude, 0.0001)
        assertEquals("重庆", ChinaCityLocator.locate("重庆市中转站已到达")?.name)
        assertEquals("浦东新区", ChinaCityLocator.locate("浦东新区派送站")?.name)
    }

    @Test fun ignoresDestinationAndAddressAmbiguity() {
        assertEquals("广州", ChinaCityLocator.locate("已离开广州分拨中心，发往上海")?.name)
        assertNull(ChinaCityLocator.locate("已发往上海"))
        assertNull(ChinaCityLocator.locate("北京市上海路营业部").takeIf { it?.name == "上海" })
        assertNull(ChinaCityLocator.locate("正在派送，位置未提供"))
    }
}
