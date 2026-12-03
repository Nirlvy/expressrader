package com.expressradar.hyper

import com.expressradar.hyper.tracking.WebAccount

import android.Manifest
import android.app.Notification
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.datastore.preferences.core.edit
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.ui.PickupDiagnosticSession
import com.expressradar.hyper.ui.miuiSmsPermissionIntents
import com.expressradar.hyper.ui.stationMapIntent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.system.measureTimeMillis
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@Suppress("DEPRECATION")
class SmsCaptureIntegrationTest {
    private val context get() = RuntimeEnvironment.getApplication() as ExpressRadarApp
    private val sender = "106fixture"
    private val antiFraud = "【菜鸟驿站】取件码【3-2-1847】，切勿泄露验证码"
    private val otp = "【丰巢】登录验证码 682491，请勿泄露取件码"
    private val versionedSms = "驿站：东门，取件码000623，提件码【3-2-1847】"

    @Test fun historicalScanCountsMatchesAndPreservesAnAlreadyPickedUpLegacySms() = runBlocking {
        val radar = context.container
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        radar.prefs.setSmsHistoryDays(30)
        val at = System.currentTimeMillis() - 21L * DAY
        val legacy = CaptureFields(pickupCode = "000623", pickupStation = "东门",
            status = LogisticsStatus.ARRIVED_STATION, nodeDescription = LogisticsStatus.ARRIVED_STATION.label)
        radar.repository.capture(listOf(Observation(SourceType.SMS, "$sender:$at", legacy, at,
            contentFingerprint = fingerprintOf(fingerprintOf(versionedSms), legacy.fingerprint()))))
        val old = radar.repository.snapshot().single().parcel
        assertTrue(radar.repository.markPickedUp(old.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(radar.repository.find(old.parcelId)).pickupRevision))
        assertEquals(2, smsObservations(sender, versionedSms, at).size)

        var rows = listOf(versionedSms to at)
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            assertTrue(kotlin.math.abs(System.currentTimeMillis() - cutoff - 30L * DAY) < 60_000)
            MatrixCursor(columns).apply {
                rows.forEach { (body, date) -> if (date >= cutoff) addRow(arrayOf<Any>(sender, body, date, date)) }
            }
        })
        val scanner = SmsInboxScanner(context)
        assertEquals(ScanResult.Done(searched = 1, matched = 1, newEvents = 0, insertedParcels = 0, limited = false), scanner.scan())
        assertEquals(1, radar.repository.snapshot().size)
        assertEquals(UserPickupState.PICKED_UP, radar.repository.find(old.parcelId)?.userPickupState)

        rows = listOf(antiFraud to at, otp to at, versionedSms to at)
        assertEquals(ScanResult.Done(searched = 3, matched = 2, newEvents = 1, insertedParcels = 1, limited = false), scanner.scan())
        assertEquals(ScanResult.Done(searched = 3, matched = 2, newEvents = 0, insertedParcels = 0, limited = false), scanner.scan())
        assertEquals(2, radar.repository.snapshot().size)
        assertEquals(UserPickupState.PICKED_UP, radar.repository.find(old.parcelId)?.userPickupState)
    }

    @Test fun historyDaysDefaultToTwoAndOnlySupportedChoicesArePersisted() = runBlocking {
        val repo = context.container.prefs
        context.expressPreferences.edit { it.remove(SMS_HISTORY_DAYS) }
        assertEquals(2, UserPreferences().smsHistoryDays)
        assertEquals(2, repo.current().smsHistoryDays)
        assertEquals(listOf(1, 2, 3, 7, 14, 30), SMS_HISTORY_DAY_OPTIONS)
        for (days in SMS_HISTORY_DAY_OPTIONS) {
            repo.setSmsHistoryDays(days)
            assertEquals(days, UserPrefsRepository(context).current().smsHistoryDays)
        }
        for (invalid in listOf(-1, 0, 4, 31)) {
            assertTrue(runCatching { repo.setSmsHistoryDays(invalid) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(30, repo.current().smsHistoryDays)
        }
        context.expressPreferences.edit { it[SMS_HISTORY_DAYS] = 365 }
        assertEquals(2, repo.current().smsHistoryDays)
    }

    @Test fun defaultWindowUsesInboxDateAndIncludesExactlyFortyEightHours() = runBlocking {
        val radar = context.container
        context.expressPreferences.edit { it.remove(SMS_HISTORY_DAYS) }
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        val now = 50 * DAY
        val boundary = now - 2 * DAY
        val messages = listOf(
            Triple("取件码 101001", now - 5, 0L),
            Triple("取件码 101002", boundary, boundary - DAY),
            Triple("取件码 101003", boundary - 1, now)
        )
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            assertEquals(boundary, cutoff)
            MatrixCursor(columns).apply {
                for ((body, date, sent) in messages) if (date >= cutoff) addRow(arrayOf<Any>(sender, body, date, sent))
            }
        })
        assertEquals(ScanResult.Done(2, 2, 2, 2, false), SmsInboxScanner(context) { now }.scan())
        val parcels = radar.repository.snapshot().map { it.parcel }
        assertEquals(listOf("101001", "101002"), parcels.map { it.pickupCode })
        assertEquals(listOf(now - 5, boundary), parcels.map { it.pickupEvidenceAt })
        assertEquals(listOf(now - 5, boundary), parcels.map { it.updatedAt })
    }

    @Test fun changingWindowWhileScanningPreventsExpiredWritesAfterCleanupAndRepeatsLatestWindow() = runBlocking {
        val radar = context.container
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        radar.prefs.setSmsHistoryDays(30)
        val now = 50 * DAY
        val old = now - 21 * DAY
        val recent = now - DAY
        val oldBody = "取件码 101003"
        radar.repository.capture(smsObservations(sender, oldBody, old))
        val cutoffs = mutableListOf<Long>()
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            cutoffs += cutoff
            object : MatrixCursor(columns) {
                override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                    if (newPosition == 1 && cutoff == now - 30 * DAY) runBlocking {
                        radar.prefs.setSmsHistoryDays(2)
                        assertEquals(1, radar.repository.pruneExpiredSmsWaitingParcels(now - 2 * DAY).deletedParcels)
                    }
                    return super.onMove(oldPosition, newPosition)
                }
            }.apply {
                addRow(arrayOf<Any>(sender, otp, recent + 1, 0L))
                if (cutoff <= old) addRow(arrayOf<Any>(sender, oldBody, old, 0L))
                else addRow(arrayOf<Any>(sender, "取件码 101002", recent, 0L))
            }
        })
        assertEquals(ScanResult.Done(2, 1, 1, 1, false), SmsInboxScanner(context) { now }.scan())
        assertEquals(listOf(now - 30 * DAY, now - 2 * DAY), cutoffs)
        assertEquals("101002", radar.repository.snapshot().single().parcel.pickupCode)
    }

    @Test fun smsOnlyRescanLeavesTrackingSessionUntouchedAndWiderWindowRestoresPrunedCode() = runBlocking {
        val radar = context.container
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        radar.prefs.setSmsHistoryDays(2)
        radar.prefs.clearWebAccounts()
        val session = radar.prefs.current()
        assertTrue(radar.prefs.setWebAccountSaved(WebAccount.CAINIAO, session.cookieSessionVersion, session.cainiaoAccountGeneration))
        val recent = System.currentTimeMillis() - DAY
        val old = recent - 20 * DAY
        val oldBody = "取件码 101003"
        val oldSms = smsObservations(sender, oldBody, old)
        radar.repository.capture(oldSms + Observation(SourceType.MANUAL, "lookup-fixture",
            CaptureFields(trackingNumber = "YT0000001234567"), recent))
        assertEquals(1, radar.repository.pruneExpiredSmsWaitingParcels(recent - DAY).deletedParcels)
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            MatrixCursor(columns).apply {
                if (old >= cutoff) addRow(arrayOf<Any>(sender, oldBody, old, old - 300L))
            }
        })
        assertEquals(ScanResult.Done(0, 0, 0, 0, false), radar.rescanSmsHistory())
        radar.prefs.setSmsHistoryDays(30)
        assertEquals(ScanResult.Done(1, 1, 1, 1, false), radar.rescanSmsHistory())
        val parcels = radar.repository.snapshot().map { it.parcel }
        assertEquals(old, parcels.single { it.pickupCode == "101003" }.pickupEvidenceAt)
        assertEquals(LookupState.NEVER, parcels.single { it.normalizedTrackingNumber != null }.lookupState)
        assertFalse(radar.prefs.current().cainiaoNeedsVerification)
    }

    @Test fun homeRefreshScansSmsWhileCainiaoSessionNeedsVerification() = runBlocking {
        val radar = context.container
        radar.prepareDatabase()
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        val session = radar.prefs.current()
        radar.prefs.setWebAccountSaved(WebAccount.CAINIAO, session.cookieSessionVersion, session.cainiaoAccountGeneration)
        val at = System.currentTimeMillis()
        radar.prefs.markWebAccountLoggedOut(WebAccount.CAINIAO, session.cookieSessionVersion, session.cainiaoAccountGeneration)
        radar.repository.capture(listOf(Observation(SourceType.NOTIFICATION, "notice",
            CaptureFields(pickupCode = "284817", status = LogisticsStatus.ARRIVED_STATION), at)))
        val sms = "【星河驿站】快递员提醒您，请凭取件码284817到青禾路向南30米1柜智能柜取您的快递"
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, _ ->
            MatrixCursor(columns).apply { addRow(arrayOf<Any>(sender, sms, at, at)) }
        })
        assertEquals(ScanResult.Done(1, 1, 1, 1, false), radar.refreshFromHome())
        val parcel = radar.repository.snapshot().single { it.parcel.sourceAppPackage == null && it.parcel.pickupStation != null }.parcel
        assertEquals("青禾路向南30米1柜智能柜", parcel.pickupStation)
        assertTrue(radar.prefs.current().cainiaoNeedsVerification)
    }

    @Test fun homeRefreshExplainsDisabledPermissionAndCountedEnrichment() = runBlocking {
        val radar = context.container
        val scanner = SmsInboxScanner(context)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, false)
        val disabled = scanner.scan()
        assertEquals(ScanResult.Disabled, disabled)
        assertEquals("历史短信扫描已关闭", com.expressradar.hyper.ui.smsRefreshMessage(disabled))
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        shadowOf(context).denyPermissions(Manifest.permission.READ_SMS)
        assertEquals(ScanResult.NoPermission, scanner.scan())
        assertEquals("未授予读取短信权限", com.expressradar.hyper.ui.smsRefreshMessage(ScanResult.NoPermission))
        shadowOf(context).grantPermissions(Manifest.permission.READ_SMS)
        val at = System.currentTimeMillis()
        radar.repository.capture(listOf(Observation(SourceType.NOTIFICATION, "refresh-enrich",
            CaptureFields(trackingNumber = "SF1490827361542", pickupCode = "002613",
                status = LogisticsStatus.ARRIVED_STATION), at)))
        val sms = "【顺丰】运单号：SF1490827361542，驿站：东门，取件码002613"
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, _ ->
            MatrixCursor(columns).apply { addRow(arrayOf<Any>(sender, sms, at, at)) }
        })
        val enriched = scanner.scan()
        assertEquals(ScanResult.Done(1, 1, 1, 0, false, 1), enriched)
        assertEquals("扫描 1 条短信 · 补全 1 件", com.expressradar.hyper.ui.smsRefreshMessage(enriched))
        assertEquals("扫描 2 条近期短信，暂无新包裹",
            com.expressradar.hyper.ui.smsRefreshMessage(ScanResult.Done(2, 0, 0, 0, false)))
    }

    @Test fun scansUpToTheLimitAndStopsAfterReadPermissionIsRevoked() = runBlocking {
        val app = context
        val shadows = shadowOf(app)
        shadows.grantPermissions(Manifest.permission.READ_SMS)
        app.container.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        var revokeAt: Int? = null
        var visited = 0
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            object : MatrixCursor(columns) {
                override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                    visited++
                    if (revokeAt == newPosition) shadows.denyPermissions(Manifest.permission.READ_SMS)
                    return super.onMove(oldPosition, newPosition)
                }
            }.apply { repeat(2001) { addRow(arrayOf<Any>(sender, otp, cutoff + DAY, 0L)) } }
        })
        val scanner = SmsInboxScanner(app)
        assertEquals(ScanResult.Done(searched = 2000, matched = 0, newEvents = 0, insertedParcels = 0, limited = true), scanner.scan())
        assertEquals(2000, visited)
        visited = 0
        revokeAt = 20
        assertEquals(ScanResult.NoPermission, scanner.scan())
        assertEquals(21, visited)
    }

    @Test fun ruleStorageIsAtomicAndBrokenConfigurationsPreserveOtherPreferences() = runBlocking {
        val app = context
        val prefs = app.container.prefs
        assertTrue(prefs.current().customRules.isEmpty())
        prefs.set(CaptureSwitch.REALTIME_SMS, true)
        prefs.set(CaptureSwitch.NOTIFICATIONS, true)
        prefs.setPhone("0051")
        val session = prefs.current()
        prefs.setWebAccountSaved(WebAccount.CAINIAO, session.cookieSessionVersion, session.cainiaoAccountGeneration)
        val baseline = prefs.current()
        assertTrue(baseline.cainiaoCookieSaved)
        val rules = List(20) { CustomPickupRule(name = "规则$it", keyword = "快件", codePrefix = "领取凭证：") }
        rules.map { rule -> async { prefs.editCustomRules { it + rule } } }.awaitAll()
        assertEquals(rules.toSet(), prefs.current().customRules.toSet())
        try {
            prefs.editCustomRules { it + CustomPickupRule(name = "溢出", keyword = "快件", codePrefix = "凭证") }
            fail("第 21 条应被拒绝")
        } catch (_: IllegalArgumentException) {
            assertEquals(rules.toSet(), prefs.current().customRules.toSet())
        }
        for (data in listOf("{broken", """{"schemaVersion":2,"rules":[]}""",
            """{"schemaVersion":1,"rules":[{"name":"无 ID","keyword":"快件","codePrefix":"凭证"}]}""")) {
            app.expressPreferences.edit { it[CUSTOM_PICKUP_RULES] = data }
            assertEquals(baseline, prefs.current())
        }
        app.expressPreferences.edit { it.remove(CUSTOM_PICKUP_RULES) }
        assertEquals(baseline, prefs.current())
    }

    @Test fun upgradedRulesKeepPickedUpIdsAcrossReplayAndStoreOnlySanitizedStations() = runBlocking {
        val app = context
        val radar = app.container
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        radar.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        radar.prefs.setPhone("0051")
        val at = System.currentTimeMillis() - DAY
        val oldBody = "【菜鸟驿站】您的包裹已到，请凭 6-2-3012 取件"
        val oldFields = SmsPickupParser.parseLegacySms(oldBody, false).single()
        radar.repository.capture(listOf(Observation(SourceType.SMS, "$sender:$at", oldFields, at,
            contentFingerprint = fingerprintOf(fingerprintOf(oldBody), oldFields.fingerprint()))))
        val old = radar.repository.snapshot().single().parcel
        assertTrue(radar.repository.markPickedUp(old.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(radar.repository.find(old.parcelId)).pickupRevision))
        val newBody = "快件已到，主凭证：03-2-1847核对，备用凭证：08-2-0271核对，位置：东门示例驿站 0051结束"
        val rule = CustomPickupRule(name = "示例模板", keyword = "快件", codePrefix = "主凭证：",
            codeSuffix = "核对", stationPrefix = "位置：", stationSuffix = "结束")
        radar.prefs.editCustomRules { listOf(rule) }
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, _ ->
            MatrixCursor(columns).apply {
                addRow(arrayOf<Any>(sender, oldBody, at, at))
                addRow(arrayOf<Any>(sender, newBody, at + 1, at + 1))
            }
        })
        val scanner = SmsInboxScanner(app)
        assertEquals(ScanResult.Done(2, 2, 1, 1, false), scanner.scan())
        assertEquals(ScanResult.Done(2, 2, 0, 0, false), scanner.scan())
        val parcels = radar.repository.snapshot().map { it.parcel }
        assertEquals(2, parcels.size)
        assertEquals(UserPickupState.PICKED_UP, radar.repository.find(old.parcelId)?.userPickupState)
        val imported = parcels.single { it.parcelId != old.parcelId }
        assertEquals("东门示例驿站", imported.pickupStation)
        assertEquals("geo:0,0?q=东门示例驿站", Uri.decode(stationMapIntent(imported, "0051")!!.dataString))
        assertTrue(radar.repository.markPickedUp(imported.parcelId, UserPickupState.WAITING_PICKUP, requireNotNull(radar.repository.find(imported.parcelId)).pickupRevision))
        val changedRule = rule.copy(name = "备用模板", codePrefix = "备用凭证：", stationPrefix = "", stationSuffix = "")
        radar.prefs.editCustomRules { listOf(changedRule) }
        assertEquals("08-2-0271", SmsPickupParser.parse(newBody, customRules = listOf(changedRule)).single().pickupCode)
        assertEquals(ScanResult.Done(2, 2, 0, 0, false), scanner.scan())
        val afterReplay = radar.repository.snapshot().map { it.parcel }
        assertEquals(parcels.map { it.parcelId }.toSet(), afterReplay.map { it.parcelId }.toSet())
        assertTrue(afterReplay.all { it.userPickupState == UserPickupState.PICKED_UP })
        val diagnostic = PickupDiagnosticSession()
        diagnostic.edit("取件码 008126，运单号 SF0000123456789")
        diagnostic.test(listOf(rule))
        assertEquals("****", diagnostic.result!!.entries().single().pickupCode)
        assertEquals("****", diagnostic.result!!.entries().single().trackingNumber)
        diagnostic.clear()
        assertEquals(afterReplay, radar.repository.snapshot().map { it.parcel })
    }

    @Test fun customRuleStationWithoutLocationEvidenceStaysOutOfRoomAndMap() = runBlocking {
        val repository = context.container.repository
        val rule = CustomPickupRule(name = "示例模板", keyword = "快件", codePrefix = "凭证：",
            codeSuffix = "核对", stationPrefix = "位置：", stationSuffix = "结束")
        val unrelated = "部门经理王某"
        val body = "快件已到，凭证：03-2-1847核对，位置：${unrelated}结束"
        val observations = smsObservations(sender, body, 100L, customRules = listOf(rule))
        assertEquals("03-2-1847", observations.single().fields.pickupCode)
        assertNull(observations.single().fields.pickupStation)
        assertEquals(1, repository.capture(observations))
        val stored = repository.snapshot().single().parcel
        assertNull(stored.pickupStation)
        assertNull(stationMapIntent(stored, ""))
        assertNull(stationMapIntent(stored.copy(pickupStation = unrelated), ""))
        val addressIntent = stationMapIntent(stored.copy(pickupStation = "中山路88号"), "")
        assertEquals("geo:0,0?q=中山路88号", Uri.decode(addressIntent?.dataString))
    }

    @Test fun historyProcessesTwentyRulesAcrossTwoThousandRowsAndCancelsBetweenRows() = runBlocking {
        val app = context
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        app.container.prefs.set(CaptureSwitch.HISTORY_SMS, true)
        val rules = List(20) { CustomPickupRule(name = "规则$it", keyword = "快件", codePrefix = "凭证$it：") }
        app.container.prefs.editCustomRules { rules }
        var visited = 0
        var closed = false
        var onRow: () -> Unit = {}
        ShadowContentResolver.registerProviderInternal("sms", InboxProvider { columns, cutoff ->
            object : MatrixCursor(columns) {
                override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                    visited++
                    onRow()
                    return super.onMove(oldPosition, newPosition)
                }
                override fun close() {
                    closed = true
                    super.close()
                }
            }.apply {
                repeat(2000) { index ->
                    val text = if (index == 1999) "快件已到；凭证19：008126" else "快件提醒，暂无取件凭证"
                    addRow(arrayOf<Any>(sender, text, cutoff + DAY + index, 0L))
                }
            }
        })
        val scanner = SmsInboxScanner(app)
        val elapsed = measureTimeMillis { assertEquals(ScanResult.Done(2000, 1, 1, 1, true), scanner.scan()) }
        println("20 rules x 2000 inbox rows: " + elapsed + " ms")
        assertEquals(2000, visited)
        assertTrue(closed)
        visited = 0
        closed = false
        val job = async(start = CoroutineStart.LAZY) { scanner.scan() }
        onRow = { if (visited == 10) job.cancel() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(10, visited)
        assertTrue(closed)
    }

    @Test fun realtimeSmsAndNotificationInboxShareTheSameCredentialBoundary() {
        val messages = listOf(antiFraud to "3-2-1847", otp to null, "取件码 082 491" to "082491")
        val inbox = NotificationInbox()
        for ((index, fixture) in messages.withIndex()) {
            val (message, expected) = fixture
            val observation = smsObservations(sender, message, index.toLong())
            assertEquals(listOfNotNull(expected), observation.mapNotNull { it.fields.pickupCode })
            assertEquals(if (expected == null) 0 else 1, observation.size)

            val publisher = "com.cainiao.wireless"
            val notification = Notification.Builder(context, "fixture").setContentText(message).build()
            val posted = StatusBarNotification(publisher, publisher, index, null, 1000, 0, 0,
                notification, Process.myUserHandle(), index.toLong())
            inbox.offer(posted)
            val captured = (inbox.tryTake() as IncomingNotification).fields(emptyList())
            assertEquals(listOfNotNull(expected), captured.mapNotNull { it.pickupCode })
            assertEquals(if (expected == null) 0 else 1, captured.size)
        }
    }

    @Test fun miuiPermissionIntentsUseBothPermissionEditorsThenApplicationDetails() {
        val packageName = context.packageName
        val (direct, alternate, fallback) = miuiSmsPermissionIntents(packageName)
        assertEquals("com.miui.permcenter.permissions.PermissionsEditorActivity", direct.component?.className)
        assertEquals("com.miui.permcenter.permissions.AppPermissionsEditorActivity", alternate.component?.className)
        for (editor in listOf(direct, alternate)) {
            assertEquals("miui.intent.action.APP_PERM_EDITOR", editor.action)
            assertEquals("com.miui.securitycenter", editor.component?.packageName)
            assertEquals(packageName, editor.getStringExtra("extra_pkgname"))
        }
        assertNull(fallback.component)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, fallback.action)
        assertEquals("package:$packageName", fallback.dataString)
    }

    @Test fun miuiNew106NotificationReachesRoomAndOtpDoesNot() = runBlocking {
        val radar = context.container
        radar.prefs.set(CaptureSwitch.NOTIFICATIONS, true)
        val inbox = NotificationInbox()
        val publisher = "com.miui.mms"
        fun post(index: Int, body: String) {
            val notification = Notification.Builder(context, "fixture").setContentTitle(sender)
                .setContentText(body).build()
            inbox.offer(StatusBarNotification(publisher, publisher, index, null, 1000, 0, 0,
                notification, Process.myUserHandle(), index.toLong()))
        }
        post(1, otp)
        val otpEvent = requireNotNull(inbox.tryTake())
        assertNull(inbox.process(otpEvent, radar.repository, radar.prefs::current, 100L))
        assertTrue(radar.repository.snapshot().isEmpty())
        post(2, antiFraud)
        val pickupEvent = requireNotNull(inbox.tryTake())
        assertEquals(1, inbox.process(pickupEvent, radar.repository, radar.prefs::current, 101L)?.second)
        val row = radar.repository.snapshot().single()
        assertEquals("3-2-1847", row.parcel.pickupCode)
        assertEquals(LogisticsStatus.ARRIVED_STATION, row.parcel.logisticsStatus)
    }

    private class InboxProvider(val rows: (Array<out String>, Long) -> MatrixCursor) : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            assertEquals("date >= ?", selection)
            assertEquals("date DESC", sortOrder)
            return rows(projection!!, selectionArgs!!.single().toLong())
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
    }

    private companion object { const val DAY = 86_400_000L }
}
