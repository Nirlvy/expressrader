package com.expressradar.hyper

import android.graphics.Rect
import android.graphics.Region
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.expressradar.hyper.capture.AccessibilityTreeSnapshot
import com.expressradar.hyper.capture.ScreenTextLogisticsExtractor
import com.expressradar.hyper.capture.matchingActiveRoot
import com.expressradar.hyper.data.local.LogisticsStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Suppress("DEPRECATION")
class AccessibilityCaptureTest {
    private val app = ScreenTextLogisticsExtractor.PINDUODUO
    private val bounds = Rect(0, 0, 400, 800)
    private val window = window(12)

    private fun window(id: Int, active: Boolean = true, type: Int = AccessibilityWindowInfo.TYPE_APPLICATION) =
        AccessibilityWindowInfo.obtain().also {
            shadowOf(it).apply {
                setId(id)
                setActive(active)
                setType(type)
            }
        }

    private fun node(value: String = "", visible: Boolean = true, rect: Rect = bounds,
                     owner: AccessibilityWindowInfo = window) = AccessibilityNodeInfo.obtain().apply {
        packageName = app
        text = value
        contentDescription = value
        isVisibleToUser = visible
        setBoundsInScreen(rect)
        shadowOf(this).setAccessibilityWindowInfo(owner)
    }

    private fun AccessibilityNodeInfo.add(vararg children: AccessibilityNodeInfo) {
        children.forEach { shadowOf(this).addChild(it) }
    }

    private suspend fun snapshot(root: AccessibilityNodeInfo) =
        AccessibilityTreeSnapshot.read(root, app, 12, Region(bounds))

    @Test fun activeRootMatchesEventEvenWhenWindowMetadataIsInactive() {
        val root = node(owner = window(12, active = false))
        assertSame(root, matchingActiveRoot(root, app, 12))
        assertNull(matchingActiveRoot(node(owner = window(13)), app, 12))
        val overlay = node(owner = window(12, type = AccessibilityWindowInfo.TYPE_SYSTEM)).apply {
            packageName = "com.android.systemui"
        }
        assertNull(matchingActiveRoot(overlay, app, 12))
        assertNull(matchingActiveRoot(root, ScreenTextLogisticsExtractor.TAOBAO, 12))
        assertNull(matchingActiveRoot(null, app, 12))
    }

    @Test fun excludesOffscreenHiddenAndSensitiveNodesBeforeReadingTheirText() = runBlocking {
        val onScreen = node("极兔速递 JT5291847362019")
        val hidden = node("立即登录", visible = false).apply { add(onScreen) }
        val offscreen = node("中通快递 78392018472910", rect = Rect(400, 0, 700, 800)).apply {
            add(node("旧标签页"))
        }
        val transparentTab = node("顺丰速运 SF1490827361542", visible = false)
        val password = node("密码字段").apply { isPassword = true; add(node("密码子树")) }
        val editable = node("输入字段").apply { isEditable = true; add(node("输入子树")) }
        val sensitive = node("敏感字段").apply { setAccessibilityDataSensitive(true); add(node("敏感子树")) }
        val differentWindow = node("同包异窗", owner = window(13))
        val root = node("物流详情").apply {
            add(hidden, node("取件码 001234"), offscreen, transparentTab, password, editable, sensitive, differentWindow)
        }
        val result = snapshot(root)
        assertFalse(result.truncated)
        assertEquals("物流详情\n极兔速递 JT5291847362019\n取件码 001234\n", result.root!!.visibleText())
        val fields = ScreenTextLogisticsExtractor.extract(app, result.root, result.truncated).single()
        assertEquals("JT5291847362019", fields.trackingNumber)
    }

    @Test fun overlappingFullScreenMapAndLogisticsDrawerAreBothReadable() = runBlocking {
        val map = node().apply { add(node("地图"), node("北京市已签收")) }
        val drawer = node().apply {
            add(node("查看物流"), node("极兔速递"), node("JT5291847362019"), node("复制"), node("提件码 001234"), node("青禾驿站"))
        }
        for (panels in listOf(arrayOf(map, drawer), arrayOf(drawer, map))) {
            val result = snapshot(node().apply { add(*panels) })
            assertFalse(result.truncated)
            assertEquals(11, result.nodeCount)
            assertTrue(result.root!!.visibleText().contains("地图"))
            val captured = ScreenTextLogisticsExtractor.extract(app, result.root, result.truncated).single()
            assertEquals("JT5291847362019", captured.trackingNumber)
            assertEquals("JT", captured.confirmedCarrierCode)
            assertEquals("青禾驿站", captured.pickupStation)
            assertEquals(LogisticsStatus.ARRIVED_STATION, captured.status)
        }
    }

    @Test fun smallerOverlappingPanelsAndNullChildSlotsDoNotCutOffTree() = runBlocking {
        val map = node(rect = Rect(8, 94, 400, 764)).apply { add(node("地图")) }
        val drawer = node(rect = Rect(0, 80, 400, 750)).apply {
            ReflectionHelpers.setField(shadowOf(this), "children",
                listOf(node("极兔速递"), null, node("JT5291847362019"), node("杭州市已到驿站"), node("取件码 001234")))
        }
        assertNull(drawer.getChild(1))
        val root = node("物流详情").apply { add(drawer, map) }
        val result = snapshot(root)
        assertFalse(result.truncated)
        assertEquals(8, result.nodeCount)
        val fields = ScreenTextLogisticsExtractor.extract(app, result.root!!, result.truncated).single()
        assertEquals("JT5291847362019", fields.trackingNumber)
        assertEquals(LogisticsStatus.ARRIVED_STATION, fields.status)
    }

    @Test fun eachTraversalLimitDisablesWholePageUniqueness() = runBlocking {
        val depth = node()
        var parent = depth
        repeat(36) { parent = node().also { child -> parent.add(child) } }
        val tooManyChildren = node().apply { add(*Array(101) { node() }) }
        val exceedsBudget = node().apply {
            repeat(17) { index ->
                add(node(rect = Rect(0, index * 40, 400, index * 40 + 40)).apply {
                    add(*Array(95) { node() })
                })
            }
        }
        for (limit in listOf(depth, tooManyChildren, exceedsBudget)) {
            val root = node("物流详情").apply { add(node("极兔速递 JT5291847362019"), limit) }
            val result = snapshot(root)
            assertTrue(result.truncated)
            assertTrue(ScreenTextLogisticsExtractor.extract(app, result.root!!, result.truncated).isEmpty())
        }
        val cardRoot = node("物流详情").apply {
            add(node("取件码 001234"), node("快递公司：中通"), tooManyChildren)
        }
        val truncated = snapshot(cardRoot)
        assertTrue(ScreenTextLogisticsExtractor.extract(app, truncated.root!!, truncated.truncated).isEmpty())
    }
}
