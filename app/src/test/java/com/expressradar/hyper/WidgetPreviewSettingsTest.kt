package com.expressradar.hyper

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.RemoteViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.expressradar.hyper.ui.PickupDiagnosticSession
import com.expressradar.hyper.ui.openBatteryOptimizationSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30, 31, 34])
class WidgetPreviewSettingsTest {
    @Test fun widgetProvidersReferenceStaticPreviewsAndKeepGlanceLoadingLayout() {
        val app = RuntimeEnvironment.getApplication()
        val resources = app.resources
        val namespace = "http://schemas.android.com/apk/res/android"
        val previews = listOf(
            Triple(R.xml.widget_vault_large_info, R.layout.widget_preview_large, R.drawable.widget_preview_large),
            Triple(R.xml.widget_pickup_strip_info, R.layout.widget_preview_strip, R.drawable.widget_preview_strip),
            Triple(R.xml.widget_compact_info, R.layout.widget_preview_compact, R.drawable.widget_preview_compact)
        )
        for ((info, layout, image) in previews) {
            resources.getXml(info).use { attributes ->
                var event = attributes.eventType
                while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT) event = attributes.next()
                assertEquals("appwidget-provider", attributes.name)
                assertEquals(image, attributes.getAttributeResourceValue(namespace, "previewImage", 0))
                val initial = attributes.getAttributeResourceValue(namespace, "initialLayout", 0)
                assertEquals("glance_default_loading_layout", resources.getResourceEntryName(initial))
                assertNotNull(app.getDrawable(image))
                if (Build.VERSION.SDK_INT >= 31) {
                    assertEquals(layout, attributes.getAttributeResourceValue(namespace, "previewLayout", 0))
                    val preview = RemoteViews(app.packageName, layout).apply(app, null)
                    assertTrue(preview is LinearLayout)
                    assertEquals(android.R.id.background, preview.id)
                    assertNotNull(preview.background)
                    assertTrue((preview as LinearLayout).childCount >= 3)
                }
            }
        }
    }

    @Test
    @Config(sdk = [34])
    fun batterySettingsLaunchFallsBackToThisAppsDetailsWhenUnavailable() {
        val app = RuntimeEnvironment.getApplication()
        val attempted = mutableListOf<Intent>()
        var available = true
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                attempted += intent
                if (!available && intent.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                    throw ActivityNotFoundException()
                }
            }
        }
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.packageName))
        openBatteryOptimizationSettings(context, details)
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), attempted.map { it.action })
        attempted.clear()
        available = false
        openBatteryOptimizationSettings(context, details)
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            attempted.map { it.action })
        assertEquals("package:" + app.packageName, attempted.last().dataString)
    }

    @Test
    @Config(sdk = [34])
    fun diagnosticSessionClearsOnStopScreenOffAndDisposal() {
        val app = RuntimeEnvironment.getApplication()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        val session = PickupDiagnosticSession()
        var closed = 0
        val unbind = session.clearOnStopOrScreenOff(app, owner.lifecycle) { closed++ }
        fun populate() {
            session.edit("取件码 008126，运单号 SF0000123456789，驿站：南门菜鸟驿站")
            session.test(emptyList())
            session.toggleReveal()
            assertEquals("南门菜鸟驿站", session.result?.entries(session.reveal)?.single()?.station)
        }
        fun assertEmpty() {
            assertEquals("", session.input)
            assertNull(session.result)
            assertFalse(session.reveal)
        }
        populate()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, closed)
        assertEmpty()
        populate()
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(2, closed)
        assertEmpty()
        populate()
        unbind()
        assertEmpty()
        val recreated = PickupDiagnosticSession()
        assertEquals("", recreated.input)
        assertNull(recreated.result)
        assertFalse(recreated.reveal)
    }
}
