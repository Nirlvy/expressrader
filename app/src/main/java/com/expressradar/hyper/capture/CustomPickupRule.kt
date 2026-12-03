package com.expressradar.hyper.capture

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.UUID

@Serializable
data class CustomPickupRule(
    @Required val id: String = UUID.randomUUID().toString(),
    val name: String,
    val keyword: String,
    val codePrefix: String,
    val codeSuffix: String = "",
    val stationPrefix: String = "",
    val stationSuffix: String = "",
    val enabled: Boolean = true
) {
    internal data class Template(
        val keyword: String, val codePrefix: String, val codeSuffix: String,
        val stationPrefix: String, val stationSuffix: String
    )

    internal val template: Template? by lazy {
        if (!valid()) null else Template(
            normalizeRuleLiteral(keyword), normalizeRuleLiteral(codePrefix), normalizeRuleLiteral(codeSuffix),
            normalizeRuleLiteral(stationPrefix), normalizeRuleLiteral(stationSuffix)
        )
    }

    fun valid(): Boolean =
        id.length <= 40 && runCatching { UUID.fromString(id).toString().equals(id, true) }.getOrDefault(false) &&
            name.validLiteral(32, required = true) &&
            keyword.validLiteral(40, required = true) &&
            codePrefix.validLiteral(32, required = true) &&
            codeSuffix.validLiteral(20) &&
            stationPrefix.validLiteral(32) &&
            stationSuffix.validLiteral(20) &&
            (stationSuffix.isEmpty() || stationPrefix.isNotEmpty())

    private fun String.validLiteral(limit: Int, required: Boolean = false): Boolean {
        val normalized = normalizeRuleLiteral(this)
        return length <= limit && normalized.length <= limit &&
            (isEmpty() && !required || normalized.isNotBlank()) &&
            none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
            Charsets.UTF_8.newEncoder().canEncode(this)
    }
}

internal fun normalizeRuleLiteral(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)

internal object CustomPickupRuleCodec {
    const val MAX_RULES = 20
    const val MAX_BYTES = 16_384
    private const val SCHEMA_VERSION = 1
    private val json = Json { encodeDefaults = true }

    @Serializable
    private data class Config(val schemaVersion: Int, val rules: List<CustomPickupRule>)

    fun encode(rules: List<CustomPickupRule>): String {
        require(valid(rules))
        return json.encodeToString(Config(SCHEMA_VERSION, rules)).also { require(withinByteLimit(it)) }
    }

    fun decode(stored: String?): List<CustomPickupRule> {
        if (stored == null || !withinByteLimit(stored)) return emptyList()
        val config = runCatching { json.decodeFromString<Config>(stored) }.getOrNull() ?: return emptyList()
        return if (config.schemaVersion == SCHEMA_VERSION && valid(config.rules)) config.rules else emptyList()
    }

    internal fun withinByteLimit(value: String): Boolean =
        value.length <= MAX_BYTES && value.encodeToByteArray().size <= MAX_BYTES

    private fun valid(rules: List<CustomPickupRule>): Boolean =
        rules.size <= MAX_RULES && rules.all(CustomPickupRule::valid) &&
            rules.map { it.id.lowercase() }.toSet().size == rules.size
}
