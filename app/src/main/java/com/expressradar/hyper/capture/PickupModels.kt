package com.expressradar.hyper.capture

import com.expressradar.hyper.data.local.LogisticsStatus
import java.nio.ByteBuffer
import java.security.MessageDigest

// Marks a local cut when independently bounded text fragments are joined.
internal const val TRUNCATED_TEXT_BOUNDARY = '\uFFFC'

internal fun String.takeCaptureFragment(limit: Int): String =
    if (length > limit) take(limit) + TRUNCATED_TEXT_BOUNDARY else this

data class CaptureFields(
    val title: String? = null,
    val confirmedCarrierCode: String? = null,
    val trackingNumber: String? = null,
    val pickupCode: String? = null,
    val pickupStation: String? = null,
    val pickupShelf: String? = null,
    val status: LogisticsStatus = LogisticsStatus.UNKNOWN,
    val nodeDescription: String? = null,
    val nodeCity: String? = null,
    val sourceAppPackage: String? = null
) {
    fun fingerprint(): String = fingerprintOf(
        title, confirmedCarrierCode, trackingNumber, pickupCode, pickupStation, pickupShelf,
        status.name, nodeDescription, nodeCity
    )
}

// Length delimiters distinguish missing fields and prevent ambiguous concatenation.
fun fingerprintOf(vararg fields: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field?.encodeToByteArray()
        digest.update(ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
        if (bytes != null) digest.update(bytes)
    }
    val bytes = digest.digest()
    val hex = "0123456789abcdef"
    return buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0x0f])
        }
    }
}

fun logisticsStatus(text: String): LogisticsStatus = when {
    listOf("物流异常", "派送异常", "退回", "拒收", "运输异常").any { it in text } -> LogisticsStatus.EXCEPTION
    listOf("驿站签收", "代收点签收", "待取件", "已入柜", "已到驿站", "已存入", "已放入", "代收").any { it in text } ->
        LogisticsStatus.ARRIVED_STATION
    listOf("已签收", "已妥投", "本人签收").any { it in text } -> LogisticsStatus.SIGNED
    listOf("派送中", "正在派送", "开始派送", "正在配送", "配送中").any { it in text } -> LogisticsStatus.DELIVERING
    listOf("运输中", "转运", "分拨", "已到达", "已发出", "已发往", "已离开", "中转").any { it in text } ->
        LogisticsStatus.IN_TRANSIT
    listOf("已揽收", "已揽件", "已收件").any { it in text } -> LogisticsStatus.COLLECTED
    else -> LogisticsStatus.UNKNOWN
}
