package com.expressradar.hyper

import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.capture.smsObservations
import com.expressradar.hyper.data.local.LogisticsStatus
import org.junit.Assert.*
import org.junit.Test

class SmsPickupParserTest {
    @Test fun appendedCodeRejectsAddressDateAndContactSuffixesWithoutChangingReplayFingerprints() {
        val fixtures = mapOf(
            "1000米" to "1000", "1000 米" to "1000", "2026年" to "2026", "88886666联系站长" to "88886666",
            "88886666 致电驿站" to "88886666", "88886666 请联系客服" to "88886666"
        )
        for ((suffix, previousCode) in fixtures) {
            val body = "取件码123456，$suffix"
            assertEquals(body, listOf("123456"), SmsPickupParser.parse(body).mapNotNull { it.pickupCode })
            assertEquals(body, listOf("123456", previousCode),
                SmsPickupParser.parsePreviousSms(body, false).mapNotNull { it.pickupCode })
        }
        val imports = SmsPickupParser.parseUserImport("取件码123456，1000米")
        assertEquals(listOf("123456", "1000"), imports.mapNotNull { it.pickupCode })
    }

    @Test fun legitimateSecondCodesPreserveWrappingSeparatorsAndLeadingZeros() {
        val fixtures = mapOf(
            "取件码123456、654321" to listOf("123456", "654321"),
            "取件码12-3-4567，12-3-4568" to listOf("12-3-4567", "12-3-4568"),
            "取件码（001234）、【005678】" to listOf("001234", "005678"),
            "取件码123456、654321，登录验证码777777" to listOf("123456", "654321")
        )
        for ((body, codes) in fixtures) {
            assertEquals(body, codes, SmsPickupParser.parse(body).mapNotNull { it.pickupCode })
            assertEquals(body, codes, SmsPickupParser.parsePreviousSms(body, false).mapNotNull { it.pickupCode })
        }
        assertTrue(SmsPickupParser.parse("登录验证码 123456").isEmpty())
        val clipped = "取件码123456，654321".padStart(SmsPickupParser.MAX_TEXT)
        assertEquals(listOf("123456"), SmsPickupParser.parse(clipped + "7").mapNotNull { it.pickupCode })
    }

    @Test fun recognizesOnlyCompleteShelfCodesInPickupInstructions() {
        val fixtures = mapOf(
            "【菜鸟驿站】您的包裹已到南门站，请凭 6-2-3012 到店领取" to "6-2-3012",
            "【兔喜】包裹已到，8-1-204 请及时取件" to "8-1-204",
            "【菜鸟驿站】请凭 01-02-0345 取件" to "01-02-0345",
            "【菜鸟驿站】请凭 １０－２－７５０７ 提货" to "10-2-7507",
            "【菜鸟驿站】请凭【6-2-3012】到店取件" to "6-2-3012",
            "【兔喜】包裹已到，6-2-3012 到店取" to "6-2-3012",
            "【兔喜】包裹已到，6-2-3012 到店领取您的包裹" to "6-2-3012",
            "【兔喜】包裹已到，请凭 6-2-3012" to "6-2-3012"
        )
        fixtures.forEach { (body, code) -> assertEquals(body, code, SmsPickupParser.parse(body).single().pickupCode) }
        val tooLate = "【菜鸟驿站】请凭 6-2-3012".padStart(SmsPickupParser.MAX_TEXT)
        assertTrue(SmsPickupParser.parse(tooLate + "8 领取").isEmpty())
        assertTrue(SmsPickupParser.parse(tooLate + "\n**78").isEmpty())
        for (value in listOf("2026-12-01", "138-1234-5678", "400-800-1234", "800-123-5678",
            "0571-8888-9999", "12-3456", "A-2-105", "A6-2-3012", "6-2-3012X", "6-2-3012＊",
            "6-2-3012×", "6-2-3012—", "6-2-3012·", "6-2-3012\u200B678", "6-2-3012元")) {
            val body = "【菜鸟驿站】请凭 $value 取件"
            assertTrue(body, SmsPickupParser.parse(body).isEmpty())
        }
        for (body in listOf(
            "【兔喜】包裹已到。请到店取件。营业公告 6-2-3012",
            "【兔喜】包裹已到，平台订单号 6-2-3012 取件",
            "【兔喜】包裹已到，快递单号 6-2-3012 取件",
            "【兔喜】包裹已到，金额 ¥6-2-3012 取件",
            "【兔喜】包裹已到，联系电话 6-2-3012 取件",
            "【菜鸟驿站】请凭 6-2-3012、7-2-3013 取件",
            "【菜鸟驿站】6-2-3012 7-2-3013 取件",
            "【菜鸟驿站】6-2-3012 取件，7-2-3013 领取",
            "【菜鸟驿站】登录验证码 6-2-3012，请凭 6-2-3012 取件",
            "【菜鸟驿站】6-2-3012 为登录验证码，请凭 6-2-3012 取件"
        )) assertTrue(body, SmsPickupParser.parse(body).isEmpty())
    }

    @Test fun rejectsWrappedOrderReferencesAndNonPickupStoreVisits() {
        for (body in listOf(
            "【兔喜】包裹已到，订单号【6-2-3012】请及时取件",
            "【兔喜】包裹已到，订单号[6-2-3012]请及时取件",
            "【兔喜】包裹已到，订单编号「6-2-3012」请及时取件",
            "【兔喜】包裹已到，单号（6-2-3012）请及时取件",
            "【兔喜】包裹已到，6-2-3012 到店装修",
            "【兔喜】包裹已到，6-2-3012 到店取号",
            "【兔喜】包裹已到，6-2-3012 到店领取优惠券",
            "【兔喜】包裹已到，6-2-3012 到店提货券",
            "【菜鸟驿站】请凭【6-2-3012】到店"
        )) assertTrue(body, SmsPickupParser.parse(body).isEmpty())
    }

    @Test fun truncatedSmsRejectsUnlabeledShelfCodesWithUnseenOtpTail() {
        val body = "【兔喜】包裹已到，8-1-204 请及时取件。".padEnd(SmsPickupParser.MAX_TEXT)
        val truncated = body + "8-1-204 为登录验证码"
        assertEquals("8-1-204", SmsPickupParser.parse(body).single().pickupCode)
        assertTrue(SmsPickupParser.parse(truncated).isEmpty())
        assertTrue(SmsPickupParser.parse(body, wasTruncated = true).isEmpty())
        assertTrue(smsObservations("106fixture", truncated, 100L).isEmpty())

        val labeled = "【兔喜】包裹已到，取件码 6-2-3012。".padEnd(SmsPickupParser.MAX_TEXT)
        assertEquals("6-2-3012", SmsPickupParser.parse(labeled + "普通说明").single().pickupCode)
    }

    @Test fun preservesIndependentCodesAndKeepsAmbiguousWaybillsSeparate() {
        assertEquals("01-02-0345", SmsPickupParser.parse(
            "【菜鸟驿站】登录验证码 6-2-3012，请凭 01-02-0345 取件；客服电话 400-800-1234"
        ).single().pickupCode)
        assertEquals(listOf("000623"), SmsPickupParser.parse(
            "【菜鸟驿站】请凭 6-2-3012 取件，取件码 000623"
        ).mapNotNull { it.pickupCode })
        assertEquals(listOf("000623"), SmsPickupParser.parse(
            "【菜鸟驿站】请凭 123456 取件，取件码 000623"
        ).mapNotNull { it.pickupCode })
        val fields = SmsPickupParser.parse(
            "取件码 000623、000624，运单号 SF0000123456789，运单号 JD0000123456789，派送中"
        )
        assertEquals(2, fields.size)
        assertTrue(fields.none { it.pickupCode != null && it.trackingNumber != null })
        assertTrue(SmsPickupParser.parse("【兔喜】6-2-3012 取件，运单号 JD0000123456789")
            .none { it.pickupCode != null && it.trackingNumber != null })
    }

    @Test fun preservesClearlyPairedWaybillsOnIndependentPickupLines() {
        val text = "取件码 001234，运单号 SF1490827361542\n取件码 001234，运单号 YT0000001234567"
        val expected = listOf("SF1490827361542", "YT0000001234567")
        assertEquals(expected, SmsPickupParser.parse(text).map { it.trackingNumber })
        assertEquals(expected, SmsPickupParser.parseUserImport(text).map { it.trackingNumber })
        val ambiguous = "取件码 001234、009876\n运单号 SF1490827361542，运单号 YT0000001234567"
        assertTrue(SmsPickupParser.parse(ambiguous).all { it.trackingNumber == null })
    }

    @Test fun chineseTemplates() {
        val fixtures = mapOf(
            "【菜鸟驿站】您的包裹已到青禾路菜鸟驿站，凭7-2-3156取件" to "7-2-3156",
            "【丰巢】您的包裹已存入丰巢快递柜，取件码：０５２７８１，格口A6" to "052781",
            "【兔喜生活】快件已放入兔喜生活，取件码2-1-6366" to "2-1-6366",
            "【妈妈驿站】请到钱塘妈妈驿站取件，取件码 12345" to "12345",
            "【多多驿站】取件码为8-3145，请及时取件" to "8-3145",
            "【顺丰速运】运单号：SF0000123456789，开柜码 551280，请至西门快递柜取件。" to "551280",
            "【京东快递】京东包裹已入柜，快递单号：JD0000022222222，取件码：771110" to "771110",
            "【近邻宝】请凭509613取包裹" to "509613",
            "【速递易】快递柜取货，开柜码091234" to "091234",
            "【极兔速递】包裹待取件，提货码：3-2891" to "3-2891",
            "【邮政】包裹已到驿站，取货码：008821" to "008821"
        )
        fixtures.forEach { (text, expected) ->
            val fields = SmsPickupParser.parse(text).single()
            assertEquals(text, expected, fields.pickupCode)
            assertEquals(LogisticsStatus.ARRIVED_STATION, fields.status)
        }
        val labeled = SmsPickupParser.parse("取件点：东门服务台；货架号：A-2；取件码：321450").single()
        assertEquals("东门服务台", labeled.pickupStation)
        assertEquals("A-2", labeled.pickupShelf)
    }

    @Test fun multiCodeDoesNotPairWithOneTrackingNumberOrReadNeighboringNumbers() {
        val items = SmsPickupParser.parse(
            "【顺丰速运】运单号：SF0000123456789，取件码：0123、4-2-5678，驿站：青禾店；电话：13800138000"
        )
        assertEquals(setOf("0123", "4-2-5678"), items.mapNotNull { it.pickupCode }.toSet())
        assertEquals(2, items.size)
        assertTrue(items.none { it.pickupCode != null && it.trackingNumber != null })
        assertTrue(SmsPickupParser.parse("驿站取件码：012345678901234567890").isEmpty())
        assertTrue(SmsPickupParser.parse("驿站取件码：012345****").isEmpty())
    }

    @Test fun ignorableAndMasked() {
        for (text in listOf("", "  ", "【菜鸟】您的登录验证码 577333，有效期5分钟，请勿泄露取件码。", "付款到账 523456")) {
            assertTrue(text, SmsPickupParser.parse(text).isEmpty())
        }
        val result = SmsPickupParser.parse("【京东快递】运单号：JD00002****2222，包裹待取件，取件码000739").single()
        assertEquals("000739", result.pickupCode)
        assertEquals("JD", result.confirmedCarrierCode)
        assertNull(result.trackingNumber)
    }

    @Test fun bindsOnlyThePickupCredentialAndKeepsLeadingZeros() {
        val valid = mapOf(
            "【菜鸟驿站】取件码【3-2-1847】，切勿泄露验证码" to "3-2-1847",
            "取货码是[682491]" to "682491",
            "提货码为「1-2-345」" to "1-2-345",
            "提件码：(3-2-1847)" to "3-2-1847",
            "开柜码 082 491" to "082491",
            "开箱码：０１２　３４５" to "012345",
            "自提码为 1234 56" to "123456",
            "出库码是 620391" to "620391",
            "货架码：D-10-989" to "D-10-989",
            "领取码为：903920" to "903920",
            "蜜蜂箱开箱密码：001242" to "001242",
            "丰巢 柜门密码[008282]，切勿泄露验证码" to "008282",
            "速递易取件密码 088 281" to "088281",
            "登录验证码 682491，取件码：012345" to "012345"
        )
        valid.forEach { (text, code) -> assertEquals(text, code, SmsPickupParser.parse(text).single().pickupCode) }
        assertEquals(listOf("0123", "4567"), SmsPickupParser.parse("取件码0123 4567").map { it.pickupCode })
        assertEquals("01234567", SmsPickupParser.parse("取件码【0123 4567】").single().pickupCode)
        assertEquals(listOf("0123", "45-1-8990"), SmsPickupParser.parse("取件码0123 45-1-8990").map { it.pickupCode })
        assertEquals(listOf("012345", "3-2-1847", "0987"),
            SmsPickupParser.parse("取件码：012 345、【3-2-1847】及0987，切勿泄露验证码").map { it.pickupCode })
    }

    @Test fun rejectsAmbiguousCredentialsMasksAndATruncatedPickupPrefix() {
        val prefix = "取件码：082491".padStart(SmsPickupParser.MAX_TEXT)
        for (text in listOf(
            "【丰巢】登录验证码 682491，请勿泄露取件码",
            "您的登录验证码为 682491",
            "丰巢支付验证码 682491，柜门密码：082491",
            "登录验证码 682491，取件码：682491",
            "登录取件码 682491",
            "取件码 682491 是银行验证码",
            "【菜鸟驿站】凭 682491",
            "【菜鸟驿站】[682491]",
            "柜门密码：082491",
            "取件码：【082491",
            "取件码：082X491",
            "取件码：082491\n**67",
            prefix + "234",
            prefix + "\n**67"
        )) assertTrue(text, SmsPickupParser.parse(text).isEmpty())
        assertEquals("082491", SmsPickupParser.parse(prefix).single().pickupCode)
        assertNull(SmsPickupParser.parse("驿站：082 491，出库码 082 491").single().pickupStation)
    }

    @Test fun excludesPickupCandidatesBoundToAFollowingOtpLabel() {
        assertTrue(SmsPickupParser.parse("682491 为登录验证码，取件码 682491").isEmpty())
        assertTrue(SmsPickupParser.parse("【０８２ ４９１】是支付校验码，取件码 082491").isEmpty())
        val pickup = SmsPickupParser.parse("682491 为登录验证码，取件码 012345").single()
        assertEquals("012345", pickup.pickupCode)
    }

    @Test fun stationStopsAtTheFirstFollowingFieldOrUnlabeledCode() {
        val messages = listOf(
            "驿站：东门 取件码000623 手机尾号0051",
            "驿站：东门取件码000623手机尾号0051",
            "取件点：东门 ００５１ 取件码000623",
            "取件地址：东门 000623 0051，取件码000623",
            "驿站：东门3-2-3156 手机0051，取件码000623",
            "驿站：东门 138 0013 8000，取件码000623",
            "驿站：东门（手机尾号0051），取件码000623",
            "驿站：东门营业至18点\n取件码000623"
        )
        for (message in messages) {
            val parsed = SmsPickupParser.parse(message).single()
            assertEquals(message, "东门", parsed.pickupStation)
            assertEquals(message, "000623", parsed.pickupCode)
        }
        assertNull(SmsPickupParser.parse("驿站：000623 0051 取件码000623").single().pickupStation)
        val sharedStation = SmsPickupParser.parse("驿站：东门 AB1C，取件码AB1C、DE2F")
        assertEquals(listOf("AB1C", "DE2F"), sharedStation.map { it.pickupCode })
        assertEquals(listOf("东门", "东门"), sharedStation.map { it.pickupStation })
    }
}
