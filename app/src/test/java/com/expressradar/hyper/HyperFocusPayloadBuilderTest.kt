package com.expressradar.hyper

import com.expressradar.hyper.notification.HyperFocusPayloadBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HyperFocusPayloadBuilderTest {
    @Test fun usesOs3TemplateAndPrivacySafeSummary() {
        val result = HyperFocusPayloadBuilder.build("包裹待取件", "到速递雷达查看")
        val v2 = Json.parseToJsonElement(result).jsonObject.getValue("param_v2").jsonObject
        val island = v2.getValue("param_island").jsonObject
        assertNull(v2["island"])
        assertTrue(island.getValue("bigIslandArea").jsonObject.containsKey("imageTextInfoLeft"))
        assertTrue(island.getValue("smallIslandArea").jsonObject.containsKey("picInfo"))
        assertEquals("包裹待取件", v2.getValue("aodTitle").jsonPrimitive.content)
    }

    @Test fun trimsUtf8AndJsonEscapesAtByteBoundary() {
        val status = "📦包裹动态".repeat(200)
        for (pattern in listOf("菜鸟", "🚚驿站", "\n\t\u0001\"\\")) {
            val input = pattern.repeat(5000)
            val result = HyperFocusPayloadBuilder.build(status, input, "x".repeat(3500))
            val length = result.encodeToByteArray().size
            assertTrue("bytes=$length", length in 3066..3072)
            val content = Json.parseToJsonElement(result).jsonObject.getValue("param_v2").jsonObject
                .getValue("baseInfo").jsonObject.getValue("content").jsonPrimitive.content
            assertTrue(input.startsWith(content))
            assertFalse(content.last().isHighSurrogate())
        }
    }

    @Test fun measuresTheFinalSerializedPayloadAt3071_3072And3073Bytes() {
        val seed = "中文📦\n\u0001\"\\"
        val build: (String) -> String = { HyperFocusPayloadBuilder.build("包裹动态📦", it) }
        val baseline = build(seed).encodeToByteArray().size
        for (requested in 3071..3073) {
            val body = seed + "a".repeat(requested - baseline)
            val payload = build(body)
            assertEquals(minOf(requested, 3072), payload.encodeToByteArray().size)
            val v2 = Json.parseToJsonElement(payload).jsonObject.getValue("param_v2").jsonObject
            assertEquals(if (requested == 3073) body.dropLast(1) else body,
                v2.getValue("baseInfo").jsonObject.getValue("content").jsonPrimitive.content)
            assertNull(v2["progressInfo"])
        }
    }
}
