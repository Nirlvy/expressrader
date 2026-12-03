package com.expressradar.hyper

import com.expressradar.hyper.capture.CustomPickupRule
import com.expressradar.hyper.capture.CustomPickupRuleCodec
import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.capture.StationSanitizer
import com.expressradar.hyper.ui.PickupDiagnosticSession
import java.util.UUID
import kotlin.system.measureTimeMillis
import org.junit.Assert.*
import org.junit.Test

class CustomPickupRuleTest {
    private val rule = CustomPickupRule(name = "模板一", keyword = "包裹提醒", codePrefix = "凭证：",
        codeSuffix = "核对", stationPrefix = "位置：", stationSuffix = "结束")
    private val message = "【包裹提醒】凭证：03-2-1847核对，位置：东门示例驿站结束"

    @Test fun matchesLiteralTemplatesAndRequiresCleanStationEvidence() {
        val parsed = SmsPickupParser.parse(message, customRules = listOf(rule)).single()
        assertEquals("03-2-1847", parsed.pickupCode)
        assertEquals("082491", SmsPickupParser.parse(message.replace("03-2-1847", "０８２　４９１"),
            customRules = listOf(rule)).single().pickupCode)
        assertEquals("东门示例驿站", parsed.pickupStation)
        assertEquals("东门示例驿站", StationSanitizer.forMapQuery(parsed.pickupStation, parsed.pickupCode))
        assertEquals(parsed, SmsPickupParser.parseUserImport(message, listOf(rule)).single())
        val dirty = message.replace("东门示例驿站", "东门示例驿站 03-2-1847")
        assertEquals("东门示例驿站", SmsPickupParser.parse(dirty, customRules = listOf(rule)).single().pickupStation)
        val unrelated = message.replace("东门示例驿站", "张三")
        assertNull(SmsPickupParser.parse(unrelated, customRules = listOf(rule)).single().pickupStation)
        assertTrue(SmsPickupParser.parse(message, customRules = listOf(rule.copy(enabled = false))).isEmpty())
        val literal = rule.copy(keyword = "(a+)+", codePrefix = "[码].")
        assertEquals("000287", SmsPickupParser.parse("(a+)+ [码]. 000287核对", customRules = listOf(literal)).single().pickupCode)
        assertTrue(SmsPickupParser.parse("aaaa 码x 000287核对", customRules = listOf(literal)).isEmpty())
    }

    @Test fun checksFullBodyOtpAndRejectsMasksReferencesAndTemplateCuts() {
        val otpTail = "无关内容".repeat(270)
        for (suffix in listOf("验证码：03-2-1847", "03-2-1847 为登录验证码")) {
            assertTrue(SmsPickupParser.parse("$message。$otpTail。$suffix", customRules = listOf(rule)).isEmpty())
        }
        for (value in listOf("03-2-1847*", "03-2-1847••", "03-2-1847\u200B", "400-800-1234", "2026-12-01", "138-1234-5678")) {
            assertTrue(value, SmsPickupParser.parse(message.replace("03-2-1847", value), customRules = listOf(rule)).isEmpty())
        }
        val noSuffix = rule.copy(codeSuffix = "")
        val prefix = "【包裹提醒】凭证：082491".padStart(1024)
        assertTrue(SmsPickupParser.parse(prefix + "8", customRules = listOf(noSuffix)).isEmpty())
        assertTrue(SmsPickupParser.parse(message, wasTruncated = true, customRules = listOf(rule)).isEmpty())
        val standalone = SmsPickupParser.parse("$message。$otpTail。验证码 07-2-1847", customRules = listOf(rule))
        assertEquals("03-2-1847", standalone.single().pickupCode)
    }

    @Test fun splitsMultipleTemplateCodesWithoutAssociatingTwoWaybills() {
        val parsed = SmsPickupParser.parse(
            "$message，凭证：04-3-9812核对，运单号 SF0000123456789，运单号 JD0000123456789",
            customRules = listOf(rule)
        )
        assertEquals(setOf("03-2-1847", "04-3-9812"), parsed.mapNotNull { it.pickupCode }.toSet())
        assertEquals(4, parsed.size)
        assertTrue(parsed.none { it.pickupCode != null && it.trackingNumber != null })
    }

    @Test fun validatesRuleLimitsAndSerializedUtf8Bytes() {
        val twenty = List(20) { CustomPickupRule(name = "示例$it", keyword = "提醒", codePrefix = "码：") }
        assertEquals(twenty, CustomPickupRuleCodec.decode(CustomPickupRuleCodec.encode(twenty)))
        assertThrows(IllegalArgumentException::class.java) {
            CustomPickupRuleCodec.encode(twenty + rule)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CustomPickupRuleCodec.encode(listOf(twenty[0], twenty[0].copy(id = twenty[0].id.uppercase())))
        }
        listOf(rule.copy(id = "1-2-3-4-5"), rule.copy(name = "站".repeat(33)), rule.copy(keyword = "　"),
            rule.copy(codePrefix = ""), rule.copy(codePrefix = "取\n件"), rule.copy(codeSuffix = "呀".repeat(21)),
            rule.copy(stationPrefix = "", stationSuffix = "结束"), rule.copy(keyword = "㍿".repeat(40)))
            .forEach { assertFalse(it.valid()) }
        val serialized = CustomPickupRuleCodec.encode(listOf(rule))
        val padded = serialized + " ".repeat(CustomPickupRuleCodec.MAX_BYTES - serialized.encodeToByteArray().size)
        assertEquals(listOf(rule), CustomPickupRuleCodec.decode(padded))
        assertEquals(listOf(rule), CustomPickupRuleCodec.decode(padded.dropLast(1)))
        assertTrue(CustomPickupRuleCodec.decode(padded + " ").isEmpty())
        assertTrue(CustomPickupRuleCodec.decode(serialized.replace("\"schemaVersion\":1", "\"schemaVersion\":2")).isEmpty())
        assertTrue(CustomPickupRuleCodec.decode("{broken").isEmpty())
        assertTrue(CustomPickupRuleCodec.decode(null).isEmpty())
    }

    @Test fun runsTwentyLiteralRulesOverTwoThousandMessages() {
        val rules = List(19) {
            rule.copy(id = UUID.randomUUID().toString(), name = "模板$it", codePrefix = "凭证".repeat(6) + it)
        } + rule
        val fixture = ("凭证".repeat(100) + " ").repeat(3) + "。$message"
        repeat(100) { SmsPickupParser.parse(fixture, customRules = rules) }
        val elapsed = measureTimeMillis {
            repeat(2000) { assertEquals("03-2-1847", SmsPickupParser.parse(fixture, customRules = rules).single().pickupCode) }
        }
        println("20 rules x 2000 messages: " + elapsed + " ms")
        assertTrue("Template scan took " + elapsed + " ms", elapsed < 8000)
    }

    @Test fun diagnosticMasksCredentialsAndStationAndClearsAllTransientState() {
        val session = PickupDiagnosticSession()
        val station = "南门菜鸟驿站"
        session.edit(message.replace("东门示例驿站", station) + "，运单号 SF0000123456789")
        session.test(listOf(rule))
        val result = requireNotNull(session.result)
        assertEquals(listOf("模板一"), result.customRuleNames)
        assertEquals(listOf("03-2-****"), result.entries().mapNotNull { it.pickupCode })
        assertEquals(listOf("****"), result.entries().mapNotNull { it.trackingNumber })
        assertEquals(listOf("***"), result.entries().mapNotNull { it.station })
        assertFalse(result.entries().toString().contains("1847"))
        assertFalse(session.reveal)
        session.toggleReveal()
        assertEquals(listOf("03-2-1847"), result.entries(session.reveal).mapNotNull { it.pickupCode })
        assertEquals(listOf("SF0000123456789"), result.entries(session.reveal).mapNotNull { it.trackingNumber })
        assertEquals(listOf(station), result.entries(session.reveal).mapNotNull { it.station })
        session.clear()
        assertEquals("", session.input)
        assertNull(session.result)
        assertFalse(session.reveal)
        assertNotNull(SmsPickupParser.diagnose("登录验证码 708406").reason)
    }
}
