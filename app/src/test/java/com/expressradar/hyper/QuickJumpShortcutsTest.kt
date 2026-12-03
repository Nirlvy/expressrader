package com.expressradar.hyper

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import com.expressradar.hyper.ui.QuickJumpShortcut
import com.expressradar.hyper.ui.installedQuickJumpShortcuts
import com.expressradar.hyper.ui.launchQuickJumpShortcut
import com.expressradar.hyper.ui.openQuickJumpFromTrack
import com.expressradar.hyper.ui.quickJumpShortcuts
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class QuickJumpShortcutsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val packages get() = shadowOf(context.packageManager)
    private val douyin = quickJumpShortcuts.single { it.packageName == "com.ss.android.ugc.aweme" }
    private val cainiao = quickJumpShortcuts.single { it.packageName == "com.cainiao.wireless" }

    @Test fun onlyInstalledCoreAppsAreDisplayedOnAndroid11() {
        assertTrue(installedQuickJumpShortcuts(context).isEmpty())
        addLauncher(douyin)
        addLauncher(cainiao)
        assertEquals(listOf("打开抖音", "打开菜鸟"), installedQuickJumpShortcuts(context).map { it.label })
        assertEquals(5, quickJumpShortcuts.map { it.packageName }.distinct().size)
        assertTrue(quickJumpShortcuts.all { it.preferredUris.isEmpty() })
    }

    @Test fun visibilityAcceptsAResolvableSamePackageViewEvenWithoutALauncher() {
        val shortcut = douyin.copy(preferredUris = listOf("quickjump-test://orders"))
        addViewer("com.example.unrelated")
        assertNull(context.packageManager.getLaunchIntentForPackage(shortcut.packageName))
        assertTrue(installedQuickJumpShortcuts(context, listOf(shortcut)).isEmpty())
        addViewer(shortcut.packageName)
        assertEquals(listOf(shortcut), installedQuickJumpShortcuts(context, listOf(shortcut)))
    }

    @Test fun failedUrisArePackageScopedAndFallBackToTheSameLaunchPackage() {
        val shortcut = douyin.copy(preferredUris = listOf("quickjump-test://first", "quickjump-test://second"))
        val launcher = addLauncher(shortcut)
        val attempts = mutableListOf<Intent>()
        val runner = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                attempts.add(Intent(intent))
                if (intent.data == null) return
                if (intent.data?.host == "first") throw ActivityNotFoundException()
                throw SecurityException()
            }
        }
        assertTrue(launchQuickJumpShortcut(runner, shortcut))
        assertEquals(listOf(Intent.ACTION_VIEW, Intent.ACTION_VIEW, Intent.ACTION_MAIN), attempts.map { it.action })
        assertEquals(shortcut.preferredUris, attempts.take(2).map { it.dataString })
        assertTrue(attempts.all { it.`package` == shortcut.packageName && it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 })
        assertEquals(launcher, attempts.last().component)
    }

    @Test fun uninstalledOrDisabledEntryReportsFailureAndRefreshes() {
        val launcher = addLauncher(cainiao)
        assertEquals(listOf(cainiao), installedQuickJumpShortcuts(context))
        packages.clearIntentFilterForActivity(launcher)
        packages.removePackage(cainiao.packageName)
        val messages = mutableListOf<String>()
        var refreshed = 0
        openQuickJumpFromTrack(context, cainiao, { messages.add(it) }) {
            refreshed++
            assertTrue(installedQuickJumpShortcuts(context).isEmpty())
        }
        addLauncher(cainiao)
        val runner = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                throw SecurityException()
            }
        }
        openQuickJumpFromTrack(runner, cainiao, { messages.add(it) }) { refreshed++ }
        assertEquals(2, refreshed)
        assertEquals(List(2) { "无法打开菜鸟，可能已卸载或禁用" }, messages)
    }

    private fun addLauncher(shortcut: QuickJumpShortcut): ComponentName {
        val activity = ComponentName(shortcut.packageName, "com.example.Launcher")
        packages.addActivityIfNotPresent(activity)
        packages.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
        return activity
    }

    private fun addViewer(packageName: String) {
        val activity = ComponentName(packageName, "com.example.Viewer")
        packages.addActivityIfNotPresent(activity)
        packages.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("quickjump-test")
        })
    }
}
