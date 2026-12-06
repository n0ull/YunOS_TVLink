package app.tvlink.link

import app.tvlink.protocol.IdcDeviceInfo
import app.tvlink.protocol.IdcLoginType
import app.tvlink.protocol.IdcTransport

enum class LanePhase { IDLE, CONNECTING, CONNECTED, UNAVAILABLE }

/**
 * Minimal single-channel selection for this slice: one target, one IDC handshake.
 *
 * The selection id only ever increases. A handshake that finishes after disconnect or a
 * newer selection sees a stale id and its result is dropped instead of resurrecting state.
 */
class DeviceSelection(
    private val ports: ConnectionPorts,
) {
    data class Target(
        val ip: String,
        val name: String = "",
        val model: String = "",
        val uuid: String = "",
        val mac: String = "",
        val projectionPort: Int = 0,
    )

    data class State(
        val selectionId: Long = 0,
        val target: Target? = null,
        val phase: LanePhase = LanePhase.IDLE,
        val deviceName: String = "",
        val deviceModel: String = "",
        val deviceUuid: String = "",
    )

    private val lock = Any()
    private var selectionCounter = 0L
    private var transport: IdcTransport? = null
    private val handshakeThreads = mutableSetOf<Thread>()
    private var isClosed = false
    private var isClosing = false
    private var closeReport: CloseReport? = null

    var state: State = State()
        private set

    /**
     * Starts the IDC handshake off the calling thread. The returned CONNECTING state is
     * applied by the caller, who is already inside its control turn; the async outcome
     * is delivered through [control] when the handshake settles.
     */
    fun select(
        target: Target,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): State {
        val mySelection: Long
        val thread: Thread
        synchronized(lock) {
            check(!isClosed) { "DeviceSelection is closed" }
            selectionCounter++
            mySelection = selectionCounter
            closeTransportLocked()
            state = State(selectionId = mySelection, target = target, phase = LanePhase.CONNECTING)
            thread =
                Thread({ runHandshake(mySelection, target, control, onChange) }, "link-idc").apply { isDaemon = true }
            handshakeThreads += thread
        }
        thread.start()
        return synchronized(lock) { state }
    }

    /** Revokes the current selection; the IDLE result is for the caller to apply in its turn. */
    fun disconnect(): State =
        synchronized(lock) {
            selectionCounter++
            closeTransportLocked()
            state = State(selectionId = selectionCounter)
            state
        }

    /**
     * Seals the selection, revokes the session, then waits (bounded) for every started
     * handshake thread to actually stop. Concurrent callers share the one report.
     */
    fun close(): CloseReport {
        val threadsToJoin: List<Thread>
        synchronized(lock) {
            val settled = closeReport
            if (settled != null) return settled
            if (isClosing) {
                while (closeReport == null) (lock as java.lang.Object).wait()
                return closeReport as CloseReport
            }
            isClosing = true
            isClosed = true
            selectionCounter++
            closeTransportLocked()
            threadsToJoin = handshakeThreads.toList()
            state = State(selectionId = selectionCounter)
        }
        threadsToJoin.forEach { it.interrupt() }
        val deadlineNanos = System.nanoTime() + CLOSE_JOIN_MS * 1_000_000L
        for (thread in threadsToJoin) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs > 0) thread.join(remainingMs)
        }
        val unsettled = threadsToJoin.count { it.isAlive }
        val report =
            if (unsettled == 0) {
                CloseReport(closed = true)
            } else {
                CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = unsettled)
            }
        synchronized(lock) {
            closeReport = report
            (lock as java.lang.Object).notifyAll()
        }
        return report
    }

    private fun runHandshake(
        mySelection: Long,
        target: Target,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ) {
        try {
            val candidate = IdcTransport(target.ip, ports.idc)
            val isCurrentAtStart =
                synchronized(lock) {
                    if (!isClosed && selectionCounter == mySelection) {
                        transport = candidate
                        true
                    } else {
                        false
                    }
                }
            if (!isCurrentAtStart) {
                candidate.close()
                return
            }
            val info: IdcDeviceInfo? = candidate.connectAndLogin(HANDSHAKE_TIMEOUT_MS, IdcLoginType.NORMAL)
            // Validate and commit inside the same turn that publishes: checking generation
            // before entering the turn would let a disconnect or reselection that wins the
            // turn race in between still be overwritten by this stale CONNECTED result.
            control.turn {
                val settled =
                    synchronized(lock) {
                        val isStillCurrent = !isClosed && selectionCounter == mySelection
                        if (!isStillCurrent) {
                            candidate.close()
                            null
                        } else if (info != null) {
                            state =
                                State(
                                    selectionId = mySelection,
                                    target = target,
                                    phase = LanePhase.CONNECTED,
                                    deviceName = info.name,
                                    deviceModel = info.model,
                                    deviceUuid = info.uuid,
                                )
                            state
                        } else {
                            candidate.close()
                            if (transport === candidate) transport = null
                            state =
                                State(selectionId = mySelection, target = target, phase = LanePhase.UNAVAILABLE)
                            state
                        }
                        // On success the transport stays open as the session; later slices read from it.
                    }
                if (settled != null) onChange(settled)
            }
        } finally {
            synchronized(lock) { handshakeThreads -= Thread.currentThread() }
        }
    }

    private fun closeTransportLocked() {
        transport?.close()
        transport = null
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3000
        const val CLOSE_JOIN_MS = 5000L
    }
}
