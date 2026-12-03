package com.expressradar.hyper.capture

import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.tracking.ChinaCityLocator

data class ScreenNode(
    val text: String = "",
    val children: List<ScreenNode> = emptyList(),
    val isCollection: Boolean = false,
    val isCollectionItem: Boolean = false
) {
    fun visibleText(): String = buildString {
        if (text.isNotBlank()) appendLine(text)
        for (child in children) append(child.visibleText())
    }
}

object ScreenTextLogisticsExtractor {
    const val PINDUODUO = "com.xunmeng.pinduoduo"
    const val DOUYIN = "com.ss.android.ugc.aweme"
    const val TAOBAO = "com.taobao.taobao"
    val allowedPackages = setOf(PINDUODUO, DOUYIN, TAOBAO)
    private val detailHeadings = setOf("物流详情", "包裹详情", "物流时间轴")
    private val listHeadings = setOf("待收货", "全部订单", "我的订单", "订单列表", "待发货")
    private val pageHeadings = detailHeadings + listHeadings + setOf("物流信息", "物流跟踪", "快递信息", "查看物流")
    private val excluded = Regex("^(?:请先登录|立即登录|登录拼多多|手机号码登录|手机号登录|微信登录|登录|登录页面|支付|支付页面|确认支付|支付密码|收银台|拼多多收银台|立即支付|在线客服|客服聊天|聊天|广告|速递雷达)(?:[：: ].*)?$")
    private val labeledNumber = Regex(CarrierDetector.NUMBER_LABEL)
    private val numberLine = Regex("[^\r\n]+")
    private val copySuffix = Regex("[ \\t]*(?:复制单号|复制运单号|复制)$")
    private val carrierField = Regex("^(?:快递公司|物流公司|承运商)[：: \\t]*")
    private val labeledTitle = Regex("(?m)^(?:商品名称|商品标题|商品)[：:][ \\t]*([^\\n]{1,80})$")
    private val recommendationHeading = Regex("^(?:为你推荐|为您推荐|猜你喜欢|相关推荐|推荐商品)(?:[：: ].*)?$")
    private val transitLine = Regex("已发货|到达|离开|发往|已发出")

    fun extract(packageName: String, root: ScreenNode, truncated: Boolean = false): List<CaptureFields> {
        if (packageName !in allowedPackages) return emptyList()
        val lines = root.visibleText().lineSequence().map(String::trim).toList()
        if (lines.any(excluded::matches)) return emptyList()
        val listPage = lines.any { it in listHeadings } || root.isCollection
        val page = if (!truncated && !listPage) withoutRecommendations(root) else root
        val named = namedNumbers(page)
        val text = page.visibleText()
        val completeNumbers = (CarrierDetector.labeledNumbers(text) + named.map { it.second })
            .filter(CarrierDetector::isImportWaybill).toSet()
        val singleNamed = completeNumbers.size == 1 && named.isNotEmpty() && !truncated && !listPage
        if (lines.none { it in pageHeadings } && !singleNamed &&
            (named.isEmpty() || statusText(text) == null)
        ) return emptyList()
        val detailPage = !truncated && !listPage && (singleNamed || lines.any { it in detailHeadings })
        return cards(page, detailPage, truncated).filter { it.trackingNumber in completeNumbers }
            .distinctBy { it.trackingNumber }.map { it.copy(sourceAppPackage = packageName) }
    }

    // An empty line separates independent subtrees. Pair lines within one node or
    // across adjacent leaf siblings, never across collection items or card containers.
    private fun ScreenNode.pairingText(): String = buildString {
        if (text.isNotBlank()) appendLine(text)
        for (child in children) {
            if (child.children.isEmpty() && !child.isCollection && !child.isCollectionItem) {
                appendLine(child.text)
            } else {
                appendLine()
                append(child.pairingText())
                appendLine()
            }
        }
    }

    private fun namedNumbers(node: ScreenNode): List<Pair<Carrier, String>> {
        val text = node.pairingText()
        val lines = numberLine.findAll(text).filter { it.value.isNotBlank() }.toList()
        fun following(index: Int): MatchResult? {
            val line = lines[index]
            val next = lines.getOrNull(index + 1) ?: return null
            return next.takeIf { text.substring(line.range.last + 1, it.range.first).count { c -> c == '\n' } == 1 }
        }
        fun unclearEnd(line: MatchResult, next: MatchResult?): Boolean {
            val end = line.range.last + 1
            return CarrierDetector.hasUnclearNumberEnd(text, end) ||
                (next != null && CarrierDetector.hasUnclearNumberEnd(next.value.trimStart(), 0))
        }
        return lines.mapIndexedNotNull { index, line ->
            val head = line.value.trim().replaceFirst(carrierField, "")
            val inline = CarrierDetector.carrierAndNumber(head.replace(copySuffix, ""))
            if (inline != null) {
                return@mapIndexedNotNull inline.takeUnless { unclearEnd(line, lines.getOrNull(index + 1)) }
            }
            if (CarrierDetector.explicitCarrier(head.trimEnd('：', ':', ' ', '\t')) == null) return@mapIndexedNotNull null
            val next = following(index) ?: return@mapIndexedNotNull null
            val hasColonLine = next.value.trim() in setOf("：", ":")
            val numberLine = if (hasColonLine) following(index + 1) ?: return@mapIndexedNotNull null else next
            if (unclearEnd(numberLine, lines.getOrNull(index + if (hasColonLine) 3 else 2))) return@mapIndexedNotNull null
            val number = numberLine.value.trim().trimStart('：', ':', ' ', '\t').replace(copySuffix, "")
            CarrierDetector.carrierAndNumber(head.trimEnd('：', ':', ' ', '\t') + " " + number)
        }.distinct()
    }

    private fun candidateCount(node: ScreenNode, text: String = node.visibleText()): Int {
        val labeled = CarrierDetector.labeledNumbers(text).toSet()
        return labeledNumber.findAll(text).count() + namedNumbers(node).count { it.second !in labeled }
    }

    private fun statusOf(line: String): LogisticsStatus =
        logisticsStatus(line).takeUnless { it == LogisticsStatus.UNKNOWN }
            ?: if (transitLine.containsMatchIn(line)) LogisticsStatus.IN_TRANSIT else LogisticsStatus.UNKNOWN

    private fun statusText(text: String): String? = text.lineSequence().map(String::trim)
        .firstOrNull { it.length <= 100 && statusOf(it) != LogisticsStatus.UNKNOWN }

    private fun cards(
        node: ScreenNode, detailPage: Boolean, truncated: Boolean, cardContainer: Boolean = false
    ): List<CaptureFields> {
        val text = node.visibleText()
        val numberCount = candidateCount(node, text)
        if (numberCount == 0) return emptyList()
        if (numberCount != 1 || node.isCollection) {
            val numberBranches = node.children.filter { candidateCount(it) > 0 }
            // Infer a card boundary only when multiple siblings each have a number and status.
            val structuredCards = numberBranches.filter {
                it.children.size >= 3 && statusText(it.visibleText()) != null
            }
            return numberBranches.flatMap {
                cards(it, detailPage = false, truncated = truncated,
                    cardContainer = node.isCollection || (!truncated && structuredCards.size > 1 && it in structuredCards))
            }
        }
        val hasCardBoundary = node.isCollectionItem || cardContainer
        val fieldsByChild = node.children.map { it to it.visibleText() }.filter { (child, childText) ->
            candidateCount(child, childText) > 0 || labeledTitle.containsMatchIn(childText) ||
                statusText(childText) != null || CarrierDetector.carrierIn(childText) != null
        }
        val collectionItems = fieldsByChild.filter { (child, childText) -> child.isCollectionItem && candidateCount(child, childText) > 0 }
        if (collectionItems.isNotEmpty()) {
            return collectionItems.flatMap { (child, _) -> cards(child, detailPage, truncated) }
        }
        if (hasCardBoundary) return fields(text, namedNumbers(node))
        if (detailPage) {
            val kept = detailBlock(node)
            val primary = primaryLogisticsBlock(kept)
            return fields(primary.visibleText(), namedNumbers(primary), pickupText = kept.visibleText())
        }
        // Structured siblings can be partial cards. Keep their fields inside their own subtrees.
        val separateCards = fieldsByChild.size > 1 && fieldsByChild.any { (child, childText) ->
            child.isCollectionItem || child.children.isNotEmpty() || child.text.trim().lineSequence().count() > 1 ||
                (labeledTitle.containsMatchIn(childText) && statusText(childText) != null)
        }
        if (separateCards) {
            return fieldsByChild.flatMap { (child, _) -> cards(child, detailPage = false, truncated = truncated) }
        }
        if (labeledNumber.containsMatchIn(node.text)) return fields(node.text)
        if (!truncated && node.children.isEmpty()) return fields(text, namedNumbers(node))
        return fieldsByChild.flatMap { (child, _) -> cards(child, detailPage = false, truncated = truncated) }
    }

    private fun withoutRecommendations(node: ScreenNode): ScreenNode {
        if (node.isCollection || node.isCollectionItem) return node
        val children = node.children
        val hasOwnLogistics = children.any {
            val text = it.visibleText()
            namedNumbers(it).isNotEmpty() && statusText(text) != null &&
                !labeledTitle.containsMatchIn(text) && !recommendationHeading.matches(it.text.trim())
        }
        return node.copy(children = children.takeWhile { !recommendationHeading.matches(it.text.trim()) }
            .filterNot { child ->
                recommendationHeading.matches(child.children.firstOrNull()?.text.orEmpty().trim()) ||
                    (hasOwnLogistics && !child.isCollectionItem && !child.isCollection &&
                        labeledTitle.containsMatchIn(child.visibleText()) &&
                        statusText(child.visibleText()) != null)
            }.map(::withoutRecommendations))
    }

    private fun primaryLogisticsBlock(node: ScreenNode): ScreenNode {
        val child = node.children.singleOrNull {
            namedNumbers(it).isNotEmpty() && statusText(it.visibleText()) != null
        }
        return if (child == null) node else primaryLogisticsBlock(child)
    }

    private fun detailBlock(node: ScreenNode): ScreenNode {
         return node.copy(children = node.children.filterNot { isExcludedRecommendation(it, it.visibleText()) }
            .map(::detailBlockWithoutRecommendations))
    }

    private fun detailBlockWithoutRecommendations(node: ScreenNode): ScreenNode =
        node.copy(children = node.children.filterNot { isExcludedRecommendation(it, it.visibleText()) }
            .map(::detailBlockWithoutRecommendations))

    private fun isExcludedRecommendation(child: ScreenNode, childText: String): Boolean {
        if (candidateCount(child, childText) > 0) return false
        if (child.isCollectionItem) return true
        val structured = child.children.isNotEmpty() || child.text.trim().lineSequence().count() > 1
        return structured && labeledTitle.containsMatchIn(childText) &&
            (statusText(childText) != null || CarrierDetector.carrierIn(childText) != null ||
                childText.lineSequence().any { CarrierDetector.explicitCarrier(it) != null })
    }

    private fun fields(
        text: String, names: List<Pair<Carrier, String>> = emptyList(), pickupText: String = text
    ): List<CaptureFields> {
        val named = names.singleOrNull()
        val number = (named?.second ?: CarrierDetector.labeledNumbers(text).singleOrNull())
            ?.takeIf(CarrierDetector::isImportWaybill) ?: return emptyList()
        val carrier = named?.first ?: CarrierDetector.carrierIn(text)
        val pickup = pickupText.lineSequence().takeWhile { !recommendationHeading.matches(it.trim()) }
            .map(String::trim).toList()
        val credentials = pickup.flatMap(SmsPickupParser::notificationCredentials).toSet()
        fun codesFrom(line: String) =
            SmsPickupParser.parseNotificationField("快递 $line", emptyList(), credentials).mapNotNull { it.pickupCode }
        val codes = pickup.flatMap { line ->
            if (!line.contains("取件码") && !line.contains("取货码") && !line.contains("提件码")) emptyList()
            else codesFrom(line)
        }.toSet()
        val splitCode = pickup.zipWithNext().mapNotNull { (label, value) ->
            if (label.trimEnd('：', ':') in setOf("取件码", "取货码", "提件码")) {
                codesFrom("$label $value").singleOrNull()
            } else null
        }
        val code = (codes + splitCode).singleOrNull()
        val station = if (code != null) pickup.asSequence()
            .filter { it.contains('｜') || it.contains('|') }
            .mapNotNull { StationSanitizer.clean(it, code)?.takeIf(StationSanitizer::hasStationEvidence) }
            .firstOrNull() ?: SmsPickupParser.parse(pickupText).singleOrNull { it.pickupCode == code }?.pickupStation
        else null
        val statusText = statusText(text)
        val status = statusText?.let(::statusOf)
            ?: if (code != null) LogisticsStatus.ARRIVED_STATION else LogisticsStatus.UNKNOWN
        // Keep the recognized city and logistics status rather than the raw accessibility line.
        val city = statusText?.let(ChinaCityLocator::locate)?.name
        return listOf(CaptureFields(
            title = labeledTitle.findAll(text).map { it.groupValues[1] }.toList().singleOrNull(),
            confirmedCarrierCode = carrier?.name, trackingNumber = number, pickupCode = code, pickupStation = station,
            status = status, nodeDescription = status.label.takeUnless { status == LogisticsStatus.UNKNOWN }, nodeCity = city
        ))
    }
}
