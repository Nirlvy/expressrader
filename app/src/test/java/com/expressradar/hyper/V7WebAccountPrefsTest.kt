package com.expressradar.hyper

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.expressradar.hyper.data.local.UserPrefsRepository
import com.expressradar.hyper.data.local.WebAccountPreferences
import com.expressradar.hyper.tracking.WebAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class V7WebAccountPrefsTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy {
        PreferenceDataStoreFactory.create(scope = storeScope) {
            temporaryFolder.root.resolve("accounts.preferences_pb")
        }
    }

    @After fun closeStore() { storeScope.cancel() }

    @Test fun v6SavedCainiaoSessionKeepsItsKeys() = checkLegacyPreferences(false)

    @Test fun v6PendingVerificationStaysPendingAfterUpgrade() = checkLegacyPreferences(true)

    private fun checkLegacyPreferences(needsVerification: Boolean) = runBlocking {
        val savedKey = booleanPreferencesKey("cainiao_cookie_saved")
        val verifyKey = booleanPreferencesKey("cainiao_cookie_needs_verification")
        val versionKey = longPreferencesKey("cookie_session_version")
        store.edit {
            it[savedKey] = true
            if (needsVerification) it[verifyKey] = true
            it[versionKey] = 11L
            it[booleanPreferencesKey("v6_upgrade_done")] = true
        }
        val legacy = store.data.first()
        val prefs = UserPrefsRepository(store)
        prefs.completeV6Upgrade()
        val loaded = prefs.current()
        assertEquals(legacy, store.data.first())
        assertEquals(11L, loaded.cookieSessionVersion)
        assertEquals(WebAccountPreferences(true, needsVerification, 0L), loaded.webAccount(WebAccount.CAINIAO))
    }

    @Test fun v8RemovesOnlySixExactKeysAndKeepsCainiaoSessionAndSmsRules() = runBlocking {
        val oldBooleanKeys = listOf("jd_cookie_saved", "jd_cookie_needs_verification",
            "pdd_cookie_saved", "pdd_cookie_needs_verification").map(::booleanPreferencesKey)
        val oldGenerationKeys = listOf("jd_account_generation", "pdd_account_generation").map(::longPreferencesKey)
        val history = intPreferencesKey("sms_history_days")
        val rules = stringPreferencesKey("custom_pickup_rules")
        val unrelated = booleanPreferencesKey("jd_cookie_saved_backup")
        store.edit { settings ->
            oldBooleanKeys.forEach { settings[it] = true }
            oldGenerationKeys.forEach { settings[it] = 99L }
            settings[booleanPreferencesKey("cainiao_cookie_saved")] = true
            settings[booleanPreferencesKey("cainiao_cookie_needs_verification")] = true
            settings[longPreferencesKey("cainiao_account_generation")] = 17L
            settings[longPreferencesKey("cookie_session_version")] = 23L
            settings[history] = 14
            settings[rules] = "[]"
            settings[unrelated] = true
        }
        val before = store.data.first().asMap()
        val prefs = UserPrefsRepository(store)
        prefs.completeV8Upgrade()
        prefs.completeV8Upgrade()
        val removedNames = (oldBooleanKeys.map { it.name } + oldGenerationKeys.map { it.name }).toSet()
        assertEquals(before.filterKeys { it.name !in removedNames }, store.data.first().asMap())
        assertEquals(WebAccountPreferences(true, true, 17L), prefs.current().webAccount(WebAccount.CAINIAO))
        assertEquals(23L, prefs.current().cookieSessionVersion)
    }

    @Test fun accountInvalidationAndGlobalClearRejectOldCallbacksAtTheirOwnBoundaries() = runBlocking {
        val prefs = UserPrefsRepository(store)
        val initial = prefs.current()
        val session = initial.cookieSessionVersion
        val cainiao = WebAccount.CAINIAO
        val generation = initial.webAccount(cainiao).generation
        assertFalse(initial.cainiaoCookieSaved)
        for (account in WebAccount.entries) {
            assertTrue(prefs.setWebAccountSaved(account, session, initial.webAccount(account).generation))
        }
        val ready = CompletableDeferred<Unit>()
        val releaseLateSave = CompletableDeferred<Unit>()
        val lateSave = async {
            ready.complete(Unit)
            releaseLateSave.await()
            prefs.setWebAccountSaved(cainiao, session, generation)
        }
        ready.await()
        val reLoginGeneration = requireNotNull(prefs.markWebAccountLoggedOut(cainiao, session, generation))
        assertEquals(generation + 1, reLoginGeneration)
        releaseLateSave.complete(Unit)
        assertFalse(lateSave.await())
        val invalidated = prefs.current()
        assertEquals(WebAccountPreferences(true, true, reLoginGeneration), invalidated.webAccount(cainiao))
        assertNull(prefs.markWebAccountLoggedOut(cainiao, session, generation))
        assertTrue(prefs.setWebAccountSaved(cainiao, session, reLoginGeneration))
        assertTrue(prefs.setWebAccountSaved(cainiao, session, reLoginGeneration)) // Already persisted is confirmed.
        val beforeClear = prefs.current()
        prefs.clearWebAccounts()
        val cleared = prefs.current()
        assertEquals(session + 1L, cleared.cookieSessionVersion)
        for (account in WebAccount.entries) {
            val old = beforeClear.webAccount(account)
            assertFalse(prefs.setWebAccountSaved(account, session, old.generation))
            assertNull(prefs.markWebAccountLoggedOut(account, session, old.generation))
            assertEquals(WebAccountPreferences(false, false, old.generation), prefs.current().webAccount(account))
        }
    }
}
