package com.expressradar.hyper.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.expressradar.hyper.capture.CustomPickupRule
import com.expressradar.hyper.capture.CustomPickupRuleCodec
import com.expressradar.hyper.tracking.WebAccount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

internal val Context.expressPreferences by preferencesDataStore(name = "express_preferences")

const val DEFAULT_SMS_HISTORY_DAYS = 2
val SMS_HISTORY_DAY_OPTIONS = listOf(1, 2, 3, 7, 14, 30)
internal val SMS_HISTORY_DAYS = intPreferencesKey("sms_history_days")
internal fun smsHistoryCutoff(days: Int, now: Long = System.currentTimeMillis()): Long =
    now - days.toLong() * 86_400_000L

enum class CaptureSwitch(val key: String) {
    REALTIME_SMS("realtime_sms"), HISTORY_SMS("history_sms"), NOTIFICATIONS("capture_notifications"),
    ACCESSIBILITY("capture_accessibility"), CLIPBOARD_AUTO("clipboard_auto"),
    POST_NOTICES("post_notices"), FOCUS("miui_focus")
}

data class UserPreferences(
    val enabled: Set<CaptureSwitch> = setOf(CaptureSwitch.POST_NOTICES),
    val phoneLastFour: String = "",
    val cainiaoCookieSaved: Boolean = false,
    val cainiaoNeedsVerification: Boolean = false,
    val cookieSessionVersion: Long = 0,
    val customRules: List<CustomPickupRule> = emptyList(),
    val smsHistoryDays: Int = DEFAULT_SMS_HISTORY_DAYS,
    val cainiaoAccountGeneration: Long = 0L
) {
    fun enabled(switch: CaptureSwitch) = switch in enabled

    internal fun webAccount(account: WebAccount): WebAccountPreferences = when (account) {
        WebAccount.CAINIAO -> WebAccountPreferences(cainiaoCookieSaved, cainiaoNeedsVerification, cainiaoAccountGeneration)
    }
}

internal data class WebAccountPreferences(val saved: Boolean, val needsVerification: Boolean, val generation: Long) {
    val isVerified: Boolean get() = saved && !needsVerification
}

private class WebAccountKeys(account: WebAccount) {
    private val prefix = account.name.lowercase()
    val saved = booleanPreferencesKey("${prefix}_cookie_saved")
    val needsVerification = booleanPreferencesKey("${prefix}_cookie_needs_verification")
    val generation = longPreferencesKey("${prefix}_account_generation")
}

class UserPrefsRepository internal constructor(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.expressPreferences)

    val flow = store.data.map(::read)
    suspend fun current() = flow.first()

    private fun read(prefs: Preferences): UserPreferences {
        val cainiao = readWebAccount(prefs, WebAccount.CAINIAO)
        return UserPreferences(
            enabled = CaptureSwitch.entries.filter {
                prefs[booleanPreferencesKey(it.key)] ?: (it == CaptureSwitch.POST_NOTICES)
            }.toSet(),
            phoneLastFour = prefs[PHONE].orEmpty(),
            cainiaoCookieSaved = cainiao.saved,
            cainiaoNeedsVerification = cainiao.needsVerification,
            cookieSessionVersion = prefs[SESSION] ?: 0L,
            customRules = CustomPickupRuleCodec.decode(prefs[CUSTOM_PICKUP_RULES]),
            smsHistoryDays = prefs[SMS_HISTORY_DAYS]?.takeIf(SMS_HISTORY_DAY_OPTIONS::contains)
                ?: DEFAULT_SMS_HISTORY_DAYS,
            cainiaoAccountGeneration = cainiao.generation
        )
    }

    private fun readWebAccount(prefs: Preferences, account: WebAccount): WebAccountPreferences {
        val keys = WEB_ACCOUNTS.getValue(account)
        return WebAccountPreferences(prefs[keys.saved] ?: false, prefs[keys.needsVerification] ?: false,
            prefs[keys.generation] ?: 0L)
    }

    suspend fun editCustomRules(change: (List<CustomPickupRule>) -> List<CustomPickupRule>) {
        store.edit { prefs ->
            val rules = CustomPickupRuleCodec.decode(prefs[CUSTOM_PICKUP_RULES])
            prefs[CUSTOM_PICKUP_RULES] = CustomPickupRuleCodec.encode(change(rules))
        }
    }

    suspend fun set(switch: CaptureSwitch, value: Boolean) {
        store.edit { it[booleanPreferencesKey(switch.key)] = value }
    }

    suspend fun setSmsHistoryDays(days: Int) {
        require(days in SMS_HISTORY_DAY_OPTIONS)
        store.edit { it[SMS_HISTORY_DAYS] = days }
    }

    suspend fun setPhone(value: String) {
        require(value.isEmpty() || Regex("[0-9]{4}").matches(value))
        store.edit { it[PHONE] = value }
    }

    internal suspend fun completeV3Upgrade(deduplicate: suspend () -> Unit) {
        val done = booleanPreferencesKey("v3_upgrade_done")
        if (store.data.first()[done] == true) return
        deduplicate()
        store.edit { prefs ->
            prefs.asMap().keys.filter {
                it.name == "tracking_source" || it.name == "tracking_allowed_parcels" || it.name.startsWith("lookup.")
            }.forEach { prefs.remove(it) }
            prefs[done] = true
        }
    }

    internal suspend fun completeV6Upgrade() {
        store.edit { prefs ->
            if (prefs[V6_DONE] == true) return@edit
            prefs.asMap().keys.filter {
                it.name in retiredTrackingKeys || it.name.startsWith("cookie_parcel.")
            }.forEach { prefs.remove(it) }
            prefs[V6_DONE] = true
        }
    }

    internal suspend fun completeV8Upgrade() {
        store.edit { prefs ->
            prefs.asMap().keys.filter { it.name in retiredV8AccountKeys }.forEach { prefs.remove(it) }
        }
    }

    internal suspend fun completeV8LedgerUpgrade(deduplicate: suspend () -> Unit) {
        val done = booleanPreferencesKey("v8_ledger_upgrade_done")
        if (store.data.first()[done] == true) return
        deduplicate()
        store.edit { it[done] = true }
    }

    internal suspend fun setWebAccountSaved(
        account: WebAccount, expectedSessionVersion: Long, expectedAccountGen: Long
    ): Boolean {
        val keys = WEB_ACCOUNTS.getValue(account)
        var confirmed = false
        store.edit { prefs ->
            if ((prefs[SESSION] ?: 0L) != expectedSessionVersion ||
                (prefs[keys.generation] ?: 0L) != expectedAccountGen) return@edit
            prefs[keys.saved] = true
            prefs.remove(keys.needsVerification)
            confirmed = true
        }
        return confirmed
    }

    internal suspend fun markWebAccountLoggedOut(account: WebAccount, sessionVersion: Long, accountGen: Long): Long? {
        val keys = WEB_ACCOUNTS.getValue(account)
        var updatedGeneration: Long? = null
        store.edit { prefs ->
            if ((prefs[SESSION] ?: 0L) != sessionVersion || (prefs[keys.generation] ?: 0L) != accountGen) return@edit
            prefs[keys.needsVerification] = true
            prefs[keys.generation] = accountGen + 1
            updatedGeneration = accountGen + 1
        }
        return updatedGeneration
    }

    suspend fun clearWebAccounts() {
        store.edit { prefs ->
            prefs[SESSION] = (prefs[SESSION] ?: 0L) + 1
            WEB_ACCOUNTS.values.forEach { keys ->
                prefs.remove(keys.saved)
                prefs.remove(keys.needsVerification)
            }
        }
    }

    private companion object {
        val retiredV8AccountKeys = setOf(
            "jd_cookie_saved", "jd_cookie_needs_verification", "jd_account_generation",
            "pdd_cookie_saved", "pdd_cookie_needs_verification", "pdd_account_generation"
        )
        val V6_DONE = booleanPreferencesKey("v6_upgrade_done")
        val retiredTrackingKeys = setOf(
            "kuaidi_cookie_saved", "cookie_needs_verification", "cookie_verification_parcel_id",
            "cookie_retry_at", "cookie_quota_hour", "cookie_quota_count"
        )
        val PHONE = stringPreferencesKey("phone_last_four")
        val WEB_ACCOUNTS = WebAccount.entries.associateWith(::WebAccountKeys)
        val SESSION = longPreferencesKey("cookie_session_version")
    }
}

internal val CUSTOM_PICKUP_RULES = stringPreferencesKey("custom_pickup_rules")
