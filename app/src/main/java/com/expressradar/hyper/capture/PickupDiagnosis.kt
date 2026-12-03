package com.expressradar.hyper.capture

class PickupDiagnosis internal constructor(
    internal val fields: List<CaptureFields>,
    val customRuleNames: List<String>,
    val reason: String?
) {
    data class Entry(val pickupCode: String?, val trackingNumber: String?, val station: String?)

    fun entries(reveal: Boolean = false): List<Entry> = fields.map {
        Entry(
            it.pickupCode?.let { code ->
                if (reveal) code else {
                    val parts = code.split('-')
                    if (parts.size == 3) parts.take(2).joinToString("-") + "-****" else "****"
                }
            },
            it.trackingNumber?.let { number -> if (reveal) number else "****" },
            it.pickupStation?.let { station -> if (reveal) station else "***" }
        )
    }
}
