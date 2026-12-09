package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lowest IDC login version (first login int) whose TV offers screenshot capture.
 * Application policy, not wire protocol: Protocol only decodes the version.
 */
internal const val SCREENSHOT_MIN_RCS_VERSION = 2_100_200_800

/**
 * Owns screenshot capture for one selection: the login-version gate, session-scoped
 * request ids, burst scheduling, the 8 MiB image budget, preview pinning, and saving.
 *
 * A frame is registered in flight before its request is written, so a reply that arrives
 * ahead of the write settlement still counts; a failed write cleans the frame up instead.
 * Admission and handle registration happen in the same control turn, so a cancel can
 * never slip between enqueueing a frame and seeing its handle. At most two capture
 * groups may be unfinished at once. Received images are retained by image id (oldest
 * non-pinned, unread entries are evicted over budget); budget room for an incoming
 * frame is freed before its raw bytes are reserved, so resident plus raw bytes never
 * exceed the budget even transiently. The 8 MiB budget covers only resident and raw
 * bytes; lease `copyOf()` copies are capped independently by the two-reader bound.
 * Latest/displayed follow arrival order, never decode-settlement order, so a slowly
 * decoding early frame cannot rewind the preview past a later one. Received images
 * survive selection changes and disconnects for offline saving; only in-flight groups
 * of the old session are cancelled. The preview frame stays pinned while a preview
 * read lease is held, and saving always writes the exact image id the caller pinned —
 * never the background latest frame. Replies are copied out of the inbound event
 * inside the turn, so the inbound frame quota is returned as soon as delivery
 * processing ends and no payload is retained through the frame.
 */
@Suppress(
    "LongParameterList",
    "LargeClass",
) // The service wires the same turn, clock and write port as its siblings.
internal class ScreenshotService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeFrame: (
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ) -> IdcFrameAdmission,
    private val screenshotImages: ScreenshotImages,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
    private val imageBudgetBytes: Int = IMAGE_BUDGET_BYTES,
) {
    private enum class FrameState { WAITING, DECODING, RECEIVED, NOT_WRITTEN, IMAGE_UNAVAILABLE, UNCONFIRMED }

    private class Frame(
        val wireId: Int,
        val index: Int,
    ) {
        @Volatile
        var isStarted: Boolean = false

        var state: FrameState = FrameState.WAITING

        /** Arrival order assigned in the inbound turn; zero until a valid reply lands. */
        var arrivalSeq: Long = 0L
    }

    private class Group(
        val id: Long,
        val selectionId: Long,
        val idcSessionId: Long,
        val frames: List<Frame>,
        val timeoutMillis: Long,
        val startedAtMillis: Long,
    ) {
        @Volatile
        var isFinished: Boolean = false

        var endReason: String? = null

        @Volatile
        var currentHandle: IdcFrameWriterHandle? = null

        var job: Job? = null
        var deadlineJob: Job? = null

        /** Decode jobs still running for this group; guarded by the service job lock. */
        val decodeJobs: MutableSet<Job> = mutableSetOf()

        fun receivedCount(): Int = frames.count { it.state == FrameState.RECEIVED }

        fun isSettled(): Boolean = frames.all { it.state != FrameState.WAITING && it.state != FrameState.DECODING }
    }

    /** Exactly-once marker for returning one frame's raw bytes to the image budget. */
    private class RawReservation {
        val isReleased = AtomicBoolean(false)
    }

    /** Pin implementation: exactly-once release via [AtomicBoolean], settled by the service. */
    private class ScreenshotPinImpl(
        override val imageId: Long,
        private val onRelease: (ScreenshotPinLease) -> Unit,
    ) : ScreenshotPinLease {
        private val isClosed = AtomicBoolean(false)

        override fun close() {
            if (isClosed.compareAndSet(false, true)) {
                onRelease(this)
            }
        }
    }

    private class ScreenshotLeaseImpl(
        override val imageId: Long,
        override val jpeg: ByteArray,
        private val onRelease: (ScreenshotImageLease) -> Unit,
    ) : ScreenshotImageLease {
        private val isClosed = AtomicBoolean(false)

        override fun close() {
            if (isClosed.compareAndSet(false, true)) {
                onRelease(this)
            }
        }
    }

    private class StoredImage(
        val id: Long,
        val selectionId: Long,
        val jpeg: ByteArray,
        val arrivalSeq: Long,
    ) {
        var previewReaders: Int = 0
        var saveReaders: Int = 0

        /** Lightweight presentation/save pins; unlike readers they hold no byte copy. */
        var pins: Int = 0

        fun totalReaders(): Int = previewReaders + saveReaders

        fun isEvictable(
            displayedId: Long?,
            latestId: Long?,
        ): Boolean = id != displayedId && id != latestId && totalReaders() == 0 && pins == 0
    }

    private val subscription =
        observeInboundFiltered(IdcInboundFilter(packetId = IdcConst.ID_CMD_SCREENSHOT_RESP)) { event ->
            onInbound(event)
        }

    var view: ScreenshotView = ScreenshotView()
        private set

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var rcsVersion: Int? = null

    private val groups = mutableListOf<Group>()

    /** Finished groups whose decode workers have not actually stopped; guarded by the job lock. */
    private val retiringGroups = mutableSetOf<Group>()
    private var foregroundGroup: Group? = null
    private var nextGroupId = 0L
    private var nextWireId = 1L

    private val images = linkedMapOf<Long, StoredImage>()
    private var residentBytes = 0
    private var rawBytes = 0
    private var latestId: Long? = null
    private var displayedId: Long? = null
    private var nextImageId = 0L
    private var nextArrivalSeq = 0L
    private var latestArrivalSeq = 0L

    private val jobsLock = Any()
    private val jobs = mutableSetOf<Job>()
    private val previewLeases = mutableSetOf<ScreenshotImageLease>()

    /** Outstanding lightweight pins; guarded by [jobsLock]. */
    private val activePins = mutableSetOf<ScreenshotPinLease>()

    /** Service-wide outstanding readers (preview leases plus the save reader); at most two. */
    private val outstandingReaders = AtomicInteger(0)

    private var saveJob: Job? = null
    private var saveDeadlineJob: Job? = null
    private var saveTimedOut = false

    @Volatile
    private var isClosed = false

    @Volatile
    private var closeDeadlineMillis = 0L

    /** Deadline-frozen close verdict, guarded by [jobsLock]; written at most once. */
    private var frozenCloseReport: CloseReport? = null

    fun capture(
        burst: Boolean,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId) {
            notify(TARGET_CHANGED_TEXT)
            return
        }
        if (!isConnected || trackedIdcSessionId == 0L) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        when (availability()) {
            CaptureAvailability.UNSUPPORTED -> {
                notify(UNSUPPORTED_TEXT)
                return
            }

            CaptureAvailability.UNKNOWN -> {
                notify(UNKNOWN_TEXT)
            }

            CaptureAvailability.NO_CONNECTION -> {
                notify(UNAVAILABLE_TEXT)
                return
            }

            CaptureAvailability.AVAILABLE -> {
                Unit
            }
        }
        val unfinishedGroups = synchronized(jobsLock) { groups.size + retiringGroups.size }
        if (unfinishedGroups >= MAX_GROUPS) {
            notify(BUSY_TEXT)
            return
        }
        val planned = if (burst) BURST_FRAMES else 1
        if (nextWireId + planned - 1 > Int.MAX_VALUE) {
            notify(REQUEST_IDS_EXHAUSTED_TEXT)
            return
        }
        if (residentBytes + rawBytes - evictableBytesLocked() >= imageBudgetBytes) {
            notify(BUDGET_TEXT)
            return
        }
        val frames = List(planned) { index -> Frame((nextWireId++).toInt(), index) }
        val group =
            Group(
                id = ++nextGroupId,
                selectionId = trackedSelectionId,
                idcSessionId = trackedIdcSessionId,
                frames = frames,
                timeoutMillis = if (burst) BURST_TIMEOUT_MS else SINGLE_TIMEOUT_MS,
                startedAtMillis = clock.nowMillis(),
            )
        groups += group
        foregroundGroup = group
        publish()
        group.deadlineJob = launchTracked { runDeadline(group) }
        group.job = launchTracked { runGroup(group) }
    }

    fun cancelCapture() {
        requireTurn()
        if (isClosed) return
        groups.toList().forEach { finishGroupLocked(it, CANCELLED_TEXT) }
    }

    fun save(imageId: Long) {
        requireTurn()
        if (isClosed) return
        val entry =
            images[imageId] ?: run {
                notify(EXPIRED_TEXT)
                return
            }
        if (saveJob?.isActive == true) {
            notify(SAVE_BUSY_TEXT)
            return
        }
        if (outstandingReaders.get() >= MAX_READERS) {
            notify(READER_BUSY_TEXT)
            return
        }
        entry.saveReaders++
        outstandingReaders.incrementAndGet()
        saveTimedOut = false
        val bytes = entry.jpeg.copyOf()
        val saveReleased = AtomicBoolean(false)
        val job = launchTracked { runSave(entry, bytes, saveReleased) }
        saveJob = job
        job.invokeOnCompletion {
            // If the save body never ran (cancelled before dispatch), return its reader
            // slot from a fresh coroutine instead of nesting a turn in the cancel stack.
            if (!saveReleased.get()) {
                scope.launch {
                    control.turn {
                        if (saveReleased.compareAndSet(false, true)) {
                            outstandingReaders.decrementAndGet()
                            entry.saveReaders = (entry.saveReaders - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
        }
        saveDeadlineJob =
            launchTracked {
                clock.sleep(SAVE_TIMEOUT_MS)
                control.turn {
                    if (saveJob?.isActive == true && !saveTimedOut) {
                        saveTimedOut = true
                        notify(UNCONFIRMED_SAVE_TEXT)
                    }
                }
            }
    }

    fun acquire(imageId: Long): ScreenshotImageLease? {
        requireTurn()
        if (isClosed) return null
        val entry = images[imageId] ?: return null
        if (outstandingReaders.get() >= MAX_READERS) return null
        entry.previewReaders++
        outstandingReaders.incrementAndGet()
        val lease = ScreenshotLeaseImpl(imageId, entry.jpeg.copyOf()) { released -> releasePreview(released) }
        synchronized(jobsLock) { previewLeases += lease }
        return lease
    }

    /**
     * Pins one retained image against eviction without a byte copy or a read slot, so
     * the presented frame (and a legacy-permission save wait) can be retained while the
     * next candidate decodes. Null when the image is gone or the service is closing.
     */
    fun pin(imageId: Long): ScreenshotPinLease? {
        requireTurn()
        if (isClosed) return null
        val entry = images[imageId] ?: return null
        entry.pins++
        val pin = ScreenshotPinImpl(imageId) { released -> releasePin(released) }
        synchronized(jobsLock) { activePins += pin }
        return pin
    }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
        version: Int?,
    ) {
        requireTurn()
        if (isClosed) return
        val isSelectionChanged = selectionId != trackedSelectionId
        val isSessionChanged = idcSessionId != trackedIdcSessionId
        val wasConnected = isConnected
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        rcsVersion = version
        if (isSessionChanged) nextWireId = 1L
        if (isSelectionChanged || isSessionChanged || (wasConnected && !connected)) {
            val reason =
                when {
                    isSelectionChanged -> TARGET_CHANGED_END_TEXT
                    wasConnected && !connected -> CONNECTION_ENDED_TEXT
                    else -> CONNECTION_ENDED_TEXT
                }
            groups.toList().forEach { finishGroupLocked(it, reason) }
        }
        publish()
    }

    fun beginClose(deadlineMillis: Long) {
        requireTurn()
        if (isClosed) return
        isClosed = true
        closeDeadlineMillis = deadlineMillis
        subscription.close()
        groups.toList().forEach { finishGroupLocked(it, CLOSED_TEXT) }
        saveDeadlineJob?.cancel()
        saveJob?.cancel()
        val drained = images.values.filter { it.totalReaders() == 0 && it.pins == 0 }
        drained.forEach { removeImageLocked(it) }
        publish()
        synchronized(jobsLock) {
            if (frozenCloseReport == null && jobs.isEmpty() && previewLeases.isEmpty() && activePins.isEmpty()) {
                frozenCloseReport = CloseReport(closed = true)
            }
        }
    }

    /**
     * Null while unsettled work may still finish before the deadline; the verdict once
     * due. The first verdict reached (settled, or the deadline expiring with work
     * outstanding) is frozen: a late release after the deadline never rewrites it.
     */
    fun closeResult(): CloseReport? {
        if (!isClosed) return CloseReport(closed = true)
        expireCloseLocked()
        return synchronized(jobsLock) {
            frozenCloseReport?.let { return@synchronized it }
            if (jobs.isEmpty() && previewLeases.isEmpty() && activePins.isEmpty()) {
                CloseReport(closed = true).also { frozenCloseReport = it }
            } else {
                null
            }
        }
    }

    /**
     * Freezes the failure verdict when the common close deadline has passed with work
     * still outstanding. Settlement turns call this before dropping their own count,
     * so a release landing after the deadline is still reported as unsettled at it.
     */
    private fun expireCloseLocked() {
        if (!isClosed || clock.nowMillis() < closeDeadlineMillis) return
        synchronized(jobsLock) {
            if (frozenCloseReport != null) return
            val unsettled = jobs.size + previewLeases.size + activePins.size
            if (unsettled > 0) {
                frozenCloseReport = CloseReport(closed = false, failedOwner = OWNER, unsettled = unsettled)
            }
        }
    }

    private fun availability(): CaptureAvailability =
        when {
            !isConnected || trackedIdcSessionId == 0L -> CaptureAvailability.NO_CONNECTION
            rcsVersion == null -> CaptureAvailability.UNKNOWN
            checkNotNull(rcsVersion) < SCREENSHOT_MIN_RCS_VERSION -> CaptureAvailability.UNSUPPORTED
            else -> CaptureAvailability.AVAILABLE
        }

    private fun publish() {
        requireTurn()
        val foreground = foregroundGroup
        view =
            ScreenshotView(
                availability = availability(),
                latestId = latestId,
                displayedId = displayedId,
                planned = foreground?.frames?.size ?: 0,
                received = foreground?.receivedCount() ?: 0,
                running = foreground != null && !foreground.isFinished,
                activeGroups = synchronized(jobsLock) { groups.size + retiringGroups.size },
                endReason = foreground?.endReason,
            )
        onStateChanged()
    }

    private suspend fun runDeadline(group: Group) {
        clock.sleep(group.timeoutMillis)
        control.turn {
            if (!group.isFinished) finishGroupLocked(group, TIMEOUT_TEXT)
        }
    }

    private suspend fun runGroup(group: Group) {
        try {
            for (frame in group.frames) {
                if (group.isFinished || isClosed) return
                if (!sendFrame(group, frame)) return
                if (!group.isFinished && frame.index < group.frames.lastIndex) {
                    clock.sleep(BURST_GAP_MS)
                }
            }
        } catch (error: CancellationException) {
            group.currentHandle?.revoke()
            throw error
        }
    }

    /**
     * Writes one frame; false means the group loop must stop (all settled or gone).
     * Registration is atomic with admission: the finished/closed check, the enqueue and
     * installing the handle into [Group.currentHandle] all happen in one control turn,
     * so a cancel either runs first (nothing is enqueued) or afterwards (it revokes the
     * installed handle). No window lets a frame reach the wire after its group finished.
     */
    private suspend fun sendFrame(
        group: Group,
        frame: Frame,
    ): Boolean {
        val body = IdcCodec.encodeScreenshotRequestBody(frame.wireId)
        var handle: IdcFrameWriterHandle? = null
        control.turn { handle = admitFrameLocked(group, frame, body) }
        val admittedHandle = handle ?: return false
        var outcome: IdcTransport.WriteResult? = null
        try {
            val remaining = group.timeoutMillis - elapsedSince(group)
            outcome =
                if (remaining <= 0) null else withTimeoutOrNull(remaining) { admittedHandle.result.await() }
            if (outcome == null) admittedHandle.revoke()
        } catch (error: CancellationException) {
            admittedHandle.revoke()
            throw error
        } finally {
            admittedHandle.release()
            if (group.currentHandle === admittedHandle) group.currentHandle = null
        }
        val settledOutcome = outcome
        control.turn { settleFrameWriteLocked(group, frame, settledOutcome) }
        return !group.isFinished
    }

    private fun admitFrameLocked(
        group: Group,
        frame: Frame,
        body: ByteArray,
    ): IdcFrameWriterHandle? {
        if (group.isFinished || isClosed) return null
        frame.isStarted = true
        val admission = writeFrame(group.selectionId, group.idcSessionId, IdcConst.ID_CMD_SCREENSHOT_REQ, body)
        return when (admission) {
            is IdcFrameAdmission.Accepted -> {
                if (group.isFinished || isClosed) {
                    // Cancellation re-entered during admission on this same turn:
                    // revoke here, in the turn, and never register the handle.
                    admission.handle.revoke()
                    admission.handle.release()
                    null
                } else {
                    group.currentHandle = admission.handle
                    admission.handle
                }
            }

            IdcFrameAdmission.Unavailable -> {
                frame.state = FrameState.NOT_WRITTEN
                group.frames
                    .drop(frame.index + 1)
                    .forEach { if (it.state == FrameState.WAITING) it.state = FrameState.NOT_WRITTEN }
                maybeFinishLocked(group)
                null
            }
        }
    }

    private fun settleFrameWriteLocked(
        group: Group,
        frame: Frame,
        settledOutcome: IdcTransport.WriteResult?,
    ) {
        if (frame.state == FrameState.WAITING) {
            frame.state =
                when (settledOutcome) {
                    is IdcTransport.WriteResult.Written -> FrameState.WAITING
                    is IdcTransport.WriteResult.NotWritten -> FrameState.NOT_WRITTEN
                    else -> FrameState.UNCONFIRMED
                }
        }
        maybeFinishLocked(group)
    }

    private fun elapsedSince(group: Group): Long = clock.nowMillis() - group.startedAtMillis

    private fun onInbound(event: IdcInboundEvent) {
        requireTurn()
        if (isClosed) return
        val command = event as? IdcInboundEvent.Command ?: return
        if (command.packetId != IdcConst.ID_CMD_SCREENSHOT_RESP) return
        if (command.selectionId != trackedSelectionId || command.idcSessionId != trackedIdcSessionId) return
        val response =
            try {
                IdcCodec.decodeScreenshotResponseBody(command.body)
            } catch (_: Exception) {
                return
            }
        // Several groups may be in flight on this session at once; the reply belongs to
        // whichever group carries its wire id, not necessarily the first group.
        val match =
            groups
                .filter { it.selectionId == command.selectionId && it.idcSessionId == command.idcSessionId }
                .firstNotNullOfOrNull { candidate ->
                    candidate.frames.firstOrNull { it.wireId == response.cmdReqId }?.let { candidate to it }
                } ?: return
        val (group, frame) = match
        if (!frame.isStarted || frame.state != FrameState.WAITING) return
        frame.state = FrameState.DECODING
        frame.arrivalSeq = ++nextArrivalSeq
        val jpeg = response.jpeg
        if (jpeg.isEmpty() || jpeg.size > imageBudgetBytes - residentBytes - rawBytes + evictableBytesLocked()) {
            frame.state = FrameState.IMAGE_UNAVAILABLE
            maybeFinishLocked(group)
            publish()
            return
        }
        // Free budget before reserving: evicting evictable old frames in this same turn
        // keeps residentBytes + rawBytes <= imageBudgetBytes true at every instant,
        // with no transient overshoot while this frame is still decoding.
        evictForLocked(jpeg.size)
        rawBytes += jpeg.size
        launchDecode(group, frame, jpeg, RawReservation())
    }

    private fun launchDecode(
        group: Group,
        frame: Frame,
        jpeg: ByteArray,
        reservation: RawReservation,
    ) {
        val decodeJob = launchTracked { settleDecoded(group, frame, jpeg, reservation) }
        synchronized(jobsLock) { group.decodeJobs += decodeJob }
        decodeJob.invokeOnCompletion {
            synchronized(jobsLock) {
                group.decodeJobs -= decodeJob
                if (group.isFinished && group.decodeJobs.isEmpty()) retiringGroups -= group
            }
            // A decode cancelled before its body ever ran never reaches settleDecoded;
            // return its raw bytes from a fresh coroutine, exactly once, instead of
            // nesting a turn inside the cancelling stack.
            if (reservation.isReleased.compareAndSet(false, true)) {
                scope.launch {
                    control.turn {
                        rawBytes -= jpeg.size
                        publish()
                    }
                }
            }
        }
    }

    private suspend fun settleDecoded(
        group: Group,
        frame: Frame,
        jpeg: ByteArray,
        reservation: RawReservation,
    ) {
        val valid =
            runCatching { screenshotImages.isDecodable(jpeg) }.getOrDefault(false)
        val wasCancelled = !currentCoroutineContext().isActive
        control.turn {
            expireCloseLocked()
            if (reservation.isReleased.compareAndSet(false, true)) {
                rawBytes -= jpeg.size
            }
            if (!group.isFinished && frame.state == FrameState.DECODING) {
                if (valid && retainImageLocked(group, frame, jpeg)) {
                    frame.state = FrameState.RECEIVED
                } else {
                    frame.state = FrameState.IMAGE_UNAVAILABLE
                }
                maybeFinishLocked(group)
            }
            publish()
        }
        if (wasCancelled) throw CancellationException()
    }

    private fun retainImageLocked(
        group: Group,
        frame: Frame,
        jpeg: ByteArray,
    ): Boolean {
        evictForLocked(jpeg.size)
        if (jpeg.size > imageBudgetBytes - residentBytes - rawBytes) return false
        val id = ++nextImageId
        images[id] = StoredImage(id, group.selectionId, jpeg, frame.arrivalSeq)
        residentBytes += jpeg.size
        // Latest follows arrival order, not settlement order: a frame that arrived
        // earlier but decoded later must not rewind latest/displayed past a frame
        // that arrived after it. It is still retained and saveable by its own id.
        if (frame.arrivalSeq > latestArrivalSeq) {
            latestArrivalSeq = frame.arrivalSeq
            latestId = id
            val displayedEntry = displayedId?.let { images[it] }
            val isDisplayedHeld = displayedEntry?.let { isHeldAgainstEvictionLocked(it) } ?: false
            if (!isDisplayedHeld) displayedId = id
        }
        return true
    }

    /** Bytes of retained frames that may be evicted: not displayed, not latest, not being read. */
    private fun evictableBytesLocked(): Int =
        images.values
            .filter { entry -> entry.isEvictable(displayedId, latestId) }
            .sumOf { it.jpeg.size }

    private fun evictForLocked(incomingBytes: Int) {
        // Other frames still decoding already hold rawBytes of the same budget, so they
        // count here too; otherwise eviction stops short and retention wrongly rejects.
        while (residentBytes + rawBytes + incomingBytes > imageBudgetBytes) {
            val victim =
                images.values.firstOrNull { entry -> entry.isEvictable(displayedId, latestId) } ?: return
            removeImageLocked(victim)
        }
    }

    private fun removeImageLocked(entry: StoredImage) {
        if (images.remove(entry.id) != null) residentBytes -= entry.jpeg.size
    }

    private suspend fun runSave(
        entry: StoredImage,
        bytes: ByteArray,
        saveReleased: AtomicBoolean,
    ) {
        val result =
            runCatching { screenshotImages.save(bytes) }
                .getOrElse { error -> ScreenshotSaveResult.Failed(error.javaClass.simpleName) }
        val wasCancelled = !currentCoroutineContext().isActive
        val settledResult = result
        control.turn {
            expireCloseLocked()
            if (saveReleased.compareAndSet(false, true)) {
                outstandingReaders.decrementAndGet()
                entry.saveReaders = (entry.saveReaders - 1).coerceAtLeast(0)
            }
            saveJob = null
            saveDeadlineJob?.cancel()
            saveDeadlineJob = null
            if (!wasCancelled && !saveTimedOut && !isClosed) {
                notify(saveResultText(settledResult))
            }
            saveTimedOut = false
            if (entry.totalReaders() == 0 && entry.pins == 0 && isClosed) removeImageLocked(entry)
        }
        if (wasCancelled) throw CancellationException()
    }

    private fun saveResultText(result: ScreenshotSaveResult): String =
        when (result) {
            ScreenshotSaveResult.Saved -> SAVED_TEXT
            ScreenshotSaveResult.PermissionDenied -> PERMISSION_TEXT
            is ScreenshotSaveResult.Failed -> "截图保存失败：${result.reason}"
        }

    /**
     * Whether [entry] is held against eviction by a preview lease or a presentation pin.
     * Both release paths and retention use this one predicate, so releasing a decode
     * lease can never advance [displayedId] past a frame a pin still presents.
     */
    private fun isHeldAgainstEvictionLocked(entry: StoredImage): Boolean =
        entry.pins > 0 ||
            synchronized(jobsLock) { previewLeases.any { it.imageId == entry.id } }

    /** Advances [displayedId] to the latest retained frame once [entry] no longer holds it. */
    private fun advanceDisplayedLocked(entry: StoredImage) {
        if (entry.id == displayedId && !isHeldAgainstEvictionLocked(entry)) {
            latestId?.takeIf { images.containsKey(it) }?.let { displayedId = it }
        }
    }

    /**
     * Lease release entry: [ScreenshotLeaseImpl.close] may run on any thread, including
     * inside a control turn, so settlement is always delivered through a fresh coroutine
     * turn instead of nesting one. Inside that single turn the reader count, the lease
     * registry, the entry pin count, the displayed advance and close cleanup all move
     * together — no observable half-released state.
     */
    private fun releasePreview(lease: ScreenshotImageLease) {
        scope.launch {
            control.turn {
                expireCloseLocked()
                val wasTracked =
                    synchronized(jobsLock) { previewLeases.remove(lease) }
                if (wasTracked) {
                    outstandingReaders.decrementAndGet()
                    val entry = images[lease.imageId]
                    if (entry != null) {
                        entry.previewReaders = (entry.previewReaders - 1).coerceAtLeast(0)
                        advanceDisplayedLocked(entry)
                        if (isClosed && entry.totalReaders() == 0 && entry.pins == 0) removeImageLocked(entry)
                    }
                }
                publish()
            }
        }
    }

    /** Pin release entry: like preview leases, settlement runs in a fresh turn, never nested. */
    private fun releasePin(pin: ScreenshotPinLease) {
        scope.launch {
            control.turn {
                expireCloseLocked()
                val wasTracked =
                    synchronized(jobsLock) { activePins.remove(pin) }
                if (wasTracked) {
                    val entry = images[pin.imageId]
                    if (entry != null) {
                        entry.pins = (entry.pins - 1).coerceAtLeast(0)
                        advanceDisplayedLocked(entry)
                        if (isClosed && entry.totalReaders() == 0 && entry.pins == 0) removeImageLocked(entry)
                    }
                }
                publish()
            }
        }
    }

    private fun maybeFinishLocked(group: Group) {
        if (!group.isFinished && group.isSettled()) {
            finishGroupLocked(group, SETTLED_TEXT)
        }
    }

    private fun finishGroupLocked(
        group: Group,
        reason: String,
    ) {
        requireTurn()
        if (group.isFinished) return
        group.isFinished = true
        group.endReason = reason
        group.frames.forEach { frame ->
            if (frame.state == FrameState.WAITING || frame.state == FrameState.DECODING) {
                frame.state =
                    if (!frame.isStarted) FrameState.NOT_WRITTEN else FrameState.UNCONFIRMED
            }
        }
        group.currentHandle?.revoke()
        group.currentHandle = null
        groups -= group
        // Copying the decode jobs and registering the retiring group must be one atomic
        // step under the job lock: a decode finishing in between would remove nothing and
        // leave this group registered forever.
        val decodeJobs =
            synchronized(jobsLock) {
                val jobs = group.decodeJobs.toList()
                if (jobs.isNotEmpty()) retiringGroups += group
                jobs
            }
        decodeJobs.forEach { it.cancel() }
        if (foregroundGroup === group) {
            // The finished group stays foreground so the snapshot keeps its summary.
        } else if (groups.isEmpty()) {
            foregroundGroup = group
        }
        group.deadlineJob?.cancel()
        group.job?.cancel()
        publish()
    }

    private fun launchTracked(block: suspend () -> Unit): Job {
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    synchronized(jobsLock) { jobs -= job }
                }
            }
        synchronized(jobsLock) { jobs += job }
        job.invokeOnCompletion {
            synchronized(jobsLock) { jobs -= job }
        }
        job.start()
        return job
    }

    private companion object {
        const val OWNER = "Screenshot"
        const val MAX_GROUPS = 2
        const val MAX_READERS = 2
        const val BURST_FRAMES = 5
        const val BURST_GAP_MS = 300L
        const val SINGLE_TIMEOUT_MS = 10_000L
        const val BURST_TIMEOUT_MS = 20_000L
        const val SAVE_TIMEOUT_MS = 5_000L
        const val IMAGE_BUDGET_BYTES = 8 * 1024 * 1024

        const val UNKNOWN_TEXT = "能力未知，可尝试"
        const val UNSUPPORTED_TEXT = "电视版本不支持截屏"
        const val UNAVAILABLE_TEXT = "电视控制通道不可用"
        const val BUSY_TEXT = "截取正忙，请稍后重试"
        const val BUDGET_TEXT = "图片资源暂不可用，请稍后重试"
        const val TARGET_CHANGED_TEXT = "设备已切换，请重新截取"
        const val REQUEST_IDS_EXHAUSTED_TEXT = "本次连接的截图请求已用尽，请重新选择设备"
        const val EXPIRED_TEXT = "截图已失效，无法保存"
        const val SAVE_BUSY_TEXT = "上一保存仍在结束"
        const val READER_BUSY_TEXT = "图片正在使用，请稍后重试"
        const val SAVED_TEXT = "截图已保存"
        const val PERMISSION_TEXT = "未获得写外部存储权限，截图未保存"
        const val UNCONFIRMED_SAVE_TEXT = "截图保存结果未确认"

        const val SETTLED_TEXT = "已结束"
        const val TIMEOUT_TEXT = "等待超时"
        const val CANCELLED_TEXT = "已取消"
        const val CLOSED_TEXT = "截取已停止"
        const val CONNECTION_ENDED_TEXT = "电视连接已断开"
        const val TARGET_CHANGED_END_TEXT = "已切换电视"
    }
}
