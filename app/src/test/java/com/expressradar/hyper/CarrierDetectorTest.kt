package com.expressradar.hyper

import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.CarrierDetector
import com.expressradar.hyper.capture.SmsPickupParser
import org.junit.Assert.*
import org.junit.Test

class CarrierDetectorTest {
    @Test fun retainsLeadingZerosAndRequiresAnExplicitCarrierForStrongIdentity() {
        assertEquals("000001234567", CarrierDetector.labeledNumbers("订单号123456789000；运单号：０００００１２３４５６７").single())
        val unconfirmed = SmsPickupParser.parse("运单号 SF0000123456789 正在派送，取件码 001234").single()
        assertEquals("SF0000123456789", unconfirmed.trackingNumber)
        assertNull(unconfirmed.confirmedCarrierCode)
        assertEquals(Carrier.SF, CarrierDetector.carrierIn("快递公司：顺丰速运\n运单号：SF0000123456789"))
    }

    @Test fun onlyUsesWaybillsAsEvidenceForAnExplicitPickup() {
        val numbers = listOf("SF1490827361542", "JT5291847362019", "YT8829104756123", "JD0194827361904",
            "78392018472910", "000001234567", "JDVA0194827361904", "EE012345678CN")
        for (number in numbers) {
            assertTrue(SmsPickupParser.parseUserImport(number).isEmpty())
            val fields = SmsPickupParser.parseUserImport("运单号 $number，取件码 001234").single()
            assertEquals(number, fields.trackingNumber)
            assertNull(fields.confirmedCarrierCode)
            assertEquals("001234", fields.pickupCode)
            assertTrue(SmsPickupParser.parse(number).isEmpty())
        }
    }

    @Test fun explicitImportRejectsNonWaybillsAndAutomaticImportRejectsUnaffiliatedDigits() {
        for (text in listOf(
            "13812345678", "中通快递 13812345678", "运单号：13812345678", "订单号：78392018472910",
            "交易号：JT5291847362019", "支付流水：78392018472910", "20261201123045", "1764561600",
            "1764561600000", "极兔速递 JT52918473\n****62019",
            "JT52918473••62019", "SF1490827361542".padStart(4096) + "3"
        )) assertTrue(text, SmsPickupParser.parseUserImport(text).isEmpty())
        for (text in listOf("682491", "78392018472910", "12345678901", "A012345678901")) {
            assertTrue(text, SmsPickupParser.parseAutomaticImport(text).isEmpty())
        }
        assertTrue(SmsPickupParser.parseAutomaticImport("SF1490827361542").isEmpty())
    }

    @Test fun oneXIsPartOfACompleteWaybillAcrossSources() {
        for (number in listOf("EX012345678CN", "SF1490X27361542", "JDX0194827361904")) {
            val field = "运单号：$number"
            assertEquals(number, CarrierDetector.normalizeNumber(number.lowercase()))
            assertEquals(number, SmsPickupParser.parse("【快递】$field，取件码 001234").single().trackingNumber)
            assertEquals(number, SmsPickupParser.parseUserImport("$field，取件码 001234").single().trackingNumber)
            val masked = field.replace("X", "ｘＸ")
            assertTrue(CarrierDetector.labeledNumbers(masked).isEmpty())
            assertTrue(SmsPickupParser.parseUserImport(masked).isEmpty())
        }
    }

    @Test fun rejectsOrderNumbersAndMasks() {
        assertEquals(emptyList<String>(), CarrierDetector.labeledNumbers("平台订单号：000001234567，商品单号: 2834781928372"))
        for (mask in listOf("SF0000123***89", "SF0000123××89", "SF0000123-89", "0000123")) {
            assertNull(mask, CarrierDetector.normalizeNumber(mask))
        }
    }

    @Test fun rejectsTheEntireMaskedFieldIncludingItsVisiblePrefix() {
        for ((brand, masked) in listOf(
            "顺丰" to "SF00001234…6789",
            "顺丰" to "SF00001234...6789",
            "顺丰" to "SF00001234 ... 6789",
            "顺丰" to "SF00001234\n****6789",
            "顺丰" to "SF00001234 \n …6789",
            "顺丰" to "SF00001234\r\n  *** 6789",
            "圆通" to "YT1234****5678",
            "顺丰" to "SF00001234xＸ6789",
            "顺丰" to "SF00001234Ｘｘ6789"
        )) {
            val message = "【$brand】运单号：$masked，正在派送"
            assertTrue(message, CarrierDetector.labeledNumbers(message).isEmpty())
            assertTrue(message, SmsPickupParser.parse(message).isEmpty())
            val withPickup = SmsPickupParser.parse("$message，驿站：东门，取件码000623").single()
            assertNotNull(withPickup.confirmedCarrierCode)
            assertNull(message, withPickup.trackingNumber)
        }
        assertEquals(listOf("SF00001234"), CarrierDetector.labeledNumbers("运单号：SF00001234."))
    }

    @Test fun rejectsTrailingMaskRunsWithoutVisibleDigits() {
        val message = "【顺丰】正在派送，运单号：SF1234567890"
        for (suffix in listOf("\n****", "\n***", "\nxxxx", "\nＸx", "\n?\n6789", "\n•6789", " ****", "\r\n\t**", "\n" + "*".repeat(4000))) {
            val text = message + suffix
            assertTrue(suffix.take(12), CarrierDetector.labeledNumbers(text).isEmpty())
            assertTrue(suffix.take(12), SmsPickupParser.parse(text).isEmpty())
            assertTrue(suffix.take(12), SmsPickupParser.parseUserImport(text).isEmpty())
            assertTrue(suffix.take(12), SmsPickupParser.parseAutomaticImport(text).isEmpty())
        }
        assertEquals("SF1234567890", CarrierDetector.labeledNumbers("$message\n* 派送备注").single())
    }

    @Test fun requiresAVisibleBoundaryAtATruncatedTextEdge() {
        val message = "【顺丰】正在派送，运单号：SF00001234"
        fun padToLimit(suffix: String) = " ".repeat(SmsPickupParser.MAX_TEXT - message.length - suffix.length) + message + suffix

        assertEquals("SF00001234", CarrierDetector.labeledNumbers(padToLimit("")).single())
        for (nearEdge in listOf("", "  ", " \n ", ".")) {
            val cut = padToLimit(nearEdge)
            assertTrue(SmsPickupParser.parse(cut + "…6789").isEmpty())
            assertTrue(SmsPickupParser.parse(cut, wasTruncated = true).isEmpty())
            assertTrue(SmsPickupParser.parseUserImport(cut + "…").isEmpty())
        }
        val complete = padToLimit("，") + "其他说明"
        assertEquals("SF00001234", CarrierDetector.labeledNumbers(complete.take(SmsPickupParser.MAX_TEXT), wasTruncated = true).single())
    }

    @Test fun rejectsAVisiblePrefixBeforeMixedSeparatorsAtATruncatedTextEdge() {
        val number = "运单号：SF00001234"
        val separators = " \r\n\t\u2003.xX*＊×•_·…⋯—－?？-"
        for (end in 1..separators.length) {
            val prefix = separators.take(end)
            assertTrue(prefix, CarrierDetector.labeledNumbers(number + prefix, wasTruncated = true).isEmpty())
        }
        val longSuffix = "\n" + "*.".repeat(2000)
        assertTrue(CarrierDetector.labeledNumbers(number + longSuffix, wasTruncated = true).isEmpty())
        assertEquals(listOf("SF00001234"), CarrierDetector.labeledNumbers("$number，$longSuffix", wasTruncated = true))
    }
}
