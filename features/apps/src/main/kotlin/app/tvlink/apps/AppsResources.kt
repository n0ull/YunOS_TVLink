package app.tvlink.apps

import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcPacket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** IDC writes keep their reservation until the real receipt settles, even after a local timeout. */
internal class AppsResources(
    private val idc: IdcAccess,
    private val clock: MonotonicClock,
    dispatcher: CoroutineDispatcher,
) {
    class Slot(
        val writer: IdcWriter,
        val isList: Boolean,
    ) {
        internal var isWriting = false
        internal var isRetired = false
    }

    sealed interface Admission {
        data class Created(
            val slot: Slot,
        ) : Admission

        data class Rejected(
            val problem: AppsProblem,
        ) : Admission
    }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val slots = mutableSetOf<Slot>()
    private val timers = mutableSetOf<Job>()
    private val writes = mutableSetOf<Job>()
    private var isClosed = false

    fun reserve(
        session: IdcSessionRef,
        isList: Boolean,
    ): Admission =
        synchronized(lock) {
            if (isClosed) return@synchronized Admission.Rejected(AppsProblem.NOT_READY)
            val count = slots.count { it.isList == isList }
            val limit = if (isList) 1 else 8
            if (count >= limit) return@synchronized Admission.Rejected(AppsProblem.BUSY)
            when (val result = idc.writer(session)) {
                is WriterAdmission.Created -> Admission.Created(Slot(result.writer, isList).also { slots.add(it) })
                WriterAdmission.Busy -> Admission.Rejected(AppsProblem.BUSY)
                WriterAdmission.Unavailable -> Admission.Rejected(AppsProblem.NO_CONNECTION)
            }
        }

    fun command(
        slot: Slot,
        packet: IdcPacket,
        completed: (IdcConnection.WriteResult) -> Unit,
    ) = write(slot, { it.writeCommand(packet) }, completed)

    fun module(
        slot: Slot,
        ref: ModuleRef,
        payload: ByteArray,
        completed: (IdcConnection.WriteResult) -> Unit,
    ) = write(slot, { it.writeModule(ref, payload) }, completed)

    private fun write(
        slot: Slot,
        send: suspend (IdcWriter) -> IdcConnection.WriteResult,
        completed: (IdcConnection.WriteResult) -> Unit,
    ) {
        val job =
            synchronized(lock) {
                if (isClosed || slot.isRetired) return
                check(!slot.isWriting)
                slot.isWriting = true
                scope
                    .launch(start = CoroutineStart.LAZY) {
                        val result =
                            try {
                                send(slot.writer)
                            } catch (error: Exception) {
                                IdcConnection.WriteResult.Failed(error.javaClass.simpleName)
                            }
                        synchronized(lock) {
                            slot.isWriting = false
                            if (slot.isRetired) slots.remove(slot)
                        }
                        completed(result)
                    }.also { writeJob ->
                        writes.add(writeJob)
                        writeJob.invokeOnCompletion { synchronized(lock) { writes.remove(writeJob) } }
                    }
            }
        job.start()
    }

    fun at(
        deadline: Long,
        due: () -> Unit,
    ): Job {
        val job =
            synchronized(lock) {
                scope
                    .launch(start = CoroutineStart.LAZY) {
                        clock.waitUntil(deadline)
                        due()
                    }.also { timer ->
                        timers.add(timer)
                        timer.invokeOnCompletion { synchronized(lock) { timers.remove(timer) } }
                        if (isClosed) timer.cancel()
                    }
            }
        job.start()
        return job
    }

    fun retire(slot: Slot) {
        synchronized(lock) {
            slot.isRetired = true
            slot.writer.revoke()
            if (!slot.isWriting) slots.remove(slot)
        }
    }

    fun beginClose() {
        synchronized(lock) {
            isClosed = true
            slots.toList().forEach(::retire)
            timers.toList().forEach { it.cancel() }
        }
    }

    suspend fun close(deadline: Long): CloseReport {
        beginClose()
        while (true) {
            val count = synchronized(lock) { slots.size + timers.size + writes.size }
            if (count == 0) {
                scope.cancel()
                return CloseReport.Closed
            }
            if (clock.now() >= deadline) return CloseReport.Failed("Apps", count)
            delay(10)
        }
    }

    suspend fun awaitStopped() {
        while (synchronized(lock) { slots.isNotEmpty() || timers.isNotEmpty() || writes.isNotEmpty() }) delay(10)
        scope.cancel()
    }
}
