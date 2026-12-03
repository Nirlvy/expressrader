package com.expressradar.hyper

import android.app.Application
import android.content.Context
import android.util.Log
import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import androidx.room.Room
import androidx.work.WorkManager
import androidx.work.await
import com.expressradar.hyper.capture.ClipboardImportSession
import com.expressradar.hyper.capture.NotificationInstances
import com.expressradar.hyper.capture.NotificationSessionStore
import com.expressradar.hyper.capture.ScanResult
import com.expressradar.hyper.capture.SmsInboxScanner
import com.expressradar.hyper.data.local.MIGRATION_1_2
import com.expressradar.hyper.data.local.MIGRATION_2_3
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.ExpressDatabase
import com.expressradar.hyper.data.local.UserPrefsRepository
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.notification.HyperFocusNotificationManager
import kotlinx.coroutines.async
import com.expressradar.hyper.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ExpressRadarApp : Application() {
    private val upgradeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val container by lazy { RadarContainer(this) }

    override fun onCreate() {
        super.onCreate()
        upgradeScope.launch {
            refreshSurface("V6 upgrade") {
                WorkManager.getInstance(this@ExpressRadarApp).cancelUniqueWork("tracking-periodic").await()
                UserPrefsRepository(this@ExpressRadarApp).completeV6Upgrade()
            }
        }
    }
}

val Context.radar: RadarContainer get() = (applicationContext as ExpressRadarApp).container

class RadarContainer(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefs = UserPrefsRepository(context)
    internal val clearingWebCookies = mutableStateOf(false)
    internal val clipboardImports = ClipboardImportSession()
    internal val notificationInstances by lazy { NotificationInstances(NotificationSessionStore(context)) }
    val notifications = HyperFocusNotificationManager(context)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val db = Room.databaseBuilder(context, ExpressDatabase::class.java, "express_radar.db")
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    val repository = ExpressRepository(db, ::refresh, readPhoneTail4 = { prefs.current().phoneLastFour })
    private val initialized = scope.async {
        prefs.completeV3Upgrade {}
        prefs.completeV8Upgrade()
        prefs.completeV8LedgerUpgrade { repository.deduplicateExistingWaitingParcels() }
    }
    private val scanner = SmsInboxScanner(context)
    private var lastForeground: Long? = null

    internal suspend fun prepareDatabase() { initialized.await() }

    @Synchronized
    fun refreshOnResume() {
        val now = SystemClock.elapsedRealtime()
        if (lastForeground?.let { now - it < 30_000L } == true) return
        lastForeground = now
        scope.launch {
            refreshSurface("Foreground", refresh = { refreshFromHome() })
        }
    }

    suspend fun refreshFromHome(): ScanResult = rescanSmsHistory()

    suspend fun rescanSmsHistory(): ScanResult {
        prepareDatabase()
        return try {
            scanner.scan()
        } finally {
            refresh()
        }
    }

    init {
        scope.launch {
            runSurfaceRefreshes(refreshes, refreshNotifications = {
                val settings = prefs.current()
                notifications.refresh(repository.snapshot(), settings.enabled(CaptureSwitch.POST_NOTICES),
                    settings.enabled(CaptureSwitch.FOCUS))
            }, refreshWidgets = { WidgetUpdater.refreshAll(context) })
        }
    }

    fun refresh() { refreshes.trySend(Unit) }
}

internal suspend fun runSurfaceRefreshes(
    changes: ReceiveChannel<Unit>,
    refreshNotifications: suspend () -> Unit,
    refreshWidgets: suspend () -> Unit
) {
    for (change in changes) {
        delay(150)
        while (changes.tryReceive().isSuccess) Unit
        refreshSurface("Notifications", refreshNotifications)
        refreshSurface("Widgets", refreshWidgets)
    }
}

internal suspend fun refreshSurface(surface: String, refresh: suspend () -> Unit) {
    try {
        refresh()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w("RadarRefresh", "$surface refresh failed (${failure.javaClass.simpleName})")
    }
}
