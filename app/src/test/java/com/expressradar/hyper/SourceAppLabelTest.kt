package com.expressradar.hyper

import com.expressradar.hyper.ui.sourceAppLabel
import org.junit.Assert.*
import org.junit.Test

class SourceAppLabelTest {
    @Test fun opensOnlyTheFiveSupportedSourcePackages() {
        assertEquals("拼多多", sourceAppLabel("com.xunmeng.pinduoduo"))
        assertEquals("淘宝", sourceAppLabel("com.taobao.taobao"))
        assertEquals("京东", sourceAppLabel("com.jingdong.app.mall"))
        assertEquals("抖音", sourceAppLabel("com.ss.android.ugc.aweme"))
        assertEquals("菜鸟", sourceAppLabel("com.cainiao.wireless"))
        assertNull(sourceAppLabel(null))
        assertNull(sourceAppLabel("com.android.mms"))
        assertNull(sourceAppLabel("com.eg.android.AlipayGphone"))
    }
}
