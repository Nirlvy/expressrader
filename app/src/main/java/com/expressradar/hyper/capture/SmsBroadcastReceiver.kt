package com.expressradar.hyper.capture

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.radar
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun smsObservations(
    address: String, body: String, eventAt: Long, wasTruncated: Boolean = false,
    customRules: List<CustomPickupRule> = emptyList(),
    sourceKeyAt: Long = eventAt,
    receivedAt: Long = System.currentTimeMillis(),
    fromHistory: Boolean = false
): List<Observation> {
    val bounded = body.take(SmsPickupParser.MAX_TEXT)
    val version = fingerprintOf(bounded.trim())
    val truncated = wasTruncated || body.length > bounded.length
    val fields = SmsPickupParser.parse(bounded, truncated, customRules)
    if (fields.isEmpty()) return emptyList()
    val messageFingerprint = fingerprintOf("sms-message-v2", version)
    val legacy = listOf(messageFingerprint) +
        (SmsPickupParser.parseLegacySms(bounded, truncated) + SmsPickupParser.parsePreviousSms(bounded, truncated))
            .distinct().map { fingerprintOf(version, it.fingerprint()) }
    return fields.mapIndexed { index, it ->
        Observation(SourceType.SMS, "$address:$sourceKeyAt", it, eventAt, receivedAt,
            if (index == 0) messageFingerprint else fingerprintOf(version, it.fingerprint()), legacy,
            smsInboxSourceKey = "$address:$eventAt".takeIf { fromHistory })
    }
}

class SmsBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION ||
            context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED
        ) return
        val pending = goAsync()
        val radar = context.radar
        radar.scope.launch {
            try {
                withTimeoutOrNull(7500) {
                    val prefs = radar.prefs.current()
                    if (!prefs.enabled(CaptureSwitch.REALTIME_SMS)) return@withTimeoutOrNull
                    radar.prepareDatabase()
                    val segments = Telephony.Sms.Intents.getMessagesFromIntent(intent).filterNotNull()
                    for ((identity, messages) in segments.groupBy { it.originatingAddress.orEmpty() to it.timestampMillis }) {
                        val body = messages.take(16).joinToString("") { it.messageBody.orEmpty() }
                        radar.repository.capture(smsObservations(
                            identity.first, body, identity.second, messages.size > 16, prefs.customRules
                        )) { radar.prefs.current().enabled(CaptureSwitch.REALTIME_SMS) }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
