package com.expressradar.hyper.notification

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

object HyperFocusPayloadBuilder {
    const val MAX_BYTES = 3072
    const val EXTRA = "miui.focus.param"
    const val ICON = "miui.focus.pic_parcel"

    fun build(status: String, detail: String?, business: String = "express"): String {
        val safeStatus = status.ifBlank { "包裹动态" }.codePoints().limit(24).toArray()
            .let { String(it, 0, it.size) }
        val safeBusiness = business.takeIf { Regex("[A-Za-z0-9_]{1,40}").matches(it) } ?: "express"
        val points = detail.orEmpty().codePoints().limit(MAX_BYTES.toLong()).toArray()
        fun encode(length: Int): String = buildJsonObject {
            putJsonObject("param_v2") {
                put("protocol", 1)
                put("business", safeBusiness)
                put("enableFloat", false)
                put("islandFirstFloat", false)
                put("updatable", true)
                put("ticker", safeStatus)
                put("aodTitle", safeStatus)
                putJsonObject("param_island") {
                    put("islandProperty", 1)
                    putJsonObject("bigIslandArea") {
                        putJsonObject("imageTextInfoLeft") {
                            put("type", 1)
                            putJsonObject("picInfo") { put("type", 1); put("pic", ICON) }
                            putJsonObject("textInfo") { put("frontTitle", safeStatus) }
                        }
                    }
                    putJsonObject("smallIslandArea") {
                        put("type", 1)
                        putJsonObject("picInfo") { put("type", 1); put("pic", ICON) }
                    }
                }
                putJsonObject("baseInfo") {
                    put("type", 2)
                    put("title", safeStatus)
                    if (length > 0) put("content", String(points, 0, length))
                }
            }
        }.toString()
        var low = 0
        var high = points.size
        while (low < high) {
            val candidate = (low + high + 1) / 2
            if (encode(candidate).encodeToByteArray().size <= MAX_BYTES) low = candidate else high = candidate - 1
        }
        return encode(low).also { check(it.encodeToByteArray().size <= MAX_BYTES) }
    }
}
