package com.expressradar.hyper.capture

import java.text.Normalizer

object StationSanitizer {
    private const val SEPARATOR = """[\p{Z}\s·・._\p{Pd}]"""
    private val separator = Regex(SEPARATOR)
    private val formatControls = Regex("""\p{Cf}""")
    private val field = Regex("^(?:驿站名称|取件地址|驿站|取件点|地址|代收点)\\s*:\\s*")
    private val stationEvidence = Regex(
        """驿站|快递柜|智能柜|丰巢|菜鸟|兔喜|代收点|快递超市|快递点|小站|店内|门店|收发室|物业|门卫|自提点|自提柜|""" +
            """东门|西门|南门|北门|正门|大门|后门|侧门|\d+号门|\d+号楼|\d+栋|\d+单元|\d+号柜|格口|""" +
            """小区|(?:路|街|巷|道)[ \t]*\d+号"""
    )
    private const val LEGACY_BOUNDARY =
        """柜门密码|密码|取件码|取货码|提货码|开柜码|开箱码|领取码|自提码|核销码|收件人|货架|柜号|格口|凭|手机|尾号|电话|联系|运单|单号|营业|请|如|https?://|www\.|[\p{Cntrl}.,，。；;:：!！?？、【】<>"|&/\\*]"""
    private val legacyBoundary = Regex(LEGACY_BOUNDARY, RegexOption.IGNORE_CASE)
    private val boundary = Regex("提件码|出库码|货架码|$LEGACY_BOUNDARY", RegexOption.IGNORE_CASE)
    private const val MIXED_CODE = """(?<![A-Z0-9])(?=[A-Z0-9]*[A-Z])(?=[A-Z0-9]*[0-9])[A-Z0-9]{4,8}(?![A-Z0-9])"""
    private const val HYPHENATED_CODE = """(?=[A-Z0-9-]*[0-9])[A-Z0-9]{1,8}(?:-[A-Z0-9]{1,8}){1,3}(?![A-Z0-9-])"""
    private const val SPLIT_CODE = """(?<![A-Z0-9])(?=(?:[A-Z0-9]$SEPARATOR+){0,7}[A-Z])(?=(?:[A-Z0-9]$SEPARATOR+){0,7}[0-9])(?:[A-Z0-9]$SEPARATOR+){3,7}[A-Z0-9](?![A-Z0-9])"""
    private const val SPLIT_DIGITS = """(?:[0-9](?:$SEPARATOR|[*X])*){3}[0-9]"""
    private val credentialLike = Regex(
        "$MIXED_CODE|$HYPHENATED_CODE|$SPLIT_CODE|$SPLIT_DIGITS|$TRUNCATED_TEXT_BOUNDARY",
        RegexOption.IGNORE_CASE
    )

    fun clean(raw: String?, vararg privateTokens: String?): String? =
        cleanSegments(raw, privateTokens, forMap = false)

    fun forMapQuery(raw: String?, vararg privateTokens: String?): String? =
        cleanSegments(raw, privateTokens, forMap = true)?.takeIf(::hasStationEvidence)

    private fun cleanSegments(raw: String?, privateTokens: Array<out String?>, forMap: Boolean): String? {
        val segments = raw?.replace(formatControls, "")?.split('｜', '|') ?: return null
        return segments.mapNotNull { segment ->
            val cleaned = sanitize(segment, privateTokens, forMap)
            if (forMap && cleaned == null && segment.isNotBlank()) return null
            cleaned
        }.joinToString("｜").takeIf { it.isNotEmpty() && it.length <= 120 }
    }

    internal fun hasStationEvidence(value: String): Boolean = stationEvidence.containsMatchIn(value)

    internal fun cleanLegacy(raw: String?, vararg privateTokens: String?): String? =
        sanitize(raw, privateTokens, forMap = false, fields = legacyBoundary)

    internal fun cleanPrevious(raw: String?, vararg privateTokens: String?): String? =
        sanitize(raw?.replace(formatControls, ""), privateTokens, forMap = false)

    private fun sanitize(
        raw: String?, privateTokens: Array<out String?>, forMap: Boolean, fields: Regex = boundary
    ): String? {
        val candidate = raw?.let { Normalizer.normalize(it, Normalizer.Form.NFKC) }
            ?.trim()?.replaceFirst(field, "") ?: return null
        var end = fields.find(candidate)?.range?.first ?: candidate.length
        for (value in privateTokens) {
            val token = value?.let { Normalizer.normalize(it, Normalizer.Form.NFKC).replace(separator, "") } ?: continue
            if (token.isEmpty()) continue
            val pattern = token.map { Regex.escape(it.toString()) }.joinToString("$SEPARATOR*")
            val index = Regex(pattern, RegexOption.IGNORE_CASE).find(candidate)?.range?.first ?: continue
            end = minOf(end, index)
        }
        val suspicious = credentialLike.find(candidate)
        if (suspicious != null && suspicious.range.first < end) {
            if (forMap || suspicious.value == TRUNCATED_TEXT_BOUNDARY.toString()) return null
            end = suspicious.range.first
        }
        return candidate.substring(0, end).trimEnd { separator.matches(it.toString()) || it in "([{（" }.takeIf {
            it.length <= 60 && it.any(Char::isLetter)
        }
    }
}
