package com.expressradar.hyper

import com.expressradar.hyper.capture.ScreenNode
import com.expressradar.hyper.capture.ScreenTextLogisticsExtractor
import com.expressradar.hyper.data.local.LogisticsStatus
import org.junit.Assert.*
import org.junit.Test

class ScreenTextLogisticsExtractorTest {
    private val app = ScreenTextLogisticsExtractor.PINDUODUO
    private val a = ScreenNode(children = listOf(
        ScreenNode("商品名称：运动鞋"), ScreenNode("快递公司：顺丰速运"),
        ScreenNode("运单号：SF0000123456789"), ScreenNode("上海市已揽收")
    ))
    private val b = ScreenNode(children = listOf(
        ScreenNode("快递公司：中通快递"), ScreenNode("运单号：00000098765432"), ScreenNode("杭州市正在派送")
    ))

    @Test fun actualPinduoduoDetailKeepsItsPickupPanelAndIgnoresRecommendations() {
        val screen = ScreenNode("查看物流", listOf(
            ScreenNode(children = listOf(
                ScreenNode("待取件，已放入代收点"), ScreenNode("取件码"), ScreenNode("03-2-84"),
                ScreenNode("妈妈驿站代收点｜云杉新街45号便利店内")
            )),
            ScreenNode(children = listOf(
                ScreenNode("圆通快递：YT0000001234567"), ScreenNode("复制"), ScreenNode("待取件 今天 17:47:30"),
                ScreenNode("您的快件已到达[妈妈驿站]云杉新街45号便利店内，请及时取件。"),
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
        assertEquals(LogisticsStatus.ARRIVED_STATION, row.status)
        assertEquals("com.xunmeng.pinduoduo", row.sourceAppPackage)
        assertNull(row.title)
    }

    @Test fun multipleParcelsStayInsideTheirCards() {
        val screen = ScreenNode("待收货", listOf(ScreenNode("商品名称：列表标题"), ScreenNode(children = listOf(a, b))))
        val results = ScreenTextLogisticsExtractor.extract(app, screen)
        assertEquals(2, results.size)
        assertEquals("运动鞋", results.first { it.trackingNumber == "SF0000123456789" }.title)
        assertEquals("SF", results.first { it.trackingNumber == "SF0000123456789" }.confirmedCarrierCode)
        assertNull(results.first { it.trackingNumber == "00000098765432" }.title)
        assertEquals("ZTO", results.first { it.trackingNumber == "00000098765432" }.confirmedCarrierCode)
        assertEquals("杭州", results.first { it.trackingNumber == "00000098765432" }.nodeCity)
    }

    @Test fun ignoresLoginPaymentChatAndUnrelatedWindow() {
        for (text in listOf("立即登录", "确认支付", "客服聊天", "广告", "速递雷达")) {
            assertTrue(ScreenTextLogisticsExtractor.extract(app, ScreenNode("物流详情", listOf(a, ScreenNode(text)))).isEmpty())
        }
        val unrelated = ScreenNode("订单详情", listOf(ScreenNode("运单号：SF0000123456789"), ScreenNode("上海市已揽收")))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, unrelated).isEmpty())
        assertTrue(ScreenTextLogisticsExtractor.extract("com.expressradar.hyper", ScreenNode("物流详情", listOf(a))).isEmpty())
    }

    @Test fun cannotStitchAOneNumberCardToItsNeighbor() {
        val unrelated = ScreenNode("商品名称：别的订单")
        val screen = ScreenNode("待收货", listOf(unrelated, b))
        val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
        assertNull(result.title)
        assertEquals("00000098765432", result.trackingNumber)
    }

    @Test fun skipsMaskedIdentity() {
        val masked = ScreenNode("物流详情", listOf(ScreenNode("运单号：SF***123456"), ScreenNode("已揽收")))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, masked).isEmpty())
    }

    @Test fun incompleteSiblingCardsNeverSupplyEachOthersFields() {
        val number = ScreenNode("运单号：000123456789")
        val product = ScreenNode(children = listOf(
            ScreenNode("商品名称：商品B"), ScreenNode("快递公司：顺丰"), ScreenNode("杭州正在派送")
        ))
        for (cardA in listOf(number, ScreenNode(children = listOf(number)))) {
            for (siblings in listOf(listOf(cardA, product), listOf(product, cardA))) {
                for (heading in listOf("待收货", "物流详情")) {
                    val screen = ScreenNode(heading, listOf(ScreenNode(children = siblings)))
                    val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
                    assertEquals("000123456789", result.trackingNumber)
                    assertNull(result.title)
                    assertNull(result.confirmedCarrierCode)
                    assertNull(result.nodeCity)
                    assertEquals(LogisticsStatus.UNKNOWN, result.status)
                }
            }
        }
    }

    @Test fun plainListContainerCannotPairTwoSingleLineLeaves() {
        val number = ScreenNode("运单号：000123456789")
        val carrier = ScreenNode("快递公司：顺丰")
        val container = ScreenNode(children = listOf(number, carrier))
        val result = ScreenTextLogisticsExtractor.extract(app, ScreenNode("待收货", listOf(container))).single()
        assertEquals("000123456789", result.trackingNumber)
        assertNull(result.confirmedCarrierCode)

        val genericHeading = ScreenTextLogisticsExtractor.extract(app, ScreenNode("查看物流", listOf(container))).single()
        assertNull(genericHeading.confirmedCarrierCode)
    }

    @Test fun plainListContainerStaysUnconfirmedBesideAnotherNumberOrCard() {
        val container = ScreenNode(children = listOf(
            ScreenNode("运单号：000123456789"), ScreenNode("快递公司：顺丰")
        ))
        val number = ScreenNode("运单号：000987654321")
        for ((neighbors, expectedNumbers) in listOf(
            listOf(number) to setOf("000123456789", "000987654321"),
            listOf(b) to setOf("000123456789", "00000098765432"),
            listOf(a, b) to setOf("000123456789", "SF0000123456789", "00000098765432")
        )) {
            val parent = ScreenNode(children = listOf(container) + neighbors)
            val results = ScreenTextLogisticsExtractor.extract(app, ScreenNode("待收货", listOf(parent)))
            assertEquals(expectedNumbers, results.map { it.trackingNumber }.toSet())
            assertNull(results.single { it.trackingNumber == "000123456789" }.confirmedCarrierCode)
        }
    }

    @Test fun listWaybillDoesNotBorrowCarrierFromCollectionItemWithoutWaybill() {
        val screen = ScreenNode("待收货", listOf(
            ScreenNode("运单号：000123456789"),
            ScreenNode("快递公司：顺丰", isCollectionItem = true)
        ))
        val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
        assertEquals("000123456789", result.trackingNumber)
        assertNull(result.confirmedCarrierCode)
    }

    @Test fun explicitCollectionCanPairFieldsWithinItsDirectItems() {
        val card = ScreenNode(children = listOf(
            ScreenNode("运单号：000123456789"),
            ScreenNode(children = listOf(ScreenNode("快递公司：顺丰")))
        ))
        val collection = ScreenNode(isCollection = true, children = listOf(card, b))
        val results = ScreenTextLogisticsExtractor.extract(app, ScreenNode("待收货", listOf(collection)))
        assertEquals(2, results.size)
        assertEquals("SF", results.single { it.trackingNumber == "000123456789" }.confirmedCarrierCode)
        assertEquals("ZTO", results.single { it.trackingNumber == "00000098765432" }.confirmedCarrierCode)
    }

    @Test fun pinduoduoDetailRecognizesCarrierWithBareNumber() {
        for ((text, carrier, number) in listOf(
            Triple("极兔速递 JT5291847362019", "JT", "JT5291847362019"),
            Triple("圆通速递：YT8829104756123", "YTO", "YT8829104756123"),
            Triple("中通快递 78392018472910", "ZTO", "78392018472910"),
            Triple("顺丰速运 SF1490827361542", "SF", "SF1490827361542")
        )) {
            val details = ScreenNode("物流详情", listOf(ScreenNode(text), ScreenNode("复制")))
            val captured = ScreenTextLogisticsExtractor.extract(app, details).single()
            assertEquals(carrier, captured.confirmedCarrierCode)
            assertEquals(number, captured.trackingNumber)
        }
    }

    @Test fun mixedCandidateCardsCannotBorrowASiblingCarrierOrStatus() {
        val labeled = ScreenNode(children = listOf(ScreenNode("运单号：78392018472910")), isCollectionItem = true)
        val bare = ScreenNode(children = listOf(ScreenNode("极兔速递 JT5291847362019"),
            ScreenNode("杭州市正在派送")), isCollectionItem = true)
        val screen = ScreenNode("物流详情", listOf(labeled, bare, ScreenNode("快递公司：顺丰")))
        val rows = ScreenTextLogisticsExtractor.extract(app, screen)
        assertEquals(2, rows.size)
        val first = rows.single { it.trackingNumber == "78392018472910" }
        assertNull(first.confirmedCarrierCode)
        assertEquals(LogisticsStatus.UNKNOWN, first.status)
        assertNull(first.nodeCity)
        val second = rows.single { it.trackingNumber == "JT5291847362019" }
        assertEquals("JT", second.confirmedCarrierCode)
        assertEquals("杭州", second.nodeCity)
    }

    @Test fun singleDetailPairsCarrierAndNumberInOneNodeOrNeighboringNodes() {
        val formats = listOf(
            listOf(ScreenNode("极兔速递\nJT5291847362019")),
            listOf(ScreenNode("极兔速递"), ScreenNode("JT5291847362019")),
            listOf(ScreenNode("极兔速递"), ScreenNode("："), ScreenNode("JT5291847362019 复制")),
            listOf(ScreenNode("极兔速递：\n JT5291847362019复制"))
        )
        for (heading in listOf("查看物流", "订单详情", "物流信息", "物流跟踪", "快递信息", "")) {
            for (identity in formats) {
                val page = ScreenNode(heading, identity + listOf(ScreenNode("复制"), ScreenNode("杭州市正在派送")))
                val captured = ScreenTextLogisticsExtractor.extract(app, page).single()
                assertEquals("JT", captured.confirmedCarrierCode)
                assertEquals("JT5291847362019", captured.trackingNumber)
                assertEquals("杭州", captured.nodeCity)
                assertEquals(LogisticsStatus.DELIVERING, captured.status)
            }
        }
        val titleless = ScreenNode(children = formats[1])
        assertEquals("JT", ScreenTextLogisticsExtractor.extract(app, titleless).single().confirmedCarrierCode)
        val titledProductWithNoPageHeading = ScreenTextLogisticsExtractor.extract(app, a).single()
        assertEquals("SF0000123456789", titledProductWithNoPageHeading.trackingNumber)
    }

    @Test fun genericHeadingsAndStatusesRequireACompleteWaybill() {
        for (identity in listOf("", "13812345678", "JT5291…2019", "JT5291****2019", "订单号：JT5291847362019")) {
            val page = ScreenNode("订单详情", listOf(ScreenNode("极兔速递"), ScreenNode(identity),
                ScreenNode("复制"), ScreenNode("到达杭州市")))
            assertTrue(identity, ScreenTextLogisticsExtractor.extract(app, page).isEmpty())
        }
        val masked = ScreenNode("物流详情", listOf(ScreenNode("极兔速递 JT52918473"), ScreenNode("****62019")))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, masked).isEmpty())
        val wrappedMask = masked.copy(children = listOf(masked.children.first(),
            ScreenNode(children = listOf(masked.children.last()))))
        assertTrue(ScreenTextLogisticsExtractor.extract(app, wrappedMask).isEmpty())
    }

    @Test fun listPairsWithinEachCardAndNeverAcrossTwoPartialCards() {
        val first = ScreenNode(isCollectionItem = true, children = listOf(
            ScreenNode("极兔速递"), ScreenNode("JT5291847362019"), ScreenNode("杭州正在派送")
        ))
        val second = ScreenNode(isCollectionItem = true, children = listOf(
            ScreenNode("中通快递"), ScreenNode("78392018472910"), ScreenNode("南京已签收")
        ))
        val danglingCarrier = ScreenNode("顺丰速运", isCollectionItem = true)
        val danglingNumber = ScreenNode("SF1490827361542", isCollectionItem = true)
        val results = ScreenTextLogisticsExtractor.extract(app,
            ScreenNode("待收货", listOf(first, second, danglingCarrier, danglingNumber), isCollection = true))
        assertEquals(listOf("JT5291847362019", "78392018472910"), results.map { it.trackingNumber })
        assertEquals(listOf("杭州", "南京"), results.map { it.nodeCity })
    }

    @Test fun independentTitledRecommendationWithAnotherNumberStaysOutsideTheDrawer() {
        val own = ScreenNode(children = listOf(
            ScreenNode("极兔速递"), ScreenNode("JT5291847362019"), ScreenNode("杭州已发货")
        ))
        val recommendation = ScreenNode(children = listOf(
            ScreenNode("商品名称：推荐商品"), ScreenNode("顺丰速运 SF1490827361542"), ScreenNode("北京已签收")
        ))
        val page = ScreenNode("查看物流", listOf(recommendation, own))
        val result = ScreenTextLogisticsExtractor.extract(app, page).single()
        assertEquals("JT5291847362019", result.trackingNumber)
        assertEquals(LogisticsStatus.IN_TRANSIT, result.status)
        assertEquals("杭州", result.nodeCity)
    }

    @Test fun detailPageAndExplicitCollectionItemCanPairFields() {
        val card = ScreenNode(children = listOf(
            ScreenNode("运单号：000123456789"), ScreenNode(children = listOf(ScreenNode("快递公司：顺丰")))
        ))
        val detail = ScreenNode("物流详情", listOf(card))
        val list = ScreenNode("待收货", listOf(ScreenNode(isCollection = true, children = listOf(card.copy(isCollectionItem = true)))))
        for (screen in listOf(detail, list)) {
            val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
            assertEquals("000123456789", result.trackingNumber)
            assertEquals("SF", result.confirmedCarrierCode)
        }
    }

    @Test fun explicitCardCombinesNestedIdentityWithSiblingTimeline() {
        val identity = ScreenNode(children = listOf(
            ScreenNode("运单号：000123456789"), ScreenNode("快递公司：顺丰")
        ))
        val card = ScreenNode(children = listOf(identity, ScreenNode("杭州正在派送")), isCollectionItem = true)
        val result = ScreenTextLogisticsExtractor.extract(app, ScreenNode("物流详情", listOf(card))).single()
        assertEquals("000123456789", result.trackingNumber)
        assertEquals("SF", result.confirmedCarrierCode)
        assertEquals(LogisticsStatus.DELIVERING, result.status)
        assertEquals("杭州", result.nodeCity)
    }

    @Test fun detailPageCombinesNestedIdentityWithSiblingTimelineWithoutCardMarker() {
        val identity = ScreenNode(children = listOf(
            ScreenNode("运单号：000123456789"), ScreenNode("快递公司：顺丰")
        ))
        val screen = ScreenNode("物流详情", listOf(identity, ScreenNode("杭州正在派送")))
        val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
        assertEquals("000123456789", result.trackingNumber)
        assertEquals("SF", result.confirmedCarrierCode)
        assertEquals(LogisticsStatus.DELIVERING, result.status)
        assertEquals("杭州", result.nodeCity)
    }

    @Test fun detailPageKeepsOwnLogisticsWhileExcludingRecommendation() {
        val number = ScreenNode("运单号：000123456789")
        val logistics = ScreenNode(children = listOf(
            ScreenNode("快递公司：顺丰"), ScreenNode("杭州正在派送")
        ))
        val recommendation = ScreenNode(children = listOf(
            ScreenNode("商品名称：推荐商品"), ScreenNode("快递公司：中通"), ScreenNode("北京市已签收")
        ))
        val ownLogistics = listOf(number, logistics)
        for (card in listOf(recommendation, recommendation.copy(isCollectionItem = true))) {
            for (position in 0..ownLogistics.size) {
                val children = ownLogistics.toMutableList().apply { add(position, card) }
                val screen = ScreenNode("物流详情", children)
                val results = ScreenTextLogisticsExtractor.extract(app, screen)
                assertEquals("isCollectionItem=${card.isCollectionItem}, position=$position", 1, results.size)
                val result = results.single()
                assertEquals("000123456789", result.trackingNumber)
                assertEquals("SF", result.confirmedCarrierCode)
                assertEquals(LogisticsStatus.DELIVERING, result.status)
                assertEquals("杭州", result.nodeCity)
                assertNull(result.title)
            }
        }
    }

    @Test fun nestedLogisticsFieldsStayWithTheirTrackingNumber() {
        val number = ScreenNode("运单号：000123456789")
        val logistics = ScreenNode(children = listOf(
            ScreenNode("快递公司：顺丰"), ScreenNode("杭州正在派送")
        ))
        val card = ScreenNode(children = listOf(number, logistics))
        val item = card.copy(isCollectionItem = true)
        val titledItem = item.copy(children = listOf(number, logistics.copy(
            children = listOf(ScreenNode("商品名称：商品A")) + logistics.children
        )))
        val detail = ScreenNode("物流详情", listOf(card))
        val detailWithItem = ScreenNode("物流详情", listOf(item))
        val detailWithTitledItem = ScreenNode("物流详情", listOf(titledItem))
        val list = ScreenNode("待收货", listOf(ScreenNode(isCollection = true, children = listOf(item))))
        for (screen in listOf(detail, detailWithItem, detailWithTitledItem, list)) {
            val result = ScreenTextLogisticsExtractor.extract(app, screen).single()
            assertEquals("000123456789", result.trackingNumber)
            assertEquals("SF", result.confirmedCarrierCode)
            assertEquals(LogisticsStatus.DELIVERING, result.status)
            assertEquals("杭州", result.nodeCity)
        }
    }
}
