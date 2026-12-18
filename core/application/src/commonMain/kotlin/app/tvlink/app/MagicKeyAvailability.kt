package app.tvlink.app

import app.tvlink.link.DeviceSelection
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst

/** The original remote requires both TV packages. Each IDC session gets exactly one query per package. */
internal class MagicKeyAvailability(
    private val selection: DeviceSelection,
) {
    private var selectionId = 0L
    private var sessionId = 0L
    private val installed = mutableSetOf<String>()
    val confirmed: Boolean get() = installed.size == packages.size

    private val subscription =
        selection.observeIdcInboundFiltered(IdcInboundFilter(packetId = IdcConst.ID_CMD_PACKAGE_INFO_RESP)) { event ->
            if (event is IdcInboundEvent.Command) onResponse(event)
        }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
    ) {
        val activeSession = if (connected) idcSessionId else 0L
        if (this.selectionId == selectionId && sessionId == activeSession) return
        this.selectionId = selectionId
        sessionId = activeSession
        installed.clear()
        if (!connected) return

        for ((id, name) in packages) {
            val body = IdcCodec.encodePackageInfoRequestBody(name, id)
            val write = selection.writeIdcFrame(selectionId, sessionId, IdcConst.ID_CMD_PACKAGE_INFO_REQ, body)
            if (write is IdcFrameAdmission.Accepted) {
                write.handle.result.invokeOnCompletion { write.handle.release() }
            }
        }
    }

    private fun onResponse(command: IdcInboundEvent.Command) {
        if (command.selectionId != selectionId || command.idcSessionId != sessionId) return
        val reply = runCatching { IdcCodec.decodePackageInfoResponseBody(command.body) }.getOrNull() ?: return
        if (packages[reply.cmdReqId] != reply.packageName) return
        if (reply.existed) installed.add(reply.packageName) else installed.remove(reply.packageName)
    }

    fun close() {
        installed.clear()
        subscription.close()
    }

    private companion object {
        val packages = mapOf(1 to "com.yunos.tv.mpanel", 2 to "com.yunos.tv.alitvasr")
    }
}
