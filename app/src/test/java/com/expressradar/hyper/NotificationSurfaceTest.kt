package com.expressradar.hyper

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ClipboardManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.ParcelEntity
import com.expressradar.hyper.data.local.ParcelWithNodes
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.notification.CopyCodeActivity
import com.expressradar.hyper.notification.HyperFocusNotificationManager
import com.expressradar.hyper.notification.HyperFocusPayloadBuilder
import com.expressradar.hyper.notification.ParcelActions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35, 36], application = Application::class)
class NotificationSurfaceTest {
    @Test fun standardProgressAndLockScreenPrivacy() {
        val app = RuntimeEnvironment.getApplication()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        val parcel = ParcelEntity(
            parcelId = "a299c070-5aa7-4570-b686-d5eeb9808e56", isDemo = false, title = "测试包裹",
            confirmedCarrierCode = null, normalizedTrackingNumber = null, pickupCode = "001284",
            pickupStation = "测试驿站", pickupShelf = null, pickupEvidenceAt = 1,
            logisticsStatus = LogisticsStatus.ARRIVED_STATION, logisticsAt = 1,
            userPickupState = UserPickupState.WAITING_PICKUP, createdAt = 1, updatedAt = 1
        )
        val notices = HyperFocusNotificationManager(app)
        notices.refresh(listOf(ParcelWithNodes(parcel, emptyList())), true, false)
        val posted = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertEquals("待取 1 件 · 点此查看取件码", posted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        for (privateText in listOf("001284", "测试驿站", "测试包裹")) {
            assertFalse(posted.extras.toString().contains(privateText))
            assertFalse(posted.publicVersion.extras.toString().contains(privateText))
        }
        assertNull(posted.publicVersion.actions)
        assertFalse(posted.extras.containsKey(HyperFocusPayloadBuilder.EXTRA))
        assertEquals(0, posted.flags and Notification.FLAG_ONGOING_EVENT)
        if (Build.VERSION.SDK_INT >= 36) {
            assertEquals(Notification.ProgressStyle::class.java.name, posted.extras.getString(Notification.EXTRA_TEMPLATE))
            assertFalse(posted.extras.containsKey("android.requestPromotedOngoing"))
            assertNull(posted.shortCriticalText)
        } else {
            assertEquals(5, posted.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertEquals(4, posted.extras.getInt(Notification.EXTRA_PROGRESS))
        }
        val (copy, pickUp) = posted.actions
        assertEquals(CopyCodeActivity::class.java.name, shadowOf(copy.actionIntent).savedIntent.component?.className)
        assertTrue(shadowOf(copy.actionIntent).isActivity)
        assertTrue(shadowOf(pickUp.actionIntent).isBroadcast)
        assertEquals(parcel.parcelId, shadowOf(pickUp.actionIntent).savedIntent.getStringExtra(ParcelActions.PARCEL_ID))
        assertEquals(parcel.pickupRevision,
            shadowOf(pickUp.actionIntent).savedIntent.getLongExtra(ParcelActions.EXPECTED_REVISION, -1))
        assertEquals(UserPickupState.WAITING_PICKUP.name, shadowOf(pickUp.actionIntent).savedIntent.getStringExtra(ParcelActions.EXPECTED))
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(copy.actionIntent.isImmutable)
            assertTrue(copy.isAuthenticationRequired)
            assertTrue(pickUp.isAuthenticationRequired)
        }
        notices.refresh(listOf(ParcelWithNodes(parcel.copy(isDemo = true), emptyList())), true, false)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun clipboardMarksCodeSensitiveAndUsesOneFeedbackPath() {
        val app = RuntimeEnvironment.getApplication()
        ParcelActions.copySensitive(app, "取件码", "008604")
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        assertEquals("008604", clipboard.primaryClip?.getItemAt(0)?.text)
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        if (Build.VERSION.SDK_INT >= 33) assertNull(ShadowToast.getTextOfLatestToast())
        else assertEquals("已复制", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [34])
    fun focusAdmissionAndFallbackKeepTheSameIdAndOnlyExposeGenericStatus() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        val notices = HyperFocusNotificationManager(app)
        val fixture = ParcelWithNodes(ParcelEntity(
            parcelId = "a299c070-5aa7-4570-b686-d5eeb9808e56", isDemo = false, title = "含尾号 0051 的备注",
            confirmedCarrierCode = null, normalizedTrackingNumber = null, pickupCode = "3-2-1847",
            pickupStation = "示例东门驿站 0051", pickupShelf = null, pickupEvidenceAt = 1,
            logisticsStatus = LogisticsStatus.ARRIVED_STATION, logisticsAt = 1,
            userPickupState = UserPickupState.WAITING_PICKUP, createdAt = 1, updatedAt = 1
        ), emptyList())
        var response: Boolean? = true
        var error = false
        ShadowContentResolver.registerProviderInternal("miui.statusbar.notification.public", object : ContentProvider() {
            override fun onCreate() = true
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
                assertEquals("canShowFocus", method)
                assertEquals(app.packageName, extras?.getString("package"))
                if (error) throw SecurityException()
                return Bundle().apply { response?.let { putBoolean("canShowFocus", it) } }
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        })
        Settings.System.putInt(app.contentResolver, "notification_focus_protocol", 3)
        notices.refresh(listOf(fixture), enabled = true, focusEnabled = true)
        val allowed = manager.activeNotifications.single()
        val payload = requireNotNull(allowed.notification.extras.getString(HyperFocusPayloadBuilder.EXTRA))
        val v2 = Json.parseToJsonElement(payload).jsonObject.getValue("param_v2").jsonObject
        assertEquals("包裹待取件", v2.getValue("aodTitle").jsonPrimitive.content)
        assertEquals("包裹待取件", v2.getValue("ticker").jsonPrimitive.content)
        assertNull(v2["progressInfo"])
        for (privateText in listOf("3-2-1847", "0051", "示例东门驿站")) {
            assertFalse(payload.contains(privateText))
            assertFalse(allowed.notification.extras.toString().contains(privateText))
            assertFalse(allowed.notification.publicVersion.extras.toString().contains(privateText))
        }
        fun assertStandard(focusEnabled: Boolean = true) {
            notices.refresh(listOf(fixture), enabled = true, focusEnabled = focusEnabled)
            val standard = manager.activeNotifications.single()
            assertEquals(allowed.id, standard.id)
            assertFalse(standard.notification.extras.containsKey(HyperFocusPayloadBuilder.EXTRA))
        }
        assertStandard(focusEnabled = false)
        response = false
        assertStandard()
        response = null
        assertStandard()
        error = true
        assertStandard()
        error = false
        response = true
        Settings.System.putInt(app.contentResolver, "notification_focus_protocol", 2)
        assertStandard()
        Settings.System.putInt(app.contentResolver, "notification_focus_protocol", 3)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notices.refresh(listOf(fixture), enabled = true, focusEnabled = true)
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val channel = manager.getNotificationChannel(HyperFocusNotificationManager.CHANNEL)
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        notices.refresh(listOf(fixture), enabled = true, focusEnabled = true)
        assertFalse(notices.capabilities().channelEnabled)
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
