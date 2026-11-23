package app.tvlink.ui

import app.tvlink.device.AsrTextService
import app.tvlink.device.ConnectionChange
import app.tvlink.device.RcController
import app.tvlink.device.RemoteFailureReason
import app.tvlink.device.TextSubmission
import app.tvlink.proto.ib.RcKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class RemoteFeature(
    scope: CoroutineScope,
    private val connection: StateFlow<ConnectionChange>,
    private val rc: RcController,
    private val asr: AsrTextService,
    private val permitsTarget: (Long) -> Boolean,
    private val showNotice: (String) -> Unit,
) {
    init {
        scope.launch(Dispatchers.Default) {
            rc.state.map { it.currentApp }.distinctUntilChanged().collect { app ->
                if (app != null) showNotice("电视当前应用: $app")
            }
        }
        scope.launch(Dispatchers.Default) {
            rc.state.map { it.failure }.distinctUntilChanged().collect { failure ->
                if (failure == null) return@collect
                if (connection.value.snapshot.selectionId != failure.selectionId) return@collect
                if (!permitsTarget(failure.selectionId)) return@collect
                showNotice(
                    when (failure.reason) {
                        RemoteFailureReason.BUSY -> "输入正忙，请稍后重新操作"
                        RemoteFailureReason.NOT_SENT -> "输入未发送，请重试"
                        RemoteFailureReason.UNCONFIRMED -> "输入发送失败，电视执行结果未确认，请检查连接"
                    },
                )
            }
        }
        scope.launch(Dispatchers.Default) {
            asr.delivery.collect { result ->
                if (result != null && result.source.session == connection.value.context.session) {
                    showNotice(if (result.isSubmitted) "语音指令已写出，电视执行未确认" else "语音指令发送结果未确认")
                }
            }
        }
    }

    fun keyClick(
        key: RcKey,
        expectedSelectionId: Long,
    ) {
        if (connection.value.context.session == null && !rc.state.value.isIbReady) {
            showNotice("未连接电视，按键未发送")
            return
        }
        rc.keyClick(key, expectedSelectionId)
    }

    fun voiceText(
        text: String,
        expectedSelectionId: Long,
    ) {
        when (asr.sendText(text, expectedSelectionId)) {
            TextSubmission.ACCEPTED -> Unit
            TextSubmission.BUSY -> showNotice("上一条语音指令仍在发送")
            TextSubmission.UNAVAILABLE -> showNotice("当前电视的语音模块不可用")
            TextSubmission.INVALID_INPUT -> showNotice("语音指令为空或过长")
        }
    }
}
