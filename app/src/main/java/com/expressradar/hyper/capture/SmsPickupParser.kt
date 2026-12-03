package com.expressradar.hyper.capture

import com.expressradar.hyper.data.local.LogisticsStatus
import java.text.Normalizer

object SmsPickupParser {
    const val MAX_TEXT = 4096
    private val otp = Regex("验证码|校验码|动态密码|动态口令|登录密码|支付密码|身份验证")
    private val pickupContext = Regex("取件|取包裹|领取包裹|提货|取货|快递柜|驿站")
    private const val TOKEN = "(?:[A-Z0-9]{1,8}(?:[-－][A-Z0-9]{1,8}){1,3}|[A-Z0-9]{4,10})"
    private val legacyCode = Regex(
        "(?:取件码|取货码|提货码|开柜码|领取码|(?:凭|使用|自提码)[：: \\t]*)(?:[为是]|[：: \\t])*($TOKEN)(?![A-Z0-9*×•_·—-])",
        RegexOption.IGNORE_CASE
    )
    private const val PICKUP_LABEL = "取件码|取货码|提货码|提件码|开柜码|开箱码|自提码|出库码|货架码|领取码"
    private const val LOCKER_LABEL = "开箱密码|柜门密码|取件密码"
    private const val GROUPED = "(?:\\d{3}[ \\t]+\\d{3,4}|\\d{4}[ \\t]+\\d{2,3}|\\d{2}[ \\t]+\\d{4})(?![0-9-])"
    private const val VALUE = "(?>$GROUPED|$TOKEN)"
    // Two complete four-digit codes separated by a space keep their historical meaning.
    private const val BRACKET_VALUE = "(?:\\d{4}[ \\t]+\\d{4}|$VALUE)"
    private const val WRAPPED = "(?:【$BRACKET_VALUE】|\\[$BRACKET_VALUE]|「$BRACKET_VALUE」|\\($BRACKET_VALUE\\)|$VALUE)"
    private const val COMPLETE = "(?![A-Z0-9xX*×•_·…⋯—?？-]|\\.{2})"
    private val binding = Regex(
        "($PICKUP_LABEL|$LOCKER_LABEL)[：: \\t]*(?:[为是][：: \\t]*)?($WRAPPED)$COMPLETE|" +
            "(?:凭|使用)[：: \\t]*($WRAPPED)$COMPLETE[ \\t]*(?:取件|取货|提货|取包裹|领取包裹)" +
            "(?!码|密码)",
        RegexOption.IGNORE_CASE
    )
    private val credentialBinding = Regex(
        "(?:验证码|校验码|动态密码|动态口令|登录密码|支付密码)[：: \\t]*(?:[为是][：: \\t]*)?($WRAPPED)$COMPLETE",
        RegexOption.IGNORE_CASE
    )
    private val reverseCredentialBinding = Regex(
        "(?<![A-Z0-9-])($WRAPPED)$COMPLETE[是为：: \\t]*+(?:的)?(?:登录|登陆|支付|银行|安全|动态|身份|短信)?" +
            "(?:验证码|校验码|动态密码|动态口令|登录密码|支付密码)",
        RegexOption.IGNORE_CASE
    )
    private val codeMask = Regex("\\dX+\\d|XX+\\d|\\dXX+")
    private val extraCode = Regex("[、/,，及和 \\t]+($WRAPPED)$COMPLETE", RegexOption.IGNORE_CASE)
    private val extraCodeUnit = Regex("^\\s*(?:年|月|日|号|楼|栋|单元|室|米|公里|千米|元|块|点|时|分|秒|天|小时|分钟|件|个|柜|路|街|巷|㎡|m²|平)")
    private val extraCodeContact = Regex("致电|联系|电话|热线|客服")
    private val locker = Regex("丰巢|快递柜|智能柜|格口|蜜蜂箱|速递易")
    private val lockerLabel = Regex(LOCKER_LABEL)
    private val legacyAuthentication = Regex("登录|登陆|支付|银行|身份验证|验证码|校验码|动态密码|动态口令")
    private val authentication = Regex("登录|登陆|支付(?!宝)|银行|身份验证|验证码|校验码|动态密码|动态口令")
    private val warning = Regex("请勿|切勿|不要|勿泄露|谨防")
    private val clauseBreak = Regex("[，,。；;！!？?\\r\\n]")
    private val explicitStation = Regex("(?:驿站名称|取件地址|驿站|取件点|地址|代收点)[：:][ \\t]*([^\\r\\n]*)")
    private val legacyStationAfter = Regex("(?:前往|请到|请至|存放于|存入|送至|已到|放在|放入|在|到)[ \\t]*([^\\n，,。；;【】]{0,30}?(?:驿站|快递柜|兔喜生活|近邻宝|速递易))")
    private val legacyBrand = Regex("【(菜鸟驿站|丰巢智能柜|丰巢|兔喜生活|兔喜|妈妈驿站|多多驿站|近邻宝|速递易)】")
    private val stationAfter = Regex(
        "(?:前往|请到|请至|存放于|存入|送至|已到|放在|放入|在|到)[ \\t]*" +
            "((?:(?!取您的|取件|领取|请凭|取货)[^\\n，,。；;【】]){0,42}?" +
            "(?:驿站|快递柜|智能柜|代收点|自提柜|自提点|快递超市|快递点|兔喜生活|近邻宝|速递易|小站|店内|门店))"
    )
    private val brand = Regex("[【\\[]([^】\\]\\r\\n]{0,16}?(?:驿站|快递柜|智能柜|代收点|丰巢|菜鸟|兔喜生活|兔喜|近邻宝|速递易))[】\\]]")
    private val shelf = Regex("(?:货架|柜号|货架号|格口)[：: \\t]*([A-Z0-9-]{1,15})", RegexOption.IGNORE_CASE)

    private val codeToken = Regex(TOKEN)
    private val shelfToken = Regex("[0-9]{1,3}-[0-9]{1,3}-[0-9]{3,4}")
    private val completeToken = Regex("[A-Z0-9*×•_·—-]+", RegexOption.IGNORE_CASE)
    private val deliveryContext = Regex("菜鸟|兔喜|驿站|代收点|快递|快件|包裹|丰巢|智能柜|近邻宝|速递易")
    private val instructBefore = Regex("(?:请凭|凭|请使用|使用)[：: \t]*$")
    private val instructAfter = Regex(
        "[ \t]*(?:请(?:您)?(?:尽快|及时|于今日|在营业时间内)?[ \t]*)?" +
            "(?:(?:到店[ \t]*)?(?:取件|取包裹|取货|提货|" +
            "领取(?:[ \t]*(?:[您你]的[ \t]*)?(?:包裹|快件|快递|货物)|(?=[ \t]*(?:后|即可|$))))" +
            "(?![ \t]*(?:码|密码|券))|" +
            "到店[ \t]*[取领](?=[ \t]*$))"
    )
    private val reference = Regex(
        "(?:" + CarrierDetector.NUMBER_LABEL +
            """|(?:平台|商品|交易)?订单(?:编号|号)?|(?:交易)?单号|快递编号|电话|热线|手机(?:号码|号)?|联系(?:方式)?|客服|致电|日期|有效期|金额|合计)""" +
            """[：: \t]*+(?:[为是][：: \t]*+)?(?:(?:请凭|凭|使用)[：: \t]*+)?""" +
            """(?:(?:【|\[|「|『|《|〈|\(|〔|〖)[ \t]*+)?[A-Z0-9*×•_·—-]+""",
        RegexOption.IGNORE_CASE
    )
    private val nonPickupNumbers = Regex(
        """(?<![A-Z0-9-])(?:(?:19|20)[0-9]{2}[-/.年][0-9]{1,2}[-/.月][0-9]{1,2}日?|""" +
            """(?:400|800)[- ]?[0-9]{3}[- ]?[0-9]{4}|0[0-9]{2,3}[- ][0-9]{3,4}[- ]?[0-9]{4}|""" +
            """1[3-9][0-9][- ]?[0-9]{4}[- ]?[0-9]{4})(?![A-Z0-9-])|""" +
            """[¥￥][ \t]*[0-9]++(?:[-.][0-9]++){0,3}|(?<![0-9.-])[0-9]++(?:[-.][0-9]++){0,3}[ \t]*元""",
        RegexOption.IGNORE_CASE
    )
    private val clauseBody = Regex("[^，,。；;！!？?\\r\\n]+")
    private val clauseSeparators = charArrayOf('，', ',', '。', '；', ';', '！', '!', '？', '?', '\r', '\n')
    private const val CUSTOM_BUDGET = 1024
    private const val MAX_CODES = 12

    fun normalizeCode(raw: String?): String? = normalizeCodeToken(raw)?.takeUnless(codeMask::containsMatchIn)

    private fun normalizeCodeToken(raw: String?): String? {
        val value = raw?.let { Normalizer.normalize(it.trim(), Normalizer.Form.NFKC) }?.uppercase() ?: return null
        return value.takeIf { codeToken.matches(it) && it.any(Char::isDigit) }
    }

    internal fun standalonePickupCode(raw: String): String? {
        if (raw.length > MAX_TEXT) return null
        val value = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        if ((value.length >= 10 && value.all(Char::isLetterOrDigit)) || nonPickupNumbers.containsMatchIn(value)) return null
        return normalizeCode(value)
    }

    fun parseUserImport(raw: String, customRules: List<CustomPickupRule> = emptyList()): List<CaptureFields> =
        pickupFields(raw, false, customRules, checkExtraCodeContext = false).ifEmpty {
            standalonePickupCode(raw)?.let {
                listOf(CaptureFields(pickupCode = it, status = LogisticsStatus.ARRIVED_STATION))
            }.orEmpty()
        }

    internal fun parseAutomaticImport(raw: String, customRules: List<CustomPickupRule> = emptyList()): List<CaptureFields> =
        parse(raw, customRules = customRules)

    fun parse(raw: String, wasTruncated: Boolean = false, customRules: List<CustomPickupRule> = emptyList()): List<CaptureFields> =
        pickupFields(raw, wasTruncated, customRules)

    private fun pickupFields(
        raw: String, wasTruncated: Boolean, customRules: List<CustomPickupRule>, checkExtraCodeContext: Boolean = true
    ): List<CaptureFields> {
        val candidates = analyze(raw, wasTruncated, customRules, checkExtraCodeContext = checkExtraCodeContext).fields
        val pickups = candidates.filter { it.pickupCode != null }
        val unpairedNumbers = candidates.filter { it.pickupCode == null }.mapNotNull { it.trackingNumber }.toSet()
        if (pickups.isEmpty() || unpairedNumbers.isEmpty() || wasTruncated || raw.length > MAX_TEXT ||
            ('\n' !in raw && '\r' !in raw)
        ) return pickups

        // A complete line can identify its own pickup and waybill. Keep an unpaired
        // candidate when either field depends on a different line or is ambiguous.
        val credentials = notificationCredentials(raw)
        val codes = pickups.map { it.pickupCode }.toSet()
        val pairs = raw.lineSequence().mapNotNull { line ->
            analyze(line, false, emptyList(), credentials, checkExtraCodeContext).fields.singleOrNull()?.takeIf {
                it.pickupCode in codes && it.trackingNumber in unpairedNumbers
            }
        }.toList()
        val unique = pairs.groupBy { it.trackingNumber }
            .filterValues { group -> group.map { it.pickupCode }.distinct().size == 1 }.values.map { it.first() }
            .groupBy { it.pickupCode }
        return pickups.flatMap { pickup -> unique[pickup.pickupCode] ?: listOf(pickup) }
    }

    fun diagnose(raw: String, customRules: List<CustomPickupRule> = emptyList()): PickupDiagnosis {
        val result = analyze(raw, false, customRules)
        val fields = result.fields.filter { it.pickupCode != null }
        return PickupDiagnosis(fields, result.customRuleNames, result.reason ?: "未识别到取件码".takeIf { fields.isEmpty() })
    }

    internal fun parseNotificationField(
        raw: String, customRules: List<CustomPickupRule>, otherCredentials: Set<String>
    ): List<CaptureFields> = analyze(raw, false, customRules, otherCredentials).fields

    internal fun boundScreenPickupCode(raw: String, credentials: Set<String>): String? {
        val text = normalizeRuleLiteral(raw)
        val match = binding.matchAt(text, 0) ?: return null
        val value = match.groups[2] ?: return null
        if (extraCode.matchAt(text, match.range.last + 1) != null) return null
        val safety = CandidateSafety(text, credentialValues(text) + credentials)
        return safety.code(value.range.first, value.range.last + 1, value.value)
    }

    internal fun notificationCredentials(raw: String): Set<String> =
        credentialValues(normalizeRuleLiteral(raw.take(MAX_TEXT)))

    // Reproduce the original event fingerprints for exact historical replay detection.
    internal fun parseLegacySms(raw: String, wasTruncated: Boolean): List<CaptureFields> =
        parseMessage(raw, wasTruncated, legacy = true)

    // Preserve fingerprints from the parser immediately preceding the template upgrade.
    internal fun parsePreviousSms(raw: String, wasTruncated: Boolean): List<CaptureFields> =
        parseMessage(raw, wasTruncated, legacy = false)

    private data class PickupCandidate(val code: String, val rule: CustomPickupRule? = null, val station: String? = null)

    private fun analyze(
        raw: String, wasTruncated: Boolean, customRules: List<CustomPickupRule>,
        otherCredentials: Set<String> = emptySet(), checkExtraCodeContext: Boolean = true
    ): PickupDiagnosis {
        val normalized = normalizeRuleLiteral(raw.take(MAX_TEXT))
        val text = normalized.take(MAX_TEXT)
        val truncated = wasTruncated || raw.length > MAX_TEXT || normalized.length > MAX_TEXT
        val bounded = if (truncated) text + TRUNCATED_TEXT_BOUNDARY else text
        val otpCodes = credentialValues(bounded) + otherCredentials
        val safety = CandidateSafety(bounded, otpCodes)
        val explicit = pickupCodes(bounded, safety, checkExtraCodeContext)
        val candidates = when {
            explicit.isNotEmpty() -> explicit.map(::PickupCandidate)
            truncated || TRUNCATED_TEXT_BOUNDARY in text -> emptyList()
            else -> {
                val custom = if (customRules.isEmpty()) emptyList() else customCandidates(text, customRules, safety)
                custom.ifEmpty { unlabeledShelfCodes(text, safety).map(::PickupCandidate) }
            }
        }
        val numbers = CarrierDetector.labeledNumbers(text, truncated).filter(CarrierDetector::isImportWaybill)
            .filterNot { it in otpCodes }
        val status = if (candidates.isNotEmpty()) LogisticsStatus.ARRIVED_STATION else logisticsStatus(text)
        if (candidates.isEmpty() && (numbers.isEmpty() || status == LogisticsStatus.UNKNOWN || authentication.containsMatchIn(text))) {
            val reason = when {
                otpCodes.isNotEmpty() || authentication.containsMatchIn(text) -> "已排除验证码或登录凭据"
                text.isBlank() -> "请输入短信正文"
                !deliveryContext.containsMatchIn(text) -> "缺少取件语境或有效模板"
                else -> "缺少边界完整、归属明确的取件码"
            }
            return PickupDiagnosis(emptyList(), emptyList(), reason)
        }
        val codes = candidates.map { it.code }.toTypedArray()
        val station = sequenceOf(
            explicitStation.find(bounded)?.groupValues?.get(1),
            stationAfter.find(text)?.groupValues?.get(1)?.takeIf { it.length <= 42 },
            brand.find(text)?.groupValues?.get(1), legacyBrand.find(text)?.groupValues?.get(1)
        ).firstNotNullOfOrNull { StationSanitizer.clean(it, *codes) }
        val single = candidates.singleOrNull()
        val singleStation = single?.station ?: station
        val split = candidates.size > 1 || numbers.size > 1 ||
            (numbers.isNotEmpty() && candidates.isNotEmpty() && explicit.isEmpty())
        val fields = if (split) {
            candidates.map {
                CaptureFields(pickupCode = it.code, pickupStation = if (single != null) singleStation else station, status = status)
            } + numbers.map { CaptureFields(trackingNumber = it, status = status) }
        } else {
            listOf(CaptureFields(
                confirmedCarrierCode = CarrierDetector.carrierIn(bounded)?.name,
                trackingNumber = numbers.singleOrNull(),
                pickupCode = single?.code,
                pickupStation = singleStation,
                pickupShelf = shelf.find(text)?.groupValues?.get(1),
                status = status,
                nodeDescription = status.label
            ))
        }
        return PickupDiagnosis(fields, candidates.mapNotNull { it.rule?.name }.distinct(), null)
    }

    private class CandidateSafety(private val text: String, private val otpCodes: Set<String>) {
        private val excluded by lazy {
            BooleanArray(text.length).also { marked ->
                (reference.findAll(text) + nonPickupNumbers.findAll(text)).forEach { match ->
                    for (index in match.range) marked[index] = true
                }
            }
        }

        fun code(start: Int, end: Int, value: String): String? {
            if (text.getOrNull(start - 1)?.isCodeBoundary() == true ||
                text.getOrNull(end)?.isCodeBoundary() == true ||
                (start until end).any { excluded[it] } || CarrierDetector.hasUnclearNumberEnd(text, end)
            ) return null
            return normalizeCandidate(value)?.takeUnless { it in otpCodes }
        }
    }

    private fun Char.isAsciiCodeChar(): Boolean = this in '0'..'9' || this in 'A'..'Z' || this in 'a'..'z'

    private fun Char.isCodeBoundary(): Boolean =
        isAsciiCodeChar() || this in "*＊×•_·—－-…⋯" || Character.getType(this) == Character.FORMAT.toInt()

    private fun unlabeledShelfCodes(text: String, safety: CandidateSafety): List<String> {
        if (!deliveryContext.containsMatchIn(text)) return emptyList()
        val codes = linkedSetOf<String>()
        for (clauseMatch in clauseBody.findAll(text)) {
            val clause = clauseMatch.value.beforeWarning()
            if (authentication.containsMatchIn(clause)) continue
            val offset = clauseMatch.range.first
            val meaningfulEnd = clause.indexOfLast { !it.isWhitespace() } + 1
            val eligible = linkedSetOf<String>()
            var boundCode: String? = null
            for (match in completeToken.findAll(clause)) {
                if (!shelfToken.matches(match.value)) continue
                var start = match.range.first
                var end = match.range.last + 1
                val closing = when (clause.getOrNull(start - 1)) {
                    '【' -> '】'
                    '[' -> ']'
                    '「' -> '」'
                    '(' -> ')'
                    else -> null
                }
                if (closing != null) {
                    if (clause.getOrNull(end) != closing) continue
                    start--
                    end++
                }
                val code = safety.code(offset + start, offset + end, clause.substring(start, end)) ?: continue
                eligible.add(code)
                val before = clause.substring(maxOf(0, start - 32), start)
                val instructed = instructAfter.matchAt(clause, end) != null
                if (instructed || (end == meaningfulEnd && instructBefore.containsMatchIn(before))) {
                    boundCode = code
                }
            }
            if (boundCode == null) continue
            if (eligible.size > 1) return emptyList()
            codes.add(boundCode)
            if (codes.size > 1) return emptyList()
        }
        return codes.toList()
    }

    private fun customCandidates(text: String, rules: List<CustomPickupRule>, safety: CandidateSafety): List<PickupCandidate> {
        val input = text.take(CUSTOM_BUDGET)
        val safePositions = BooleanArray(input.length)
        for (match in clauseBody.findAll(input)) {
            val end = match.range.last + 1
            // A clause cut by the template budget cannot establish where its fields end.
            if (end == input.length && input.length < text.length && text[end] !in clauseSeparators) break
            val clause = match.value.beforeWarning()
            if (!authentication.containsMatchIn(clause)) {
                safePositions.fill(true, match.range.first, match.range.first + clause.length)
            }
        }
        val matches = linkedMapOf<String, PickupCandidate>()
        for (rule in rules.take(CustomPickupRuleCodec.MAX_RULES)) {
            if (!rule.enabled) continue
            val (keyword, prefix, suffix) = rule.template ?: continue
            if (!input.contains(keyword)) continue
            var next = 0
            while (next < input.length && matches.size < MAX_CODES) {
                val anchor = input.indexOf(prefix, next)
                if (anchor < 0) break
                next = anchor + 1
                var start = anchor + prefix.length
                if (start >= input.length || !safePositions[anchor] || !safePositions[start]) continue
                // Consume runs of spacing once per prefix, including overlapping literal matches.
                while (start < input.length && input[start] in " \t") start++
                next = maxOf(next, start - prefix.length + 1)
                if (start >= input.length || !safePositions[start]) continue
                val end = customCodeEnd(input, start)
                if (end == start || !safePositions[end - 1] || (end == input.length && input.length < text.length)) continue
                if (suffix.isNotEmpty() && !input.startsWith(suffix, end)) continue
                val code = safety.code(start, end, input.substring(start, end)) ?: continue
                matches.putIfAbsent(code, PickupCandidate(code, rule))
            }
        }
        val single = matches.values.singleOrNull() ?: return matches.values.toList()
        val template = single.rule!!.template!!
        val station = customStation(input, template.stationPrefix, template.stationSuffix, safePositions)
        val safeStation = StationSanitizer.clean(station, single.code)?.takeIf(StationSanitizer::hasStationEvidence)
        return listOf(single.copy(station = safeStation))
    }

    private fun customCodeEnd(input: String, start: Int): Int {
        var end = start
        // Four eight-character groups, three hyphens, and one extra character to detect overflow.
        while (end < minOf(start + 36, input.length) && (input[end].isAsciiCodeChar() || input[end] == '-')) end++
        val first = end - start
        if (first !in 2..4 || !(start until end).all { input[it] in '0'..'9' }) return end
        var second = end
        while (second < input.length && input[second] in " \t") second++
        if (second == end) return end
        var groupedEnd = second
        while (groupedEnd < minOf(second + 5, input.length) && input[groupedEnd] in '0'..'9') groupedEnd++
        val next = groupedEnd - second
        val grouped = when (first) {
            2 -> next == 4
            3 -> next in 3..4
            else -> next in 2..3
        }
        return if (grouped) groupedEnd else end
    }

    private fun customStation(input: String, prefix: String, suffix: String, safePositions: BooleanArray): String? {
        if (prefix.isEmpty()) return null
        val anchor = input.indexOf(prefix)
        if (anchor < 0 || input.indexOf(prefix, anchor + 1) >= 0) return null
        val start = anchor + prefix.length
        val clauseEnd = input.indexOfAny(clauseSeparators, start).takeIf { it >= 0 } ?: input.length
        val end = if (suffix.isEmpty()) clauseEnd else input.indexOf(suffix, start)
        if (end !in (start + 1)..minOf(start + 96, clauseEnd) || !safePositions[anchor] ||
            !(start until end).all { safePositions[it] }
        ) return null
        return input.substring(start, end)
    }

    private fun parseMessage(raw: String, wasTruncated: Boolean, legacy: Boolean): List<CaptureFields> {
        val text = Normalizer.normalize(raw.take(MAX_TEXT), Normalizer.Form.NFKC)
        if (text.isBlank() || (legacy && otp.containsMatchIn(text))) return emptyList()
        val truncated = wasTruncated || raw.length > MAX_TEXT
        val labeled = CarrierDetector.historicalSmsNumbers(text, truncated)
        val numbers = if (legacy) labeled else labeled.filter(CarrierDetector::isImportWaybill)
        val boundedText = if (truncated) text + TRUNCATED_TEXT_BOUNDARY else text
        val carrier = CarrierDetector.carrierIn(boundedText)
        val stationCandidate = explicitStation.find(boundedText)?.groupValues?.get(1)
            ?: legacyStationAfter.find(text)?.groupValues?.get(1) ?: legacyBrand.find(text)?.groupValues?.get(1)
        val pickupCodes = if (!legacy) pickupCodes(boundedText) else legacyPickupCodes(text)
        if (!legacy && pickupCodes.isEmpty() && legacyAuthentication.containsMatchIn(text)) return emptyList()
        val station = if (legacy) StationSanitizer.cleanLegacy(stationCandidate, *pickupCodes.toTypedArray())
        else StationSanitizer.cleanPrevious(stationCandidate, *pickupCodes.toTypedArray())
        val status = if (pickupCodes.isNotEmpty()) LogisticsStatus.ARRIVED_STATION else logisticsStatus(text)
        // With multiple codes or numbers, the message does not establish individual associations.
        if (pickupCodes.size > 1 || numbers.size > 1) {
            return pickupCodes.map {
                CaptureFields(pickupCode = it, pickupStation = station, status = status)
            } +
                numbers.map { CaptureFields(confirmedCarrierCode = null, trackingNumber = it, status = status) }
        }
        if (pickupCodes.isEmpty() && (numbers.isEmpty() || status == LogisticsStatus.UNKNOWN)) return emptyList()
        return listOf(CaptureFields(
            confirmedCarrierCode = carrier?.name,
            trackingNumber = numbers.singleOrNull(),
            pickupCode = pickupCodes.singleOrNull(),
            pickupStation = station,
            pickupShelf = shelf.find(text)?.groupValues?.get(1),
            status = status,
            nodeDescription = status.label
        ))
    }

    private fun legacyPickupCodes(text: String): List<String> =
        if (pickupContext.containsMatchIn(text)) {
            val pattern = Regex("$TOKEN(?![A-Z0-9*×•_·—-])", RegexOption.IGNORE_CASE)
            legacyCode.findAll(text).flatMap { match ->
                val following = Regex("^(?:[、/,，及和 \\t]+$TOKEN(?![A-Z0-9*×•_·—-])){1,5}", RegexOption.IGNORE_CASE)
                    .find(text.substring(match.range.last + 1))?.value.orEmpty()
                sequenceOf(match.groupValues[1]) + pattern.findAll(following).map { it.value }
            }.mapNotNull(::normalizeCodeToken).distinct().take(12).toList()
        } else emptyList()

    private fun credentialValues(text: String): Set<String> {
        if (!otp.containsMatchIn(text)) return emptySet()
        return clauseBreak.split(text).asSequence().map { it.beforeWarning() }.flatMap { clause ->
            (credentialBinding.findAll(clause) + reverseCredentialBinding.findAll(clause))
                .mapNotNull { normalizeCandidate(it.groupValues[1]) }
        }.toSet()
    }

    private fun pickupCodes(
        text: String, safety: CandidateSafety? = null, checkExtraCodeContext: Boolean = true
    ): List<String> {
        val auth = if (safety == null) legacyAuthentication else authentication
        val bindingClauses = clauseBreak.split(text).map { it.beforeWarning() }
        val allowLockerPassword = locker.containsMatchIn(text) && bindingClauses.none(auth::containsMatchIn)
        val otpCodes = if (safety == null) credentialValues(text) else emptySet()
        val matches = binding.findAll(text).flatMap { match ->
            val label = match.groupValues[1]
            if (lockerLabel.matches(label) && !allowLockerPassword) return@flatMap emptySequence()
            val start = clauseBreak.findAll(text.take(match.range.first)).lastOrNull()?.range?.last?.plus(1) ?: 0
            val end = clauseBreak.find(text, match.range.last + 1)?.range?.first ?: text.length
            val clause = text.substring(start, end).beforeWarning()
            if (match.range.first - start >= clause.length || auth.containsMatchIn(clause)) {
                return@flatMap emptySequence()
            }

            val codes = mutableListOf<String>()
            val group = match.groups[2] ?: match.groups[3]!!
            val candidate = group.value
            val boundEnd = group.range.last + 1
            if (safety != null && label.isEmpty() && '-' in candidate) return@flatMap emptySequence()
            fun safeValue(value: MatchGroup): String? = if (safety == null) normalizeCandidate(value.value)
                else safety.code(value.range.first, value.range.last + 1, value.value)
            if (!CarrierDetector.hasUnclearNumberEnd(text, boundEnd)) {
                safeValue(group)?.let(codes::add)
                var next = match.range.last + 1
                if (label.isNotEmpty()) for (index in 1..5) {
                    val extra = extraCode.matchAt(text, next) ?: break
                    next = extra.range.last + 1
                    val after = text.substring(next).takeWhile { it !in "，,。；;！!？?\r\n" }.beforeWarning()
                    if (CarrierDetector.hasUnclearNumberEnd(text, next) || auth.containsMatchIn(after)) break
                    if (safety != null && checkExtraCodeContext &&
                        (extraCodeUnit.containsMatchIn(after) || extraCodeContact.containsMatchIn(after))) break
                    safeValue(extra.groups[1]!!)?.let(codes::add)
                }
            }
            codes.asSequence().map { (label.isNotEmpty()) to it }
        }.filterNot { (_, code) -> code in otpCodes }
        if (safety == null) return matches.map { it.second }.distinct().take(MAX_CODES).toList()
        val labeled = linkedSetOf<String>()
        val instructed = linkedSetOf<String>()
        for ((hasLabel, code) in matches) {
            if (hasLabel) labeled.add(code) else if (instructed.size < MAX_CODES) instructed.add(code)
            if (labeled.size == MAX_CODES) break
        }
        return labeled.ifEmpty { instructed }.toList()
    }

    private fun String.beforeWarning(): String = warning.find(this)?.let { substring(0, it.range.first) } ?: this

    private fun normalizeCandidate(raw: String): String? {
        val value = raw.trim('【', '】', '[', ']', '「', '」', '(', ')')
        if (value.any(Char::isWhitespace)) {
            return value.filterNot(Char::isWhitespace).takeIf { it.length in 6..8 && it.all(Char::isDigit) }
        }
        return normalizeCode(value)
    }
}
