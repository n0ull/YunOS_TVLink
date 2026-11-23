package app.tvlink.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class CastPicker(
    private val permitsPick: (Request) -> Boolean,
    private val receive: (Request, PreparedCastMedia?, Boolean) -> Unit,
    private val preparationScope: CoroutineScope? = null,
) {
    enum class Kind(
        val wireName: String,
    ) {
        IMAGE("image"),
        VIDEO("video"),
        AUDIO("audio"),
    }

    data class Request(
        val id: Long,
        val selectionId: Long,
        val visitId: Long,
        val kind: Kind,
    )

    data class State(
        val launchRequest: Request? = null,
        val isBusy: Boolean = false,
    )

    private enum class Phase { QUEUED, LAUNCHED, PREPARING, SETTLING }

    private data class Slot(
        val request: Request,
        val phase: Phase = Phase.QUEUED,
        val isCancelled: Boolean = false,
    ) {
        val hasPreparation get() = phase == Phase.PREPARING || phase == Phase.SETTLING
    }

    private val gate = Any()
    private var sequence = 0L
    private var isClosed = false

    @Volatile
    var hasCacheReleaseFailure = false
        private set

    private var slot: Slot? = null
    private val stateValue = MutableStateFlow(State())
    val state: StateFlow<State> = stateValue
    val launchRequest: Request? get() = stateValue.value.launchRequest
    val isBusy: Boolean get() = stateValue.value.isBusy

    private fun setSlotLocked(next: Slot?) {
        slot = next
        stateValue.value =
            State(
                launchRequest = next?.takeIf { it.phase == Phase.QUEUED }?.request,
                isBusy = next != null,
            )
    }

    fun queue(
        selectionId: Long,
        visitId: Long,
        kind: Kind,
    ) = synchronized(gate) {
        val request = Request(++sequence, selectionId, visitId, kind)
        val isAvailable = !isClosed && !hasCacheReleaseFailure && slot == null
        if (!isAvailable || !permitsPick(request)) return false
        setSlotLocked(Slot(request))
        true
    }

    fun claim(request: Request) =
        synchronized(gate) {
            val current = slot ?: return false
            if (current.request != request || current.phase != Phase.QUEUED) return false
            if (!permitsPick(request)) {
                setSlotLocked(null)
                return false
            }
            setSlotLocked(current.copy(phase = Phase.LAUNCHED))
            true
        }

    // The platform result has no request ID. Only the launched slot can consume it.
    fun beginResult(): Request? =
        synchronized(gate) {
            val current = slot ?: return null
            if (current.phase != Phase.LAUNCHED) return null
            if (current.isCancelled || !permitsPick(current.request)) {
                setSlotLocked(null)
                return null
            }
            setSlotLocked(current.copy(phase = Phase.PREPARING))
            current.request
        }

    fun launchPreparation(
        request: Request,
        block: suspend () -> Unit,
    ) {
        val targetScope = preparationScope ?: error("CastPicker has no preparation scope")
        val job = targetScope.launch { block() }
        job.invokeOnCompletion { complete(request, null) }
    }

    fun canPrepare(request: Request) =
        synchronized(gate) {
            val current = slot ?: return false
            current.request == request &&
                current.phase == Phase.PREPARING &&
                !current.isCancelled &&
                permitsPick(request)
        }

    fun complete(
        request: Request,
        media: PreparedCastMedia?,
        isFailure: Boolean = false,
    ) {
        val isDeliverable =
            synchronized(gate) {
                val current = slot
                if (current?.request != request || current.phase != Phase.PREPARING) return@synchronized null
                setSlotLocked(current.copy(phase = Phase.SETTLING))
                !current.isCancelled && permitsPick(request)
            }
        if (isDeliverable == null) {
            media?.close()
            return
        }
        // Release can block on Android's cache file. Keep its slot without holding the admission lock.
        try {
            if (isDeliverable) receive(request, media, isFailure) else media?.close()
        } finally {
            synchronized(gate) { setSlotLocked(null) }
        }
    }

    fun cancel(onlyStale: Boolean = false) {
        synchronized(gate) {
            val current = slot ?: return
            if (onlyStale && permitsPick(current.request)) return
            setSlotLocked(if (current.phase == Phase.QUEUED) null else current.copy(isCancelled = true))
        }
    }

    fun close() {
        synchronized(gate) {
            isClosed = true
            setSlotLocked(slot?.takeIf { it.hasPreparation }?.copy(isCancelled = true))
        }
    }

    fun recordCacheReleaseFailure() {
        hasCacheReleaseFailure = true
    }

    suspend fun awaitPreparation() {
        while (synchronized(gate) { slot?.hasPreparation == true }) delay(10)
    }
}
