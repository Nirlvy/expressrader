package com.expressradar.hyper

import com.expressradar.hyper.tracking.WebAccount

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.expressradar.hyper.capture.CustomPickupRule
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.ExpressDatabase
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.local.UserPrefsRepository
import com.expressradar.hyper.data.local.expressPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.TimeUnit

class RetiredPeriodicFixture(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = Result.success()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class V6UpgradeTest {
    private val marker = booleanPreferencesKey("v6_upgrade_done")

    @Test fun processStartupCancelsOldPeriodicWorkBeforeMarkingAndDoesNotRecreateIt() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ExpressRadarApp
        val work = try {
            WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
            WorkManager.getInstance(app)
        }
        val name = "tracking-periodic"
        val old = PeriodicWorkRequestBuilder<RetiredPeriodicFixture>(15, TimeUnit.MINUTES)
            .setInitialDelay(15, TimeUnit.MINUTES).build()
        work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, old).result.get(10, TimeUnit.SECONDS)
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(old.id).get(10, TimeUnit.SECONDS)?.state)
        app.expressPreferences.edit { it.remove(marker) }
        app.onCreate()
        withTimeout(10_000) { app.expressPreferences.data.first { it[marker] == true } }
        assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(old.id).get(10, TimeUnit.SECONDS)?.state)

        // Exercise a subsequent startup and both foreground refresh paths.
        app.onCreate()
        app.container.refreshOnResume()
        app.container.refreshFromHome()
        delay(200)
        val remaining = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
        assertTrue(remaining.all { it.id == old.id && it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    @Config(application = Application::class)
    fun preferenceUpgradeRemovesOnlyRetiredKeysAndIsIdempotent() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = app.expressPreferences
        val prefs = UserPrefsRepository(app)
        val rule = CustomPickupRule(name = "示例", keyword = "快件", codePrefix = "取件凭证")
        prefs.set(CaptureSwitch.HISTORY_SMS, true)
        prefs.set(CaptureSwitch.REALTIME_SMS, true)
        prefs.setSmsHistoryDays(14)
        prefs.setPhone("0051")
        prefs.editCustomRules { listOf(rule) }
        val session = longPreferencesKey("cookie_session_version")
        val retired = mutablePreferencesOf(
            booleanPreferencesKey("kuaidi_cookie_saved") to true,
            booleanPreferencesKey("cookie_needs_verification") to true,
            stringPreferencesKey("cookie_verification_parcel_id") to "existing",
            longPreferencesKey("cookie_retry_at") to 25L,
            longPreferencesKey("cookie_quota_hour") to 2L,
            intPreferencesKey("cookie_quota_count") to 10,
            longPreferencesKey("cookie_parcel.first") to 11L,
            longPreferencesKey("cookie_parcel.second") to 12L
        ).asMap()
        store.edit {
            it.remove(marker)
            it[session] = 17L
            it[booleanPreferencesKey("cainiao_cookie_saved")] = true
            it[booleanPreferencesKey("cainiao_cookie_needs_verification")] = true
        }
        val expected = store.data.first().asMap().mapKeys { it.key.name } + (marker.name to true)
        store.edit {
            for ((key, value) in retired) {
                @Suppress("UNCHECKED_CAST")
                it[key as Preferences.Key<Any>] = value
            }
        }
        val before = prefs.current()
        val oldDatabase = Room.databaseBuilder(app, ExpressDatabase::class.java, "v6-existing-v2.db").build()
        try {
            V3MigrationFixture.seed(oldDatabase.openHelper.writableDatabase)
            val history = ExpressRepository(oldDatabase).snapshot()
            val captures = oldDatabase.parcels().eventCount()
            repeat(2) { prefs.completeV6Upgrade() }
            assertEquals(history, ExpressRepository(oldDatabase).snapshot())
            assertEquals(captures, oldDatabase.parcels().eventCount())
        } finally {
            oldDatabase.close()
        }
        assertEquals(expected, store.data.first().asMap().mapKeys { it.key.name })
        assertEquals(before, prefs.current())
        assertTrue(before.cainiaoCookieSaved)
        assertTrue(before.cainiaoNeedsVerification)
        assertEquals(17L, before.cookieSessionVersion)
        assertEquals(14, before.smsHistoryDays)
        assertEquals("0051", before.phoneLastFour)
        assertEquals(listOf(rule), before.customRules)
    }

    @Test
    @Config(application = Application::class)
    fun lateAccountCallbacksCannotRestoreClearedSessionOrInvalidateNewLogin() = runBlocking {
        val prefs = UserPrefsRepository(RuntimeEnvironment.getApplication())
        val account = WebAccount.CAINIAO
        val opened = prefs.current()
        prefs.clearWebAccounts()
        assertFalse(prefs.setWebAccountSaved(account, opened.cookieSessionVersion, opened.cainiaoAccountGeneration))
        assertFalse(prefs.current().cainiaoCookieSaved)
        val current = prefs.current()
        assertTrue(prefs.setWebAccountSaved(account, current.cookieSessionVersion, current.cainiaoAccountGeneration))
        prefs.markWebAccountLoggedOut(account, opened.cookieSessionVersion, opened.cainiaoAccountGeneration)
        assertFalse(prefs.current().cainiaoNeedsVerification)
        val generation = requireNotNull(
            prefs.markWebAccountLoggedOut(account, current.cookieSessionVersion, current.cainiaoAccountGeneration)
        )
        assertTrue(prefs.current().cainiaoNeedsVerification)
        assertFalse(prefs.setWebAccountSaved(account, current.cookieSessionVersion, current.cainiaoAccountGeneration))
        assertTrue(prefs.setWebAccountSaved(account, current.cookieSessionVersion, generation))
        assertFalse(prefs.current().cainiaoNeedsVerification)
    }
}
