package com.expressradar.hyper.capture

import java.text.Normalizer

enum class Carrier(val label: String, val aliases: List<String>, val officialUrl: String) {
    SF("顺丰", listOf("顺丰速运", "顺丰快递", "顺丰", "SF"), "https://www.sf-express.com/chn/sc/waybill"),
    JD("京东", listOf("京东物流", "京东快递", "京东", "JD"), "https://www.jdl.com/orderSearch/"),
    ZTO("中通", listOf("中通快递", "中通速递", "中通", "ZTO"), "https://www.zto.com/check"),
    YTO("圆通", listOf("圆通速递", "圆通快递", "圆通", "YTO"), "https://www.yto.net.cn/ytoExpress/waybill/search/"),
    YUNDA("韵达", listOf("韵达快递", "韵达速递", "韵达", "YUNDA"), "https://web.yundaex.com/infoInquiry?cid=0&nav_id=262"),
    JT("极兔", listOf("极兔速递", "极兔快递", "极兔", "J&T", "JT"), "https://www.jtexpress.com.cn/track"),
    EMS("邮政", listOf("中国邮政快递", "邮政快递包裹", "中国邮政", "邮政速递", "邮政", "EMS"), "https://www.ems.com.cn/queryLogistics?current=0"),
    CAINIAO("菜鸟速递", listOf("菜鸟速递", "丹鸟", "CAINIAO"), "https://express.cainiao.com/query-mail.html"),
    STO("申通", listOf("申通快递", "申通速递", "申通", "STO"), "https://wap.sto.cn/Track/Index");

    companion object {
        fun fromCode(value: String?) = entries.firstOrNull { it.name == value }
    }
}

object CarrierDetector {
    internal const val NUMBER_LABEL = "(?:快递单号|物流单号|运单号|运单编号|快递单|运单|(?<![\\p{IsHan}A-Za-z0-9])单号)"
    private const val MASK_SYMBOLS = "*×•_·…⋯—?-"
    private const val MASK = """(?:[$MASK_SYMBOLS]|\.{2,}|[xX]{2,})"""
    private val numberField = Regex(
        "$NUMBER_LABEL[：: \\t]*((?:[A-Z0-9]|[ \\t]*$MASK[ \\t]*)++)",
        RegexOption.IGNORE_CASE
    )
    private val masked = Regex(MASK)
    private val valid = Regex("[A-Z0-9]{8,32}")
    private val followingMask = Regex("""\s*+(?:[xX]\s*[xX]|[xX][A-Za-z0-9]|[$MASK_SYMBOLS]{2,}|\.{2,}|[…⋯?]|(?:$MASK\s*+)++[A-Za-z0-9]|[$MASK_SYMBOLS](?=\h*(?:\R|$)))""")
    private val cutBoundary = Regex("""[\p{Z}\s.xX$MASK_SYMBOLS]*$TRUNCATED_TEXT_BOUNDARY""")
    // Reproduce the pre-V8 SMS fingerprints for records without a message-level fingerprint.
    private const val LEGACY_MASK_SYMBOLS = "xX*＊×•_·…⋯—－?？-"
    private const val LEGACY_MASK = """(?:[$LEGACY_MASK_SYMBOLS]|\.\.+)"""
    private val legacyNumberField = Regex(
        "$NUMBER_LABEL[：: \\t]*((?:[A-Z0-9]|[ \\t]*$LEGACY_MASK[ \\t]*)++)", RegexOption.IGNORE_CASE
    )
    private val legacyFollowingMask =
        Regex("""\h*+(?:\R\h*+)?(?:[$LEGACY_MASK_SYMBOLS]{2}|(?:$LEGACY_MASK\h*+)++[0-9]|…|⋯|\.\.+)""")
    private val phone = Regex("1[3-9]\\d{9}")
    private val importNumber = Regex("[A-Z0-9]{10,24}", RegexOption.IGNORE_CASE)
    private val carrierNames = Carrier.entries.flatMap { it.aliases }
        .sortedByDescending(String::length).joinToString("|", transform = Regex::escape)
    private val namedNumber = Regex(
        "^($carrierNames)(?:[：: \\t]+(?:$NUMBER_LABEL[：: \\t]*)?|(?<=[\\p{IsHan}]))([A-Z0-9]{8,32})$",
        RegexOption.IGNORE_CASE
    )
    private val labeledImportNumber = Regex("^$NUMBER_LABEL[：: \\t]*([A-Z0-9]{8,32})$", RegexOption.IGNORE_CASE)
    private val postalNumber = Regex("[A-Z]{2}\\d{9}CN")
    private val calendarTimestamp = Regex("(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?:[01]\\d|2[0-3])[0-5]\\d(?:[0-5]\\d)?")

    internal fun hasUnclearNumberEnd(input: String, end: Int): Boolean =
        followingMask.matchesAt(input, end) || cutBoundary.matchesAt(input, end)

    internal fun startsWithNumberToken(line: String): Boolean = line.firstOrNull()?.let {
        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in MASK_SYMBOLS || it == '.'
    } == true

    internal fun isImportWaybill(number: String): Boolean {
        if (phone.matches(number) || calendarTimestamp.matches(number)) return false
        val numeric = number.toLongOrNull() ?: return true
        return when (number.length) {
            10 -> numeric !in 946_684_800L..4_102_444_800L
            13 -> numeric !in 946_684_800_000L..4_102_444_800_000L
            else -> true
        }
    }

    internal fun carrierAndNumber(text: String): Pair<Carrier, String>? {
        val match = namedNumber.matchEntire(Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)) ?: return null
        val carrier = explicitCarrier(match.groupValues[1]) ?: return null
        val number = normalizeNumber(match.groupValues[2])?.takeIf(::isImportWaybill) ?: return null
        return carrier to number
    }

    fun detectBareOrPrefixedNumber(raw: String): CaptureFields? {
        if (raw.length > SmsPickupParser.MAX_TEXT) return null
        val text = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        carrierAndNumber(text)?.let { (carrier, number) ->
            return CaptureFields(trackingNumber = number, confirmedCarrierCode = carrier.name)
        }
        val candidate = labeledImportNumber.matchEntire(text)?.groupValues?.get(1)
            ?: text.takeIf(importNumber::matches) ?: return null
        val number = normalizeNumber(candidate)?.takeIf(::isImportWaybill) ?: return null
        return CaptureFields(trackingNumber = number)
    }

    fun normalizeNumber(raw: String?): String? {
        val normalized = raw?.let { Normalizer.normalize(it, Normalizer.Form.NFKC) }
            ?.filterNot(Char::isWhitespace)?.uppercase() ?: return null
        return normalized.takeIf { !masked.containsMatchIn(it) && valid.matches(it) && it.count(Char::isDigit) >= 6 }
    }

    fun labeledNumbers(text: String, wasTruncated: Boolean = false): List<String> =
        labeledNumbers(text, wasTruncated, historical = false)

    internal fun historicalSmsNumbers(text: String, wasTruncated: Boolean): List<String> =
        labeledNumbers(text, wasTruncated, historical = true)

    private fun labeledNumbers(text: String, wasTruncated: Boolean, historical: Boolean): List<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val input = if (wasTruncated) normalized + TRUNCATED_TEXT_BOUNDARY else normalized
        val field = if (historical) legacyNumberField else numberField
        val suffix = if (historical) legacyFollowingMask else followingMask
        return field.findAll(input).mapNotNull { match ->
            val end = match.range.last + 1
            if (suffix.matchesAt(input, end) || cutBoundary.matchesAt(input, end)) null
            else normalizeNumber(match.groupValues[1])?.takeUnless { historical && 'X' in it }
        }.distinct().toList()
    }

    fun explicitCarrier(value: String): Carrier? {
        val trimmed = value.trim().trim('【', '】', '[', ']', ' ')
        return Carrier.entries.singleOrNull { carrier -> carrier.aliases.any { it.equals(trimmed, true) } }
    }

    fun carrierIn(text: String): Carrier? {
        val exactField = Regex("(?:快递公司|物流公司|承运商|快递)[：: \\t]*([^\\n，,。；;]{1,20})")
            .findAll(text).mapNotNull { explicitCarrier(it.groupValues[1]) }.distinct().toList()
        if (exactField.isNotEmpty()) return exactField.singleOrNull()
        val brands = Regex("[【\\[]([^】\\]]{1,15})[】\\]]").findAll(text)
            .mapNotNull { explicitCarrier(it.groupValues[1]) }.distinct().toList()
        return brands.singleOrNull()
    }

    fun suggestedCarrier(number: String?): Carrier? {
        val normalized = normalizeNumber(number) ?: return null
        return when {
            normalized.startsWith("SF") -> Carrier.SF
            normalized.startsWith("JD") -> Carrier.JD
            normalized.startsWith("JT") -> Carrier.JT
            normalized.startsWith("YT") -> Carrier.YTO
            postalNumber.matches(normalized) -> Carrier.EMS
            normalized.startsWith("CAINIAO") -> Carrier.CAINIAO
            normalized.all { it in '0'..'9' } -> when {
                normalized.length == 14 && normalized.take(2) in setOf("73", "75", "76", "78") -> Carrier.ZTO
                normalized.length in 13..15 && normalized.take(2) in setOf("43", "46", "31", "38") -> Carrier.YUNDA
                normalized.length == 15 && normalized.startsWith("77") -> Carrier.STO
                normalized.length == 13 && normalized.take(2) in setOf("97", "98", "11", "12") -> Carrier.EMS
                normalized.length in 12..24 && normalized.startsWith("61") -> Carrier.CAINIAO
                else -> null
            }
            else -> null
        }
    }
}
