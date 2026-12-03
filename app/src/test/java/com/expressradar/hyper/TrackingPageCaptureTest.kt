package com.expressradar.hyper

import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.ui.TrackingCaptureResult
import com.expressradar.hyper.ui.TrackingPageCapture
import com.expressradar.hyper.ui.WebTrackingSource
import com.expressradar.hyper.ui.pollTrackingPage
import com.expressradar.hyper.ui.source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TrackingPageCaptureTest {
    private val number = "JT5291847362019"
    private val result = "物流轨迹\n运单号：$number\n2025-11-27 14:15:30 杭州市已签收"
    private val baiduResultUrl = "https://m.baidu.com/s"

    @Test fun automaticReadAndManualSyncShareOneReadAndStoreAtATime() = runTest {
        val capture = TrackingPageCapture(number, WebTrackingSource.BAIDU)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val autoWrite = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val auto = async {
            capture.capture(baiduResultUrl, automatic = true, current = { true }, read = {
                started.complete(Unit)
                release.await()
                result
            }, save = {
                autoWrite.complete(Unit)
                finishWrite.await()
                assertEquals("杭州", it.single().city)
                1
            })
        }
        started.await()
        suspend fun manual() = capture.capture(baiduResultUrl, false, { true }, { error("Concurrent script read") }) {
            error("Concurrent write")
        }
        assertNull(manual())
        release.complete(Unit)
        autoWrite.await()
        assertNull(manual())
        finishWrite.complete(Unit)
        assertEquals(TrackingCaptureResult.Stored(1), auto.await())
        assertEquals(TrackingCaptureResult.Stored(0), capture.capture(baiduResultUrl, false, { true }, { result }) { 0 })
    }

    @Test fun reorderedCallbacksAndUnchangedShellNeverWriteNodes() = runTest {
        val capture = TrackingPageCapture(number, WebTrackingSource.BAIDU)
        var current = true
        var writes = 0
        assertEquals(TrackingCaptureResult.NoTracking, capture.capture(baiduResultUrl, true, { current }, { "查询中" }) { ++writes })
        assertNull(capture.capture(baiduResultUrl, true, { current }, { "查询中" }) { ++writes })
        capture.capture(baiduResultUrl, true, { current }, read = { current = false; result }) { ++writes }
        assertEquals(0, writes)
        current = true
        assertEquals(TrackingCaptureResult.Stored(1), capture.capture(baiduResultUrl, true, { current }, { result }) { ++writes })
    }

    @Test fun shoppingOrderListsReadAndStoreNothingThroughEitherSyncMode() = runTest {
        for (account in WebAccount.entries) {
            val capture = TrackingPageCapture(number, account.source)
            assertNull(capture.resultUrl(account.url))
            var reads = 0
            var writes = 0
            for (automatic in listOf(true, false)) {
                assertNull(capture.capture(account.url, automatic, { true }, read = {
                    reads++
                    "查看物流\n$result"
                }) { ++writes })
            }
            assertEquals(0, reads)
            assertEquals(0, writes)
        }
    }

    @Test fun allCourierOfficialPagesStayBrowseOnly() = runTest {
        for (carrier in com.expressradar.hyper.capture.Carrier.entries) {
            val capture = TrackingPageCapture(number, WebTrackingSource.OFFICIAL, carrier)
            assertNull(capture.resultUrl(carrier.officialUrl))
            assertNull(capture.capture(carrier.officialUrl, false, { true },
                { error("Browse-only site read") }, { error("Browse-only site wrote") }))
        }
    }

    @Test fun pollingStopsAtThirtySecondsOrOnFirstSuccessfulCaptureAndCancelsItsRead() = runTest {
        var calls = 0
        pollTrackingPage(30_000, { false }) { calls++ }
        assertEquals(15, calls)
        calls = 0
        pollTrackingPage(30_000, { calls == 2 }) { calls++ }
        assertEquals(2, calls)
        var completed = false
        pollTrackingPage(30_000, { false }) {
            delay(31_000)
            completed = true
        }
        assertFalse(completed)
    }
}
