package com.expressradar.hyper

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.work.Configuration
import androidx.work.WorkManager
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.runBlocking
import com.expressradar.hyper.capture.ClipboardImportSession
import com.expressradar.hyper.capture.ClipboardText
import com.expressradar.hyper.capture.CaptureFields
import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.capture.clipboardText
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.UserPreferences
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.ParcelEntity
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.ui.ImportPreview
import com.expressradar.hyper.ui.PickupDetailDialog
import com.expressradar.hyper.ui.hyper.HyperTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowClipboardManager
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@Implements(ClipboardManager::class)
class CountingClipboard : ShadowClipboardManager() {
    @Implementation
    override fun getPrimaryClip(): ClipData? {
        reads++
        return super.getPrimaryClip()
    }

    companion object { var reads = 0 }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [CountingClipboard::class], qualifiers = "w411dp-h891dp-xxhdpi")
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClipboardImportTest {
    @Test fun explicitAndAutomaticImportIgnoreBareWaybillsAndTransitText() {
        for (body in listOf("JD0000001234567", "运单号 1234567890123，正在派送")) {
            assertTrue(SmsPickupParser.parseUserImport(body).isEmpty())
            assertTrue(SmsPickupParser.parseAutomaticImport(body).isEmpty())
        }
        assertEquals("001234", SmsPickupParser.parseUserImport("００１２３４").single().pickupCode)
        assertTrue(SmsPickupParser.parseAutomaticImport("001234").isEmpty())
    }

    @Test fun previewShowsAndSavesOnlyCheckedPickupRows() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.create().get()
            val entries = listOf(CaptureFields(pickupCode = "000523", pickupStation = "北门驿站", pickupShelf = "A3",
                trackingNumber = "JD0000001234567"), CaptureFields(pickupCode = "000524"),
                CaptureFields(trackingNumber = "YT0000001234567"))
            var saved: List<CaptureFields>? = null
            activity.setContent {
                HyperTheme { ImportPreview(entries, onDismiss = {}, onManual = { fail() }, onSave = { saved = it }) }
            }
            controller.start().resume().visible()
            advanceUi()
            val view = ShadowDialog.getLatestDialog().window!!.decorView
            assertTrue(semantics(view).any { it.getOrNull(SemanticsProperties.Text)?.any { text ->
                text.text == "货架或格口 A3"
            } == true })
            val checkboxes = buttons(view).filter { it.getOrNull(SemanticsProperties.ToggleableState) != null }
            assertEquals(2, checkboxes.size)
            assertTrue(checkboxes.last()[SemanticsActions.OnClick].action?.invoke() == true)
            advanceUi()
            assertNull(saved)
            click(view, "保存")
            assertEquals(listOf(entries.first()), saved)
        }
    }

    private fun clip(value: String, id: Long, sensitive: Boolean = false) =
        ClipData.newPlainText("fixture", value).apply {
            ReflectionHelpers.callInstanceMethod<Any?>(description, "setTimestamp",
                ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, id))
            if (sensitive) description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }

    @Test
    @Config(sdk = [30], application = ExpressRadarApp::class)
    fun coldStartupTabReturnDialogDismissalAndRefocusDoNotAccessClipBody() {
        CountingClipboard.reads = 0
        WorkManager.initialize(RuntimeEnvironment.getApplication(), Configuration.Builder().build())
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.setup().visible()
            advanceUi()
            val activity = controller.get()
            runBlocking { activity.radar.prepareDatabase() }
            advanceUi()
            val home = activity.window.decorView
            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip("SF1490827361542", 1))

            click(home, "＋ 手动添加")
            click(ShadowDialog.getLatestDialog().window!!.decorView, "取消")
            click(home, "采集")
            click(home, "取件")
            repeat(3) {
                controller.windowFocusChanged(false)
                controller.windowFocusChanged(true)
                advanceUi()
            }
            assertEquals(0, CountingClipboard.reads)

            click(home, "粘贴导入")
            assertEquals(1, CountingClipboard.reads)
            click(ShadowDialog.getLatestDialog().window!!.decorView, "取消")
            advanceUi()
            assertEquals(1, CountingClipboard.reads)
            assertTrue(runBlocking { activity.radar.repository.snapshot() }.isEmpty())
        }
    }

    @Test fun detailRendersShoppingButtonOnlyForSupportedSourceAndHandlesMissingApp() {
        for (source in listOf("com.xunmeng.pinduoduo", "com.android.mms", null)) {
            Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
                val activity = controller.create().get()
                val row = ParcelEntity("parcel", false, null, "YTO", "YT0000001234567",
                    "000523", "北门驿站", null, 100, LogisticsStatus.ARRIVED_STATION, 100, UserPickupState.WAITING_PICKUP, 100, 100,
                    sourceAppPackage = source)
                var notice: String? = null
                activity.setContent {
                    HyperTheme {
                        PickupDetailDialog(row, false, "", { notice = it }, pickup = {}, delete = {}, dismiss = {})
                    }
                }
                controller.start().resume().visible()
                advanceUi()
                val view = ShadowDialog.getLatestDialog().window!!.decorView
                val labels = buttons(view).flatMap { it.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
                assertTrue(labels.toString(), "复制取件码" in labels)
                if (source == "com.xunmeng.pinduoduo") {
                    assertTrue(labels.toString(), "打开拼多多" in labels)
                    click(view, "打开拼多多")
                    assertEquals("未找到可打开的拼多多", notice)
                } else {
                    assertFalse(labels.toString(), labels.any { it.startsWith("打开") })
                }
            }
        }
    }

    private fun buttons(view: View) = semantics(view).filter { it.getOrNull(SemanticsActions.OnClick) != null }

    private fun semantics(view: View): List<SemanticsConfiguration> {
        val composeView = view.allViews.single { it is RootForTest }
        val width = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        composeView.forceLayout()
        composeView.measure(width, height)
        composeView.layout(0, 0, 1080, 1920)
        val root = composeView as RootForTest
        return root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            .map { it.config }
    }

    private fun click(view: View, label: String) {
        val clickable = buttons(view)
        val config = clickable.singleOrNull {
            it.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        assertNotNull("Missing button $label among ${clickable.map { it.getOrNull(SemanticsProperties.Text) }}", config)
        assertTrue(config!![SemanticsActions.OnClick].action?.invoke() == true)
        advanceUi()
    }

    private fun advanceUi() {
        Snapshot.sendApplyNotifications()
        repeat(2) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
    }

    @Test fun checksConsentFocusAndSensitiveMetadataBeforeReading() {
        val session = ClipboardImportSession()
        var descriptions = 0
        var reads = 0
        var clip = clip("SF1490827361542", 1, sensitive = true)
        fun detect(enabled: Boolean, home: Boolean, focus: Boolean) = session.detect(enabled, home, focus,
            description = { descriptions++; clip.description }, read = { reads++; clip })

        repeat(5) {
            assertTrue(detect(UserPreferences().enabled(CaptureSwitch.CLIPBOARD_AUTO), true, true).isEmpty())
            assertTrue(detect(true, false, true).isEmpty())
            assertTrue(detect(true, true, false).isEmpty())
        }
        assertEquals(0, descriptions)
        assertEquals(0, reads)
        assertTrue(detect(true, true, true).isEmpty())
        assertEquals(0, reads)

        clip = clip("682491", 2)
        assertTrue(detect(true, true, true).isEmpty())
        assertTrue(detect(true, true, true).isEmpty())
        assertEquals(1, reads)

        clip = clip("1352467890123", 4)
        assertTrue(detect(true, true, true).isEmpty())
        assertEquals(2, reads)

        clip = clip("SF1490827361542", 3)
        assertTrue(detect(true, true, true).isEmpty())
        assertTrue(detect(true, true, true).isEmpty())
        assertEquals(3, reads)
    }

    @Test fun automaticDetectionUsesCustomRulesAndRetriesUnreadableTimestamp() {
        val session = ClipboardImportSession()
        val valid = clip("包裹已到，凭证：001923领取", 6)
        val rule = com.expressradar.hyper.capture.CustomPickupRule(
            name = "物流模板", keyword = "包裹", codePrefix = "凭证：", codeSuffix = "领取"
        )
        fun detect(read: () -> ClipData?) = session.detect(true, true, true, listOf(rule), { valid.description }, read)
        assertTrue(detect { throw SecurityException() }.isEmpty())
        assertTrue(detect { null }.isEmpty())
        assertTrue(detect { clip(" ", 6) }.isEmpty())
        assertTrue(detect { clip("不匹配时间戳", 7) }.isEmpty())
        assertEquals("001923", detect { valid }.single().pickupCode)
        assertTrue(detect { error("already read") }.isEmpty())
    }

    @Test fun explicitClipReadsOnlyFirstEmbeddedTextAndNeverResolvesUrisOrIntents() {
        assertEquals(ClipboardText.Ready("JT5291847362019"),
            clipboardText(ClipData.newHtmlText("rich", "JT5291847362019", "<b>JT5291847362019</b>")))
        assertEquals(ClipboardText.Unsupported,
            clipboardText(ClipData.newRawUri("uri", Uri.parse("content://fixture/123"))))
        assertEquals(ClipboardText.Unsupported, clipboardText(ClipData.newIntent("intent", Intent("fixture"))))
        val items = ClipData("mixed", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN), ClipData.Item(""))
        items.addItem(ClipData.Item("SF1490827361542"))
        assertEquals(ClipboardText.Empty, clipboardText(items))
        assertEquals(ClipboardText.Empty, clipboardText(null))
    }
}
