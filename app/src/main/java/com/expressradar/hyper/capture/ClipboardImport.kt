package com.expressradar.hyper.capture

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager

internal sealed interface ClipboardText {
    data class Ready(val text: String) : ClipboardText
    data object Empty : ClipboardText
    data object Unsupported : ClipboardText
    data object Unavailable : ClipboardText
}

internal fun clipboardText(clip: ClipData?): ClipboardText {
    val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return ClipboardText.Empty
    if (item.uri != null || item.intent != null) return ClipboardText.Unsupported
    val value = item.text ?: return ClipboardText.Empty
    val text = value.subSequence(0, minOf(value.length, SmsPickupParser.MAX_TEXT + 1)).toString()
    return if (text.isBlank()) ClipboardText.Empty else ClipboardText.Ready(text)
}

internal class ClipboardImportSession {
    private val seen = mutableSetOf<Long>()

    fun readExplicit(clipboard: ClipboardManager): ClipboardText = try {
        val clip = clipboard.primaryClip
        clipboardText(clip).also {
            if (it is ClipboardText.Ready) clip?.description?.eligibleTimestamp()?.let(seen::add)
        }
    } catch (_: SecurityException) {
        ClipboardText.Unavailable
    }

    fun detect(
        enabled: Boolean, homeUnlocked: Boolean, focused: Boolean,
        customRules: List<CustomPickupRule> = emptyList(),
        description: () -> ClipDescription?, read: () -> ClipData?
    ): List<CaptureFields> {
        if (!enabled || !homeUnlocked || !focused) return emptyList()
        return try {
            val id = description()?.eligibleTimestamp() ?: return emptyList()
            if (id in seen) return emptyList()
            val clip = read()
            if (clip?.description?.eligibleTimestamp() != id) return emptyList()
            val text = clipboardText(clip) as? ClipboardText.Ready ?: return emptyList()
            seen.add(id)
            SmsPickupParser.parseAutomaticImport(text.text, customRules)
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    private fun ClipDescription.eligibleTimestamp(): Long? =
        timestamp.takeIf { it > 0 && extras?.getBoolean("android.content.extra.IS_SENSITIVE") != true }
}
