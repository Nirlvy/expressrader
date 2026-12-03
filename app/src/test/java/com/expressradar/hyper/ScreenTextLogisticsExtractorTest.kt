package com.expressradar.hyper

import com.expressradar.hyper.capture.ScreenNode
import com.expressradar.hyper.capture.ScreenTextLogisticsExtractor
import com.expressradar.hyper.capture.TRUNCATED_TEXT_BOUNDARY
import org.junit.Assert.*
import org.junit.Test

class ScreenTextLogisticsExtractorTest {
    private val app = ScreenTextLogisticsExtractor.PINDUODUO

    @Test fun detailKeepsItsPickupPanelAndIgnoresRecommendations() {
        val screen = ScreenNode("查看物流", listOf(
            ScreenNode(children = listOf(
                ScreenNode("待取件，已放入代收点"), ScreenNode("取件码"), ScreenNode("03-2-84"),
                ScreenNode("妈妈驿站代收点｜云杉新街45号便利店内"), ScreenNode("货架号：A-2")
            )),
            ScreenNode(children = listOf(
                ScreenNode("圆通快递：YT0000001234567"), ScreenNode("复制"),
                ScreenNode("订单编号：260101-000000000000001"), ScreenNode("登录验证码 026815")
            )),
            ScreenNode("为你推荐"), ScreenNode("商品名称：推荐商品"),
            ScreenNode("顺丰快递：SF1490827361542"), ScreenNode("取件码123456")
        ))
        val row = ScreenTextLogisticsExtractor.extract(app, screen).single()
        assertEquals("YTO", row.confirmedCarrierCode)
        assertEquals("YT0000001234567", row.trackingNumber)
        assertEquals("03-2-84", row.pickupCode)
        assertEquals("妈妈驿站代收点｜云杉新街45号便利店内", row.pickupStation)
        assertEquals("A-2", row.pickupShelf)
        assertEquals(app, row.sourceAppPackage)
    }

    @Test fun twoWaybillFreeCardsAndSameCodeAtDifferentStationsKeepTheirIdentities() {
        val first = card("取件码", "001234", "青禾驿站")
        val second = card("开柜码", "001234", "云杉驿站")
        val third = card("提件码", "009876", "青禾驿站")
        val results = ScreenTextLogisticsExtractor.extract(app,
            ScreenNode("待收货", listOf(otherCards(first, second, third, first))))
        assertEquals(listOf("001234", "001234", "009876"), results.map { it.pickupCode })
        assertEquals(listOf("青禾驿站", "云杉驿站", "青禾驿站"), results.map { it.pickupStation })
        assertTrue(results.all { it.trackingNumber == null })
        assertEquals(3, results.map { ScreenTextLogisticsExtractor.sourceKey(app, it) }.toSet().size)
    }

    @Test fun sameCodeWithTwoWaybillsIsTwoCards() {
        val first = card("取件码", "001234", "青禾驿站", "运单号：SF1490827361542")
        val second = card("取货码", "001234", "青禾驿站", "运单号：YT0000001234567")
        val results = ScreenTextLogisticsExtractor.extract(app, otherCards(first, second))
        assertEquals(listOf("SF1490827361542", "YT0000001234567"), results.map { it.trackingNumber })
    }

    @Test fun labelAndNumberAndStationNeverSpliceAcrossCardsOrSiblingSubtrees() {
        val first = ScreenNode("待取件", listOf(ScreenNode("取件码")), isCollectionItem = true)
        val second = ScreenNode("001234", listOf(ScreenNode("北门驿站")), isCollectionItem = true)
        val third = ScreenNode("取件码 008888", isCollectionItem = true)
        val results = ScreenTextLogisticsExtractor.extract(app, otherCards(first, second, third))
        assertEquals("008888", results.single().pickupCode)
        assertNull(results.single().pickupStation)
        val split = ScreenNode("取件详情", listOf(
            ScreenNode(children = listOf(ScreenNode("取件码"))),
            ScreenNode(children = listOf(ScreenNode("001234"), ScreenNode("青禾驿站")))
        ))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, split).isEmpty())
        val titled = ScreenNode("取件详情", listOf(
            ScreenNode("待取件", listOf(ScreenNode("取件码 002613"))),
            ScreenNode("待取件", listOf(ScreenNode("青禾驿站"), ScreenNode("运单号：SF1490827361542")))
        ))
        val isolated = ScreenTextLogisticsExtractor.extract(app, titled).single()
        assertEquals("002613", isolated.pickupCode)
        assertNull(isolated.pickupStation)
        assertNull(isolated.trackingNumber)
    }

    @Test fun loneTransitAndSensitivePagesAreIgnored() {
        val pickup = ScreenNode("取件码 001234")
        for (heading in listOf("立即登录", "确认支付", "客服聊天", "广告")) {
            assertTrue(ScreenTextLogisticsExtractor.extract(app,
                ScreenNode("物流详情", listOf(ScreenNode(heading), pickup))).isEmpty())
        }
        assertTrue(ScreenTextLogisticsExtractor.extract("other", ScreenNode("物流详情", listOf(pickup))).isEmpty())
        assertTrue(ScreenTextLogisticsExtractor.extract(app,
            ScreenNode("物流详情", listOf(ScreenNode("极兔速递 JT5291847362019"), ScreenNode("杭州市正在派送")))).isEmpty())
        for (text in listOf("验证码 001234", "货架码 001234", "取件码 001234，验证码001234", "取件码 001234…",
            "取件码 001234$TRUNCATED_TEXT_BOUNDARY", "取件码 001234**")) {
            assertTrue(text, ScreenTextLogisticsExtractor.extract(app, ScreenNode("物流详情", listOf(ScreenNode(text)))).isEmpty())
        }
    }

    @Test fun truncatedTreeOnlyAcceptsCompleteExplicitCards() {
        val detail = ScreenNode("物流详情", listOf(ScreenNode("取件码"), ScreenNode("001234")))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, detail, truncated = true).isEmpty())
        val list = otherCards(card("取件码", "001234", "青禾驿站"))
        assertEquals("001234", ScreenTextLogisticsExtractor.extract(app, list, truncated = true).single().pickupCode)
    }

    private fun otherCards(vararg cards: ScreenNode) = ScreenNode(children = cards.toList(), isCollection = true)

    private fun card(label: String, code: String, station: String, number: String? = null) =
        ScreenNode("待取件", listOfNotNull(ScreenNode(label), ScreenNode(code), ScreenNode(station),
            number?.let(::ScreenNode)), isCollectionItem = true)
}
