package com.expressradar.hyper.tracking

import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.CarrierDetector
import com.expressradar.hyper.capture.TRUNCATED_TEXT_BOUNDARY
import com.expressradar.hyper.capture.logisticsStatus
import com.expressradar.hyper.data.local.LogisticsStatus
import java.text.Normalizer
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class ParsedWebNode(
    val eventAt: Long, val timeText: String, val status: LogisticsStatus, val description: String, val city: String?
)

internal data class ParsedWebParcel(
    val number: String, val carrier: Carrier?, val nodes: List<ParsedWebNode>
)

object WebTrackingPageParser {
    const val MAX_PAGE_TEXT = 24_000
    private val lineBreak = Regex("\\R")
    private val challenge = Regex(
        "^验证码(?:[：: ]|$)|安全验证|安全校验|访问验证|人机验证|风险验证|风控验证|滑块验证|滑动.*验证|拖动.*滑块|(?:输入|填写|获取).{0,12}验证码|" +
            "请(?:先)?完成验证|访问异常|访问受限|输入.{0,24}手机(?:号|号码).{0,12}(?:验证|后四位|后4位)|" +
            "verify you are human|captcha required",
        RegexOption.IGNORE_CASE
    )
    private val resultMarker = Regex(
        "^(?:物流详情|物流信息|物流轨迹|物流跟踪|物流动态|物流进度|查询结果|查件结果|快递查询结果|运单详情|运单追踪|路由信息|快件动态|派件信息)(?:[：:].*)?$|" +
            "^(?:切换公司[>＞]?|分享单号|一键回寄|新增备注)$"
    )
    private val sectionEnd = Regex(
        "^(?:广告|推广|赞助|搜索摘要|相关搜索|大家还在搜|更多搜索结果|为你推荐|猜你喜欢)(?:[：: ·].*)?$|" +
            "^(?:App实时查看包裹|此快递单有疑问|部分快递公司暂未|全网比价寄件|百度为您找到).*",
        RegexOption.IGNORE_CASE
    )
    private val unrelated = Regex("广告|推广|赞助|搜索摘要|点击下载|立即打开|订单号|订单编号|暂无物流|单号有误|预计到达|预计送达")
    private val failedResult = Regex("暂无(?:物流|轨迹|运单)|没有(?:物流信息|查询结果)|未查到|未查询到|查无|单号(?:有误|错误|不存在)|网络连接失败|网络异常|查询次数已用完")
    private val label = Regex("^(?:快递单号|物流单号|运单号|运单编号|单号|(?:快递单|运单)(?=[:： \\t]))[：: \\t]*(.*)$")
    private val copySuffix = Regex("[ \\t]*(?:复制单号|复制)$")
    private val standalone = Regex("[A-Za-z0-9]{8,32}")
    private val labeledCarrier = Regex("^(?:快递公司|物流公司|承运商)[：: \\t]+(.+)$")
    private val loginWall = Regex("请(?:先|重新)?登录|登录后.{0,12}(?:查看|查询)|登录已过期|登录失效|登录状态失效|会话已过期|login required|not logged in", RegexOption.IGNORE_CASE)
    private val listTitle = Regex("^(?:订单列表|物流列表|包裹列表|全部订单|全部包裹|我的订单|我的包裹)$")
    private const val DATE = """(?:(20\d{2})[-/.年])?(\d{1,2})[-/.月](\d{1,2})日?"""
    private const val TIME = """(\d{1,2}):(\d{2})(?::(\d{2}))?(?![\d:])"""
    private val timestamp = Regex("^([^\\d]{0,12}?)$DATE[ T\\t]+$TIME\\s*(.*)$")
    private val dateOnly = Regex("^[^\\d]{0,12}$DATE$")
    private val startsWithTime = Regex("^$TIME")
    private val china = ZoneId.of("Asia/Shanghai")
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val privateDetail = Regex("(?:联系电话|联系号码|联系方式|电话|手机|收件地址|寄件地址|详细地址|取件码|开柜码)[：:]?")

    private data class Identity(val row: Int, val number: String, val labeled: Boolean)

    fun parse(pageText: String, expectedTrackingNumber: String, now: Long = System.currentTimeMillis()): List<ParsedWebNode> {
        val expected = validNumber(expectedTrackingNumber) ?: return emptyList()
        val lines = resultLines(pageText) ?: return emptyList()
        val identities = identities(lines) ?: return emptyList()
        if (identities.any { it.number != expected }) return emptyList()
        return readTimeline(lines, identities, now)
    }

    internal fun extractParcelForImport(pageText: String, now: Long = System.currentTimeMillis()): ParsedWebParcel? {
        val lines = resultLines(pageText) ?: return null
        if (lines.any(listTitle::matches)) return null
        val identities = identities(lines) ?: return null
        val number = identities.map { it.number }.distinct().singleOrNull() ?: return null
        if (identities.none { it.labeled }) return null
        val nodes = readTimeline(lines, identities, now)
        if (nodes.isEmpty()) return null
        val carrier = lines.mapNotNull { line ->
            CarrierDetector.explicitCarrier(labeledCarrier.matchEntire(line)?.groupValues?.get(1) ?: line)
                ?: CarrierDetector.carrierAndNumber(line.replace(copySuffix, ""))?.first
        }.distinct().singleOrNull()
        return ParsedWebParcel(number, carrier, nodes)
    }

    private fun resultLines(pageText: String): List<String>? {
        if (pageText.length > MAX_PAGE_TEXT || TRUNCATED_TEXT_BOUNDARY in pageText) return null
        val normalized = Normalizer.normalize(pageText, Normalizer.Form.NFKC)
        if (normalized.length > MAX_PAGE_TEXT) return null
        return lineBreak.split(normalized).map(String::trim).filter(String::isNotEmpty).takeUnless { lines ->
            lines.any { challenge.containsMatchIn(it) || failedResult.containsMatchIn(it) || loginWall.containsMatchIn(it) }
        }
    }

    private fun identities(lines: List<String>): List<Identity>? {
        val matches = mutableListOf<Identity>()
        for ((index, line) in lines.withIndex()) {
            val tokenStart = CarrierDetector.startsWithNumberToken(line)
            val marked = label.matchEntire(line)
            val sameLine = marked?.groupValues?.get(1).orEmpty()
            val row = if (marked != null && sameLine.isBlank()) index + 1 else index
            val candidate = when {
                marked != null -> sameLine.ifBlank { lines.getOrNull(row) ?: return null }
                tokenStart && copySuffix.containsMatchIn(line) -> line
                CarrierDetector.carrierAndNumber(line.replace(copySuffix, "")) != null -> line
                tokenStart && lines.getOrNull(index + 1) in setOf("复制", "复制单号") -> line
                CarrierDetector.explicitCarrier(lines.getOrNull(index - 1).orEmpty()) != null &&
                    standalone.matches(line) -> line
                else -> continue
            }.replace(copySuffix, "").trim()
            val named = CarrierDetector.carrierAndNumber(candidate)
            val token = named?.second ?: candidate.takeIf(standalone::matches) ?: return null
            val number = validNumber(token) ?: return null
            val continuation = candidate + "\n" + lines.subList(row + 1, minOf(row + 4, lines.size)).joinToString("\n")
            if (CarrierDetector.hasUnclearNumberEnd(continuation, candidate.length)) return null
            matches.add(Identity(row, number, marked != null))
        }
        return matches.distinctBy { it.row to it.number }
    }

    private fun readTimeline(lines: List<String>, identities: List<Identity>, now: Long): List<ParsedWebNode> {
        for ((index, identity) in identities.withIndex()) {
            val start = identity.row
            val end = identities.getOrNull(index + 1)?.row ?: lines.size
            val header = lines.subList((start - 12).coerceAtLeast(0), start)
                .takeLastWhile { !sectionEnd.matches(it) }
            val body = lines.subList(start + 1, end).takeWhile { !sectionEnd.matches(it) }
            if (header.none(resultMarker::matches) && body.take(12).none(resultMarker::matches)) continue
            val nodes = parseRows(body, now)
            if (nodes.isNotEmpty()) return nodes
        }
        return emptyList()
    }

    private fun parseRows(body: List<String>, now: Long): List<ParsedWebNode> {
        val rows = buildList {
            var index = 0
            while (index < body.size) {
                val line = body[index++]
                val next = body.getOrNull(index)
                if (dateOnly.matches(line) && next != null && startsWithTime.containsMatchIn(next)) {
                    add("$line $next")
                    index++
                } else {
                    add(line)
                }
            }
        }
        val stamps = rows.mapIndexedNotNull { index, line -> timestamp.matchEntire(line)?.let { index to it } }
        return stamps.mapIndexedNotNull { index, (row, stamp) ->
            val end = stamps.getOrNull(index + 1)?.first ?: rows.size
            val prefix = stamp.groupValues[1].trim(' ', '[', ']', '【', '】', ':')
            if (prefix.isNotEmpty() && webStatus(prefix) == LogisticsStatus.UNKNOWN) return@mapIndexedNotNull null
            val inline = stamp.groupValues[8]
            val details = listOf(prefix, inline) + rows.subList(row + 1, minOf(end, row + 4))
            if (details.any(unrelated::containsMatchIn)) return@mapIndexedNotNull null
            val clean = details.map { privateDetail.split(it, limit = 2).first() }
            val status = clean.firstNotNullOfOrNull {
                webStatus(it).takeUnless { status -> status == LogisticsStatus.UNKNOWN }
            } ?: return@mapIndexedNotNull null
            val time = parseTime(stamp, now) ?: return@mapIndexedNotNull null
            val eventAt = time.atZone(china).toInstant().toEpochMilli()
            if (eventAt > now + 86_400_000L) return@mapIndexedNotNull null
            val description = when {
                status != LogisticsStatus.IN_TRANSIT -> status.label
                clean.any { "离开" in it || "发往" in it } -> "已从物流节点发出"
                clean.any { "到达" in it } -> "已到达物流节点"
                else -> status.label
            }
            val city = clean.firstNotNullOfOrNull { ChinaCityLocator.locate(it)?.name }
            ParsedWebNode(eventAt, time.format(timeFormat), status, description, city)
        }.distinctBy { it.eventAt to it.status }.sortedBy { it.eventAt }
    }

    private fun validNumber(raw: String): String? =
        CarrierDetector.normalizeNumber(raw)?.takeIf(CarrierDetector::isImportWaybill)

    private fun webStatus(text: String): LogisticsStatus {
        val status = logisticsStatus(text)
        if (status != LogisticsStatus.UNKNOWN) return status
        return when {
            "已发货" in text || "在途中" in text || "到达" in text || "离开" in text || "发往" in text ->
                LogisticsStatus.IN_TRANSIT
            text == "已收寄" -> LogisticsStatus.COLLECTED
            else -> LogisticsStatus.UNKNOWN
        }
    }

    private fun parseTime(stamp: MatchResult, now: Long): LocalDateTime? {
        val parts = stamp.groupValues
        val explicitYear = parts[2].toIntOrNull()
        val currentYear = Instant.ofEpochMilli(now).atZone(china).year
        fun inYear(year: Int): LocalDateTime? = try {
            LocalDateTime.of(year, parts[3].toInt(), parts[4].toInt(),
                parts[5].toInt(), parts[6].toInt(), parts[7].toIntOrNull() ?: 0)
        } catch (_: DateTimeException) {
            null
        }
        if (explicitYear != null) return inYear(explicitYear)
        val inferred = inYear(currentYear)
        return if (inferred != null && inferred.atZone(china).toInstant().toEpochMilli() <= now + 86_400_000L) {
            inferred
        } else inYear(currentYear - 1)
    }
}
