package com.expressradar.hyper.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri

internal data class QuickJumpShortcut(
    val packageName: String,
    val appLabel: String,
    val preferredUris: List<String> = emptyList()
) {
    val label: String get() = "打开$appLabel"
}

internal val quickJumpShortcuts = listOf(
    QuickJumpShortcut("com.taobao.taobao", "淘宝"),
    QuickJumpShortcut("com.xunmeng.pinduoduo", "拼多多"),
    QuickJumpShortcut("com.jingdong.app.mall", "京东"),
    QuickJumpShortcut("com.ss.android.ugc.aweme", "抖音"),
    QuickJumpShortcut("com.cainiao.wireless", "菜鸟")
)

private fun QuickJumpShortcut.viewIntent(uri: String): Intent =
    Intent(Intent.ACTION_VIEW, uri.toUri()).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

internal fun installedQuickJumpShortcuts(
    context: Context, shortcuts: List<QuickJumpShortcut> = quickJumpShortcuts
): List<QuickJumpShortcut> {
    val pm = context.packageManager
    return shortcuts.filter { shortcut ->
        shortcut.preferredUris.any { uri ->
            pm.resolveActivity(shortcut.viewIntent(uri), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName == shortcut.packageName
        } || pm.getLaunchIntentForPackage(shortcut.packageName) != null
    }
}

internal fun launchQuickJumpShortcut(context: Context, shortcut: QuickJumpShortcut): Boolean {
    if (shortcut.preferredUris.any { launchIntent(context, shortcut.viewIntent(it)) }) return true
    val launcher = try {
        context.packageManager.getLaunchIntentForPackage(shortcut.packageName)
    } catch (_: SecurityException) {
        null
    } ?: return false
    return launchIntent(context, launcher.setPackage(shortcut.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
