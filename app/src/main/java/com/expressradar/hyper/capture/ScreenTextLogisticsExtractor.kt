package com.expressradar.hyper.capture

import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.repository.Observation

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

    private val detailHeadings = setOf("物流详情", "包裹详情", "物流时间轴", "物流信息", "物流跟踪", "快递信息", "查看物流", "取件详情")
    private val listHeadings = setOf("待收货", "全部订单", "我的订单", "订单列表", "待发货")
    private val excluded = Regex("^(?:请先登录|立即登录|登录拼多多|手机号码登录|手机号登录|微信登录|登录|登录页面|支付|支付页面|确认支付|支付密码|收银台|拼多多收银台|立即支付|在线客服|客服聊天|聊天|广告|速递雷达)(?:[：: ].*)?$")
    private val recommendation = Regex("^(?:为你推荐|为您推荐|猜你喜欢|相关推荐|推荐商品|商品推荐)(?:[：: ].*)?$")
    private val pickupLabel = "(?:取件码|取货码|提件码|开柜码)"
    private val labelOnly = Regex("^$pickupLabel[：: \t]*$")
    private val inline = Regex("(?:^|[，,。；;：: \t])$pickupLabel(?=[：:为是 \tA-Za-z0-9【\\[「(（])")
    private val valueOnly = Regex("^(?:【[^】]+】|\\[[^]]+]|「[^」]+」|\\([^)]+\\)|[A-Z0-9]+(?:[ -][A-Z0-9]+){0,3})$",
        RegexOption.IGNORE_CASE)
    private val sensitive = Regex("验证码|校验码|动态密码|动态口令|登录密码|支付密码|登录|支付")
    private val stationLabel = Regex("^(?:驿站名称|驿站|取件地址|取件点|代收点|地址)[：:]")
    private val stationName = Regex("^[^，,。；;：:]{1,60}(?:驿站|快递柜|智能柜|代收点|自提点|快递超市|快递点|兔喜生活|丰巢)$")
    private val pickupState = Regex("待取件|待领取|待自提|已入柜|已到驿站|已放入代收点")
    private val cardHeadings = setOf("待取件", "待领取", "待自提", "订单详情")
    private val shelfLabel = Regex("^(?:货架号|货架|格口|柜号)[：: \t]*([A-Z0-9-]{1,15})$", RegexOption.IGNORE_CASE)
    private val numberLine = Regex("[^\r\n]+")
    private val copySuffix = Regex("[ \\t]*(?:复制单号|复制运单号|复制)$")
    private val carrierField = Regex("^(?:快递公司|物流公司|承运商)[：: \\t]*")
    private val labeledTitle = Regex("(?m)^(?:商品名称|商品标题|商品)[：:][ \\t]*([^\\n]{1,80})$")

    fun extract(packageName: String, root: ScreenNode, truncated: Boolean = false): List<CaptureFields> {
        if (packageName !in allowedPackages) return emptyList()
        val page = withoutRecommendations(root) ?: return emptyList()
        val lines = page.visibleText().lineSequence().map(String::trim).toList()
        if (lines.any(excluded::matches)) return emptyList()
        val listPage = lines.any { it in listHeadings }
        val detailPage = lines.any { it in detailHeadings } && !listPage
        val detail = if (detailPage && !truncated) detailScope(page) else null
        return cards(detail ?: page, detail != null, !truncated, allowInferenceHere = !listPage)
            .distinctBy { it.trackingNumber ?: (it.pickupCode to it.pickupStation) }
            .map { it.copy(sourceAppPackage = packageName) }
    }

    internal fun observations(app: String, root: ScreenNode, truncated: Boolean, at: Long): List<Observation> =
        extract(app, root, truncated).map {
            val key = sourceKey(app, it)
            val fingerprint = if (it.trackingNumber == null) fingerprintOf("accessibility-pickup", key) else it.fingerprint()
            Observation(SourceType.ACCESSIBILITY, key, it, at, contentFingerprint = fingerprint)
        }

    internal fun sourceKey(app: String, fields: CaptureFields): String =
        fields.trackingNumber?.let { "$app:$it" }
            ?: "$app:pickup:${fields.pickupCode}:${fields.pickupStation.orEmpty()}"

    private fun withoutRecommendations(node: ScreenNode): ScreenNode? {
        if (recommendation.matches(node.text.lineSequence().first().trim())) return null
        val children = node.children.takeWhile { !recommendation.matches(it.text.lineSequence().first().trim()) }
        if (children.isEmpty() && node.text.lineSequence().any { recommendation.matches(it.trim()) }) {
            return node.copy(text = node.text.lineSequence().takeWhile { !recommendation.matches(it.trim()) }.joinToString("\n"))
        }
        return node.copy(children = children.mapNotNull(::withoutRecommendations))
    }

    private fun detailScope(node: ScreenNode): ScreenNode? {
        val leaves = node.children.filter { it.children.isEmpty() && !it.isCollectionItem }
        if ((listOf(node.text) + leaves.map { it.text }).any { value ->
                value.lineSequence().any { it.trim() in detailHeadings }
            }) return node
        return node.children.mapNotNull(::detailScope).singleOrNull()
    }

    private fun containsCardBoundary(node: ScreenNode): Boolean =
        node.isCollection || node.isCollectionItem || node.children.any(::containsCardBoundary)

    private fun cards(
        node: ScreenNode, detail: Boolean, canInferCard: Boolean, allowInferenceHere: Boolean = true
    ): List<CaptureFields> {
        if (node.isCollection) return node.children.flatMap { child ->
            if (child.isCollection) cards(child, detail = false, canInferCard = canInferCard)
            else if (child.children.any(::containsCardBoundary)) cards(child, detail = false, canInferCard = canInferCard)
            else listOfNotNull(fields(child))
        }
        val childrenWithBoundaries = node.children.filter(::containsCardBoundary)
        if (childrenWithBoundaries.isNotEmpty()) {
            return childrenWithBoundaries.flatMap { cards(it, detail = false, canInferCard = canInferCard) }
        }
        if (node.isCollectionItem) return listOfNotNull(fields(node))

        val independent = node.children.filter { child ->
            val structured = child.children.isNotEmpty() || '\n' in child.text.trim()
            structured && (child.text.lineSequence().first().trim() in cardHeadings ||
                labeledTitle.containsMatchIn(child.visibleText()))
        }
        if (detail) {
            val main = node.copy(children = node.children - independent.toSet())
            val result = fields(main)
            if (result != null) return listOf(result)
            // An order card can contain its own credential but cannot lend fields to a sibling detail.
            return independent.filter { it.text.lineSequence().first().trim() in cardHeadings }
                .mapNotNull(::fields)
        }
        if (canInferCard && allowInferenceHere && !detail) {
            val direct = node.copy(children = node.children.filter { it.children.isEmpty() })
            if (pickupState.containsMatchIn(direct.visibleText())) {
                fields(direct)?.takeIf { it.pickupStation != null }?.let { return listOf(it) }
            }
        }
        return node.children.flatMap { cards(it, detail = false, canInferCard = canInferCard) }
    }

    // Blank lines preserve subtree boundaries. Only one node or adjacent leaf siblings
    // of the same container may supply the label and its value.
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

    private fun pickupCodes(node: ScreenNode): Set<String> {
        val lines = node.pairingText().lineSequence().map { normalizeRuleLiteral(it).trim() }.toList()
        val credentials = lines.flatMapIndexed { index, line ->
            if (sensitive.containsMatchIn(line)) {
                SmsPickupParser.notificationCredentials("$line ${lines.getOrNull(index + 1).orEmpty()}")
            } else emptyList()
        }.toSet()
        return lines.flatMapIndexed { index, line ->
            val next = lines.getOrNull(index + 1).orEmpty()
            if (sensitive.containsMatchIn(line) || TRUNCATED_TEXT_BOUNDARY in line) return@flatMapIndexed emptyList()
            val input = if (labelOnly.matches(line)) {
                val following = lines.getOrNull(index + 2).orEmpty()
                if (!valueOnly.matches(next) || CarrierDetector.hasUnclearNumberEnd(following, 0)) {
                    return@flatMapIndexed emptyList()
                }
                "$line $next"
            } else {
                if (!inline.containsMatchIn(line) || CarrierDetector.hasUnclearNumberEnd(next, 0)) {
                    return@flatMapIndexed emptyList()
                }
                line
            }
            inline.findAll(input).mapNotNull { label ->
                val explicit = input.substring(label.range.first).trimStart('，', ',', '。', '；', ';', '：', ':', ' ', '\t')
                SmsPickupParser.boundScreenPickupCode(explicit, credentials)
            }.toList()
        }.toSet()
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

    private fun fields(node: ScreenNode): CaptureFields? {
        val code = pickupCodes(node).singleOrNull() ?: return null
        val text = node.visibleText()
        val lines = text.lineSequence().map { normalizeRuleLiteral(it).trim() }.toList()
        val named = namedNumbers(node)
        val number = (CarrierDetector.labeledNumbers(node.pairingText()) + named.map { it.second })
            .filter(CarrierDetector::isImportWaybill).distinct().singleOrNull()
        val carrier = named.singleOrNull { it.second == number }?.first ?: CarrierDetector.carrierIn(text)
        val stationCandidates = lines.mapNotNull { line ->
            when {
                sensitive.containsMatchIn(line) || TRUNCATED_TEXT_BOUNDARY in line -> null
                stationLabel.containsMatchIn(line) -> StationSanitizer.clean(line, code)
                ('|' in line || '｜' in line || stationName.matches(line)) ->
                    StationSanitizer.clean(line, code)?.takeIf(StationSanitizer::hasStationEvidence)
                else -> null
            }
        }.distinct()
        val station = if (stationCandidates.isEmpty()) {
            SmsPickupParser.parse(text).singleOrNull { it.pickupCode == code }?.pickupStation
        } else stationCandidates.singleOrNull()
        val shelf = lines.mapNotNull { shelfLabel.matchEntire(it)?.groupValues?.get(1) }.distinct().singleOrNull()
        return CaptureFields(
            title = labeledTitle.findAll(text).map { it.groupValues[1] }.toList().singleOrNull(),
            confirmedCarrierCode = carrier?.name.takeIf { number != null },
            trackingNumber = number,
            pickupCode = code,
            pickupStation = station,
            pickupShelf = shelf,
            status = LogisticsStatus.ARRIVED_STATION
        )
    }
}
