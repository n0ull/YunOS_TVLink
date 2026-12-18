package app.n0ull140.tvlink.host

import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import app.tvlink.app.SettingsView
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelStatusTest {
    @Test
    fun editingAnAddressClearsOldErrorsWithoutLosingTheTarget() {
        val ip = "192.168.1.109"
        val failed = ChannelView(phase = ChannelPhase.UNAVAILABLE, failure = ChannelFailure.FIRST_CONNECT_FAILED)
        val state = AppSnapshot(idc = failed, ib = failed, settings = SettingsView(ip = ip))
        assertEquals("重试", state.addressFeedback(ip, submitted = true).action)
        assertEquals(AddressFeedback(), state.addressFeedback(ip, submitted = false))
        assertEquals(AddressFeedback(), state.addressFeedback("192.168.1.108", submitted = true))

        val invalid = state.copy(manualInputError = "地址格式不正确")
        assertEquals("地址格式不正确", invalid.addressFeedback("bad", submitted = true).error)
        assertEquals(AddressFeedback(), invalid.addressFeedback("bad", submitted = false))
    }

    @Test
    fun onePendingChannelKeepsTheManualAttemptInProgress() {
        val ip = "192.168.1.108"
        val state =
            AppSnapshot(
                settings = SettingsView(ip = ip),
                idc = ChannelView(phase = ChannelPhase.UNAVAILABLE),
                ib = ChannelView(phase = ChannelPhase.CONNECTING),
            )
        assertEquals(AddressFeedback("正在连接…", pending = true), state.addressFeedback(" $ip ", submitted = true))
    }

    @Test
    fun onlyFailedOrWaitingChannelsOfferReconnect() {
        val retryable = ChannelPhase.entries.filter { ChannelView(phase = it).canRetry }
        assertEquals(setOf(ChannelPhase.RETRYING, ChannelPhase.UNAVAILABLE), retryable.toSet())
    }

    @Test
    fun partialConnectionNamesTheAffectedChannel() {
        val online = ChannelView(phase = ChannelPhase.CONNECTED)
        val failed = ChannelView(phase = ChannelPhase.UNAVAILABLE)
        val waiting = ChannelView(phase = ChannelPhase.RETRYING)
        val ready = AppSnapshot(idc = online, ib = online)
        assertEquals("已连接", ready.connectionSummary())
        assertEquals("遥控通道 · 不可用", ready.copy(ib = failed).connectionSummary())
        assertEquals("电视控制通道 · 重试中", ready.copy(idc = waiting).connectionSummary())
        assertEquals("正在重连", AppSnapshot(idc = failed, ib = waiting).connectionSummary())
        assertEquals("连接已断开，点此重连", AppSnapshot(idc = failed, ib = failed).connectionSummary())
    }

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
