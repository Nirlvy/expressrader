package com.expressradar.hyper

import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.tracking.WebTrackingPageParser
import com.expressradar.hyper.ui.WebTrackingSource
import com.expressradar.hyper.ui.allowedTrackingNavigation
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class WebTrackingPageParserTest {
    private val now = Instant.parse("2026-12-02T12:00:00Z").toEpochMilli()
    private val number = "JT5291847362019"
    private val baidu = """
        百度
        快递查询结果
        极兔速递 $number 复制
        物流详情
        2026-11-27 14:15:30
        快件已到驿站，杭州市青禾街42号3栋201室，联系电话：13812345678，取件码 000623
        2026-11-26 08:06:00 已离开上海市分拨中心
        2026-11-25 16:50:00 广州市快件已揽收
        相关搜索
        2026-11-28 16:50:00 北京已签收
    """.trimIndent()
    @Test fun baiduResultReturnsChronologicalEventsWithSanitizedDetails() {
        val nodes = WebTrackingPageParser.parse(baidu, number, now)
        assertEquals(listOf("广州", "上海", "杭州"), nodes.map { it.city })
        assertEquals(listOf("已揽收", "已从物流节点发出", "已到驿站"), nodes.map { it.description })
        assertEquals(LogisticsStatus.ARRIVED_STATION, nodes.last().status)
        assertEquals("2026-11-27 14:15:30", nodes.last().timeText)
        assertEquals(Instant.parse("2026-11-27T06:15:30Z").toEpochMilli(), nodes.last().eventAt)
    }

    @Test fun officialResultRecognizesNumberCopyAndDateTimeOnSeparateRows() {
        val text = """
            顺丰速运
            物流轨迹
            SF1490827361542 复制
            已签收 2026-11-27
            18:04:03
            【杭州市】快件已签收。详细地址：青禾路42号3栋
            在途中 2026/11/26 23:59
            快件到达【南京市】分拨中心
            2026/11/26
            09:14
            【苏州市】快件已揽收
            此快递单有疑问，可联系顺丰速运客服电话
        """.trimIndent()
        val nodes = WebTrackingPageParser.parse(text, "SF1490827361542", now)
        assertEquals(listOf("苏州", "南京", "杭州"), nodes.map { it.city })
        assertEquals(listOf(LogisticsStatus.COLLECTED, LogisticsStatus.IN_TRANSIT, LogisticsStatus.SIGNED),
            nodes.map { it.status })
        assertEquals("2026-11-27 18:04:03", nodes.last().timeText)
    }

    @Test fun rejectsAdsSearchSnippetsChallengesAndOtherWaybills() {
        val fixtures = listOf(
            "百度\n$number\n2026-11-27 14:15:30 杭州已到驿站",
            "百度\n搜索摘要：快递查询\n运单号：$number\n2026-11-27 14:15:30 杭州已到驿站",
            "快递查询结果\n运单号：$number\n广告\n2026-11-27 14:15:30 杭州已到驿站",
            "快递查询结果\n广告\n运单号：$number\n2026-11-27 14:15:30 杭州已到驿站",
            "快递查询结果\n运单号：$number\n2026-02-30 14:15:30 杭州已到驿站",
            "快递查询结果\n订单号：$number\n2026-11-27 14:15:30 杭州已到驿站",
            "$baidu\n百度安全验证\n请拖动滑块",
            "$baidu\n请输入收/寄件人手机号后四位进行验证",
            "$baidu\n运单号：SF1490827361542",
            baidu.replace(number, "SF1490827361542")
        )
        for (fixture in fixtures) assertTrue(fixture, WebTrackingPageParser.parse(fixture, number, now).isEmpty())
    }

    @Test fun queryUrlsEncodeOnlyTheChosenCarrierAndWaybillAndNavigationChecksExactHosts() {
        val baiduUrl = WebTrackingSource.BAIDU.url(Carrier.JT, number).toHttpUrl()
        assertEquals("极兔 $number", baiduUrl.queryParameter("word"))
        assertEquals(number, WebTrackingSource.BAIDU.url(null, number).toHttpUrl().queryParameter("word"))
        assertTrue(allowedTrackingNavigation(baiduUrl.toString(), WebTrackingSource.BAIDU))
        assertTrue(allowedTrackingNavigation("https://verify.baidu.com/", WebTrackingSource.BAIDU))
        for (url in listOf("http://m.baidu.com/", "intent://m.baidu.com/", "baiduboxapp://m.baidu.com/",
            "https://m.baidu.com.evil.invalid/", "https://m.baidu.com@evil.invalid/", "https://evil.invalid@m.baidu.com/",
            "https://m.baidu.com:444/", "file:///data/example", "content://m.baidu.com/")) {
            assertFalse(url, allowedTrackingNavigation(url, WebTrackingSource.BAIDU))
        }
    }

    @Test fun rejectsMaskedIdentityPlaceholderResultAndOversizedText() {
        for (text in listOf("$baidu\n运单号：JT52****2019", "$baidu\nJT52****2019 复制",
            "$baidu\n运单号\nJT52****2019", "$baidu\n暂无物流", "$baidu\n" + "x".repeat(24_000))) {
            assertTrue(text.take(160), WebTrackingPageParser.parse(text, number, now).isEmpty())
        }
    }

    @Test fun clearlyLabeledSingleParcelSupportsNavigationHeaderYearRolloverAndRepeatedNumber() {
        val january = Instant.parse("2026-01-02T02:00:00Z").toEpochMilli()
        val page = """
            登录/注册
            运单号：$number
            摘要
            运单追踪
            运单号：$number
            快递公司：极兔速递
            1月2日 08:15 杭州已签收，收件地址：青禾路42号，取件码001923
            12-31 18:30 上海已发出
            运单号：$number
        """.trimIndent()
        val preview = requireNotNull(WebTrackingPageParser.extractParcelForImport(page, january))
        assertEquals(number, preview.number)
        assertEquals(Carrier.JT, preview.carrier)
        assertEquals(listOf("2025-12-31 18:30:00", "2026-01-02 08:15:00"), preview.nodes.map { it.timeText })
        assertEquals(listOf("上海", "杭州"), preview.nodes.map { it.city })
        assertFalse(preview.nodes.toString().contains("001923"))
        for (unsafe in listOf("订单列表\n$page", "$page\n运单号：SF1490827361542",
            "$page\n运单号：JT5291847\nＸx62019", "$page\nJT5291****\n复制", "$page\n请先登录", "$page\n" + "a".repeat(24_000),
            baidu)) {
            assertNull(unsafe.take(100), WebTrackingPageParser.extractParcelForImport(unsafe, january))
        }
    }

    @Test fun timeAllowsExactlyOneDayAheadAndFiltersOnlyTheUnexpectedRow() {
        val page = """
            查询结果
            运单号：$number
            2026-12-03 20:00:01 杭州市已签收
            2026-12-03 20:00:00 已到达南京市
        """.trimIndent()
        val node = WebTrackingPageParser.parse(page, number, now).single()
        assertEquals("南京", node.city)
        assertEquals(now + 86_400_000L, node.eventAt)
    }
}
