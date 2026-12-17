package app.tvlink.host

import app.tvlink.app.ScreenshotView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScreenshotHostPanelTest {
    @Test
    fun singleShotLeavesThePictureUnclutteredWhenItArrives() {
        val pending = ScreenshotView(planned = 1, running = true)
        assertEquals("正在截取…", pending.progressLabel())
        assertNull(pending.copy(received = 1, running = false).progressLabel())
        assertEquals("0 / 1 · 等待超时", pending.copy(running = false, endReason = "等待超时").progressLabel())
    }

    @Test
    fun burstDistinguishesProgressCancellationAndCompletion() {
        val burst = ScreenshotView(planned = 5, received = 2, running = true)
        assertEquals("连拍 2 / 5", burst.progressLabel())
        assertEquals("2 / 5 · 已取消", burst.copy(running = false, endReason = "已取消").progressLabel())
        assertEquals("连拍完成 5 / 5", burst.copy(received = 5, running = false).progressLabel())
    }
}
