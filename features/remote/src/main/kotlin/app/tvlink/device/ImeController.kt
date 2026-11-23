package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.WriterAdmission
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.ImeAction
import app.tvlink.proto.idc.ImeFinishInput
import app.tvlink.proto.idc.ImeStartInput
import app.tvlink.proto.idc.ImeTextChange
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ImePrompt(
    val id: Long,
    val text: String,
    val hint: String,
)

class ImeController(
    private val idc: IdcAccess,
    private val connection: StateFlow<ConnectionChange>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Input(
        val id: Long,
        val source: IdcSessionRef,
        val writer: IdcWriter,
    ) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var latestText: String? = null
        var isFinishing = false
        var worker: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val prompt = MutableStateFlow<ImePrompt?>(null)
    val view: StateFlow<ImePrompt?> = prompt
    private var current: Input? = null
    private var nextPrompt = 0L
    private var isClosed = false
    private val subscription =
        idc.observeCommands(setOf(IdcConst.ID_IME_START_INPUT, IdcConst.ID_IME_FINISH_INPUT), ::observe)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.collect {
                synchronized(lock) {
                    if (current?.source != connection.value.context.session) clearInput()
                }
            }
        }
    }

    fun change(
        id: Long,
        text: String,
    ) {
        if (!text.fitsInput()) return
        synchronized(lock) {
            val input = liveInput(id) ?: return
            val shown = prompt.value ?: return
            input.latestText = text
            prompt.value = shown.copy(text = text)
            input.wake.trySend(Unit)
        }
    }

    fun finish(id: Long) {
        synchronized(lock) {
            val input = liveInput(id) ?: return
            input.isFinishing = true
            prompt.value = null
            input.wake.trySend(Unit)
        }
    }

    private fun liveInput(id: Long): Input? =
        current?.takeIf { it.id == id && !it.isFinishing && it.source == connection.value.context.session }

    private fun observe(observation: CommandObservation) {
        observation.use {
            synchronized(lock) {
                if (isClosed || observation.session != connection.value.context.session) return
                when (val packet = observation.packet) {
                    is ImeStartInput -> openInput(observation.session, packet)
                    is ImeFinishInput -> if (current?.source == observation.session) clearInput()
                    else -> Unit
                }
            }
        }
    }

    private fun openInput(
        source: IdcSessionRef,
        packet: ImeStartInput,
    ) {
        clearInput()
        if (!packet.initText.fitsInput() || !packet.hint.fitsInput()) return
        val writer = (idc.writer(source) as? WriterAdmission.Created)?.writer ?: return
        val input = Input(++nextPrompt, source, writer)
        current = input
        prompt.value = ImePrompt(input.id, packet.initText, packet.hint)
        input.worker =
            scope.launch {
                try {
                    drain(input)
                } finally {
                    writer.revoke()
                    synchronized(lock) {
                        if (current === input) {
                            current = null
                            prompt.value = null
                        }
                    }
                }
            }
    }

    private suspend fun drain(input: Input) {
        while (input.wake.receiveCatching().isSuccess) {
            while (true) {
                val packet =
                    synchronized(lock) {
                        if (current !== input || input.source != connection.value.context.session) return
                        val text = input.latestText.also { input.latestText = null }
                        when {
                            text != null -> ImeTextChange(text, text.length)
                            input.isFinishing -> ImeAction(-1)
                            else -> null
                        }
                    } ?: break
                val result = withTimeoutOrNull(3_000) { input.writer.writeCommand(packet) }
                if (result !is IdcConnection.WriteResult.Written || packet is ImeAction) return
            }
        }
    }

    private fun clearInput() {
        val input = current ?: return
        current = null
        prompt.value = null
        input.writer.revoke()
        input.latestText = null
        input.wake.close()
        input.worker?.cancel()
    }

    private fun String.fitsInput() = length <= 16_384 && toByteArray(Charsets.UTF_8).size <= 16_384

    fun destroy() {
        synchronized(lock) {
            isClosed = true
            clearInput()
        }
        subscription.close()
        scope.cancel()
    }

    suspend fun awaitStopped() = scope.coroutineContext.job.join()
}
