package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import app.tvlink.proto.idc.ImeAction
import app.tvlink.proto.idc.ImeFinishInput
import app.tvlink.proto.idc.ImeStartInput
import app.tvlink.proto.idc.ImeTextChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ImeControllerTest {
    @Test
    fun oldPromptCannotWriteOrFinishItsReplacement() =
        runBlocking<Unit> {
            val session = IdcSessionRef(1, 2)
            val connection = selectedConnection(session)
            val idc = ImeTestIdc()
            val ime = ImeController(idc, connection)
            try {
                idc.observe(session, ImeStartInput(initText = "A"))
                val old = assertNotNull(ime.view.value).id
                idc.observe(session, ImeStartInput(initText = "B"))
                val current = assertNotNull(ime.view.value).id

                ime.change(old, "late A")
                ime.finish(old)
                idc.observe(IdcSessionRef(1, 1), ImeFinishInput())
                ime.change(current, "汉".repeat(6000))
                assertEquals("B", ime.view.value?.text)

                ime.change(current, "B2")
                ime.finish(current)
                assertNull(ime.view.value)
                assertEquals("B2", assertIs<ImeTextChange>(idc.nextWrite().packet).text)
                assertIs<ImeAction>(idc.nextWrite().packet)
            } finally {
                ime.destroy()
                ime.awaitStopped()
            }
        }

    @Test
    fun idcSessionChangeClearsTheOldPromptAndRoutesNewEditsToTheReplacement() =
        runBlocking<Unit> {
            val oldSession = IdcSessionRef(1, 2)
            val replacement = IdcSessionRef(1, 3)
            val connection = selectedConnection(oldSession)
            val idc = ImeTestIdc()
            val ime = ImeController(idc, connection)
            try {
                idc.observe(oldSession, ImeStartInput(initText = "old"))
                val oldPrompt = assertNotNull(ime.view.value)
                val selected = connection.value
                connection.value = selected.copy(context = selected.context.copy(session = replacement))
                withTimeout(2_000) { ime.view.first { it == null } }

                idc.observe(oldSession, ImeStartInput(initText = "late"))
                assertNull(ime.view.value)
                idc.observe(replacement, ImeStartInput(initText = "new"))
                val newPrompt = assertNotNull(ime.view.value)
                ime.change(oldPrompt.id, "late edit")
                ime.finish(oldPrompt.id)
                idc.observe(oldSession, ImeFinishInput())
                assertEquals(newPrompt, ime.view.value)

                ime.change(newPrompt.id, "new edit")
                ime.finish(newPrompt.id)
                val edit = idc.nextWrite()
                assertEquals(replacement, edit.session)
                assertEquals("new edit", assertIs<ImeTextChange>(edit.packet).text)
                val finish = idc.nextWrite()
                assertEquals(replacement, finish.session)
                assertIs<ImeAction>(finish.packet)
            } finally {
                ime.destroy()
                ime.awaitStopped()
            }
        }

    @Test
    fun oversizedStartInputIsRejectedBeforeReservingAWriter() =
        runBlocking {
            val session = IdcSessionRef(1, 2)
            val idc = ImeTestIdc()
            val ime = ImeController(idc, selectedConnection(session))
            try {
                idc.observe(session, ImeStartInput(initText = "汉".repeat(5_462)))
                assertNull(ime.view.value)
                idc.observe(session, ImeStartInput(hint = "x".repeat(16_385)))
                assertNull(ime.view.value)
                assertEquals(emptyList(), idc.writerSessions)

                idc.observe(session, ImeStartInput(initText = "accepted", hint = "Hint"))
                val prompt = assertNotNull(ime.view.value)
                assertEquals("accepted", prompt.text)
                assertEquals("Hint", prompt.hint)
                assertEquals(listOf(session), idc.writerSessions)
            } finally {
                ime.destroy()
                ime.awaitStopped()
            }
        }

    private fun selectedConnection(session: IdcSessionRef): MutableStateFlow<ConnectionChange> {
        val target = DeviceTarget("127.0.0.1")
        return MutableStateFlow(
            ConnectionChange(
                SelectionSnapshot(selectionId = session.selectionId, target = target),
                IdcContext(SelectedTarget(session.selectionId, target), session),
            ),
        )
    }
}

private class ImeTestIdc : IdcAccess {
    data class Write(
        val session: IdcSessionRef,
        val packet: IdcPacket,
    )

    val writerSessions = mutableListOf<IdcSessionRef>()
    private val writes = Channel<Write>(8)
    private var sink: ((CommandObservation) -> Unit)? = null

    override fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable {
        this.sink = sink
        return AutoCloseable { this.sink = null }
    }

    override fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable = AutoCloseable {}

    override fun writer(session: IdcSessionRef): WriterAdmission {
        writerSessions.add(session)
        return WriterAdmission.Created(
            object : IdcWriter {
                override suspend fun writeCommand(packet: IdcPacket): IdcConnection.WriteResult {
                    writes.send(Write(session, packet))
                    return IdcConnection.WriteResult.Written(0)
                }

                override suspend fun writeModule(
                    module: ModuleRef,
                    payload: ByteArray,
                ): IdcConnection.WriteResult = error("IME writes commands")

                override fun revoke() = Unit
            },
        )
    }

    override fun suspectUnresponsive(session: IdcSessionRef) = Unit

    fun observe(
        session: IdcSessionRef,
        packet: IdcPacket,
    ) = checkNotNull(sink)(CommandObservation(session, packet))

    suspend fun nextWrite(): Write = withTimeout(2_000) { writes.receive() }
}
