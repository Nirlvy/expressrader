package com.expressradar.hyper.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.SourceType
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.data.repository.CaptureOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.expressradar.hyper.radar
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class AccessibilityCapture(
    val at: Long, val nodeCount: Int, val matchedCount: Int, val insertedCount: Int, val updatedCount: Int
)

class ClosedAppAccessibilityService : AccessibilityService() {
    private var pending: Job? = null
    private val feedback = CaptureFeedback()

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val app = event.packageName?.toString() ?: return
        if (app !in ScreenTextLogisticsExtractor.allowedPackages || event.windowId < 0) return
        val windowId = event.windowId
        pending?.cancel()
        pending = radar.scope.launch {
            delay(350L)
            readCurrentWindow(app, windowId)
        }
    }

    private suspend fun readCurrentWindow(app: String, windowId: Int) {
        if (!radar.prefs.current().enabled(CaptureSwitch.ACCESSIBILITY)) return
        val root = matchingActiveRoot(rootInActiveWindow, app, windowId) ?: return
        val region = Region().apply {
            if (Build.VERSION.SDK_INT >= 30) root.window?.getRegionInScreen(this)
            if (isEmpty) set(Rect().also(root::getBoundsInScreen))
        }
        val snapshot = AccessibilityTreeSnapshot.read(root, app, windowId, region)
        suspend fun isCurrent(): Boolean {
            currentCoroutineContext().ensureActive()
            return radar.prefs.current().enabled(CaptureSwitch.ACCESSIBILITY) &&
                matchingActiveRoot(rootInActiveWindow, app, windowId) != null
        }
        if (!isCurrent()) return
        val fields = snapshot.root?.let { ScreenTextLogisticsExtractor.extract(app, it, snapshot.truncated) }.orEmpty()
        val now = System.currentTimeMillis()
        radar.prepareDatabase()
        val outcome = radar.repository.captureOutcome(fields.map {
            Observation(SourceType.ACCESSIBILITY, "$app:${it.trackingNumber}", it, now)
        }, beforeWrite = ::isCurrent)
        val carrier = fields.singleOrNull()?.let { Carrier.fromCode(it.confirmedCarrierCode) }?.label
        if (outcome.insertedParcels > 0 || outcome.updatedParcels > 0) radar.refresh()
        if (isCurrent()) diagnostics.value = AccessibilityCapture(now, snapshot.nodeCount, outcome.matchedParcelIds.size,
            outcome.insertedParcels, outcome.updatedParcels)
        withContext(Dispatchers.Main) {
            feedback.message(outcome, carrier, SystemClock.elapsedRealtime())?.let {
                Toast.makeText(applicationContext, it, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onInterrupt() { pending?.cancel() }

    override fun onDestroy() {
        pending?.cancel()
        super.onDestroy()
    }

    companion object {
        private val diagnostics = MutableStateFlow<AccessibilityCapture?>(null)
        internal val lastCapture = diagnostics.asStateFlow()
    }
}

internal class CaptureFeedback {
    private val lastShown = mutableMapOf<String, Long>()

    fun message(outcome: CaptureOutcome, carrier: String?, now: Long): String? {
        lastShown.entries.removeAll { now - it.value >= 15_000L }
        val ready = outcome.matchedParcelIds.filterNot(lastShown::containsKey)
        if (ready.isEmpty()) return null
        ready.forEach { lastShown[it] = now }
        return if (outcome.insertedParcels > 0 || outcome.updatedParcels > 0) {
            if (carrier == null) "速递雷达：已捕获包裹" else "速递雷达：已捕获${carrier}快递"
        } else "该快递已经保存过"
    }
}

internal fun matchingActiveRoot(root: AccessibilityNodeInfo?, app: String, windowId: Int) =
    root?.takeIf {
        app in ScreenTextLogisticsExtractor.allowedPackages &&
            it.windowId == windowId && it.packageName?.toString() == app
    }

internal data class AccessibilityTreeSnapshot(val root: ScreenNode?, val truncated: Boolean, val nodeCount: Int) {
    companion object {
        suspend fun read(root: AccessibilityNodeInfo, app: String, windowId: Int, region: Region): AccessibilityTreeSnapshot {
            var nodeCount = 1
            var truncated = false

            fun eligible(node: AccessibilityNodeInfo): Boolean =
                node.windowId == windowId && node.packageName?.toString() == app &&
                    !node.isPassword && !node.isEditable &&
                    (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)

            suspend fun visit(node: AccessibilityNodeInfo, depth: Int, parentRegion: Region): ScreenNode? {
                currentCoroutineContext().ensureActive()
                val visible = node.isVisibleToUser
                val bounds = Rect().also(node::getBoundsInScreen)
                // An invisible layout container can have no bounds. Once bounds exist, descendants
                // still have to be inside its on-screen area.
                val childRegion = if (!visible && bounds.isEmpty) parentRegion else Region(parentRegion).apply {
                    if (!op(bounds, Region.Op.INTERSECT)) return null
                }
                // Only Pinduoduo uses the additional text surfaced by the new service flag.
                val includeText = visible &&
                    (app == ScreenTextLogisticsExtractor.PINDUODUO || node.isImportantForAccessibility)
                val text = if (includeText) {
                    (node.text?.takeUnless(CharSequence::isBlank) ?: node.contentDescription)?.let { value ->
                        val end = minOf(value.length, 240)
                        value.subSequence(0, end).toString() + if (value.length > end) TRUNCATED_TEXT_BOUNDARY else ""
                    }.orEmpty()
                } else ""
                val count = node.childCount
                if (count > 100) truncated = true
                val children = buildList {
                    for (index in 0 until minOf(count, 100)) {
                        currentCoroutineContext().ensureActive()
                        val child = node.getChild(index) ?: continue
                        if (depth == 36 || nodeCount == 1500) {
                            truncated = true
                            break
                        }
                        nodeCount++
                        if (eligible(child)) visit(child, depth + 1, childRegion)?.let { add(it) }
                    }
                }
                if (!visible && children.isEmpty()) return null
                return ScreenNode(text, children, includeText && node.collectionInfo != null,
                    includeText && node.collectionItemInfo != null)
            }

            val tree = if (eligible(root)) visit(root, 0, region) else null
            return AccessibilityTreeSnapshot(tree, truncated, nodeCount)
        }
    }
}
