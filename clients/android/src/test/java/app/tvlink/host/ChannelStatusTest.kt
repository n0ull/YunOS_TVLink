package app.tvlink.host

import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelStatusTest {
    @Test
    fun waitingShowsRoundedSecondsUntilRetry() {
        val view = ChannelView(phase = ChannelPhase.RETRYING, retryAtMillis = 5_000)

        assertEquals("重试中，5 秒后重试", view.statusText(1))
        assertEquals("重试中，1 秒后重试", view.statusText(4_999))
        assertEquals("重试中", view.statusText(5_000))
        assertEquals("重试中", view.copy(retryAtMillis = null).statusText(5_000))
    }

    @Test
    fun initialFailureAndExhaustionHaveDistinctStatus() {
        val view = ChannelView(phase = ChannelPhase.UNAVAILABLE)

        assertEquals("连接失败", view.copy(failure = ChannelFailure.FIRST_CONNECT_FAILED).statusText(0))
        assertEquals("不可用", view.copy(failure = ChannelFailure.RETRIES_EXHAUSTED).statusText(0))
    }
}
