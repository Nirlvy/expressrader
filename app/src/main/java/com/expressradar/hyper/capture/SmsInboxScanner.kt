package com.expressradar.hyper.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.database.sqlite.SQLiteException
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.UserPreferences
import com.expressradar.hyper.data.local.smsHistoryCutoff
import com.expressradar.hyper.radar
import com.expressradar.hyper.tracking.SingleFlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface ScanResult {
    data class Done(val searched: Int, val matched: Int, val newEvents: Int, val insertedParcels: Int, val limited: Boolean, val updatedParcels: Int = 0) : ScanResult
    data object Disabled : ScanResult
    data object NoPermission : ScanResult
    data object Unavailable : ScanResult
}

class SmsInboxScanner(
    private val context: Context,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val running = SingleFlight<Pair<Int, ScanResult>>()

    suspend fun scan(): ScanResult {
        val prefs = context.radar.prefs
        while (true) {
            val (days, result) = running.run {
                withContext(Dispatchers.IO) {
                    val settings = prefs.current()
                    settings.smsHistoryDays to scanWindow(settings)
                }
            }
            if (days == prefs.current().smsHistoryDays) return result
        }
    }

    private suspend fun scanWindow(settings: UserPreferences): ScanResult {
        val radar = context.radar
        fun hasPermission() = context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        var prefs = settings
        if (!prefs.enabled(CaptureSwitch.HISTORY_SMS)) return ScanResult.Disabled
        if (!hasPermission()) return ScanResult.NoPermission
        val inbox = Telephony.Sms.Inbox.CONTENT_URI
        val scannedAt = now()
        val cutoff = smsHistoryCutoff(settings.smsHistoryDays, scannedAt)
        val columns = arrayOf("address", "body", "date", "date_sent")
        return try {
            context.contentResolver.query(inbox, columns, "date >= ?", arrayOf(cutoff.toString()), "date DESC")?.use { rows ->
                var total = 0
                val inserted = mutableSetOf<String>()
                val updated = mutableSetOf<String>()
                var searched = 0
                var matched = 0
                while (searched < 2000 && rows.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    if (searched % 20 == 0) {
                        prefs = radar.prefs.current()
                        if (!prefs.enabled(CaptureSwitch.HISTORY_SMS)) return ScanResult.Disabled
                        if (!hasPermission()) return ScanResult.NoPermission
                        if (prefs.smsHistoryDays != settings.smsHistoryDays) break
                    }
                    val displayTime = rows.getLong(2).takeIf { it > 0 } ?: rows.getLong(3)
                    val legacyKeyTime = rows.getLong(3).takeIf { it > 0 } ?: rows.getLong(2)
                    val observations = smsObservations(
                        rows.getString(0).orEmpty(), rows.getString(1).orEmpty(), eventAt = displayTime,
                        customRules = prefs.customRules, sourceKeyAt = legacyKeyTime,
                        receivedAt = minOf(displayTime, scannedAt), fromHistory = true
                    )
                    if (observations.isNotEmpty()) {
                        matched++
                        val outcome = radar.repository.captureOutcome(observations) {
                            val currentPrefs = radar.prefs.current()
                            hasPermission() && currentPrefs.enabled(CaptureSwitch.HISTORY_SMS) &&
                                displayTime >= smsHistoryCutoff(currentPrefs.smsHistoryDays, scannedAt)
                        }
                        total += outcome.events
                        inserted += outcome.insertedParcelIds
                        updated += outcome.updatedParcelIds
                    }
                    searched++
                }
                ScanResult.Done(searched, matched, total, inserted.size, searched == 2000,
                    updated.count { it !in inserted })
            } ?: ScanResult.Unavailable
        } catch (_: SecurityException) {
            ScanResult.NoPermission
        } catch (_: SQLiteException) {
            ScanResult.Unavailable
        } catch (_: IllegalArgumentException) {
            ScanResult.Unavailable
        }
    }
}
