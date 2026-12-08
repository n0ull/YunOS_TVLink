package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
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
 * Owns screenshot capture for one selection: the login-version gate, session-scoped
 * request ids, burst scheduling, the 8 MiB image budget, preview pinning, and saving.
 *
 * A frame is registered in flight before its request is written, so a reply that arrives
 * ahead of the write settlement still counts; a failed write cleans the frame up instead.
 * At most two capture groups may be unfinished at once. Received images are retained by
 * image id (oldest non-pinned, unread entries are evicted over budget), the preview frame
 * stays pinned while a preview read lease is held, and saving always writes the exact
 * image id the caller pinned — never the background latest frame. Replies are copied out
 * of the inbound event inside the turn, so the inbound frame quota is returned as soon as
 * delivery processing ends and no payload is retained through the frame.
 */
@Suppress("LongParameterList") // The service wires the same turn, clock and write port as its siblings.
internal class ScreenshotService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    observeInbound: (IdcInboundObserver) -> AutoCloseable,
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

    private class StoredImage(
        val id: Long,
        val selectionId: Long,
        val jpeg: ByteArray,
    ) {
        var previewReaders: Int = 0
        var saveReaders: Int = 0

        fun totalReaders(): Int = previewReaders + saveReaders
    }

    private val subscription = observeInbound { event -> onInbound(event) }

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

    private val jobsLock = Any()
    private val jobs = mutableSetOf<Job>()
    private val previewLeases = mutableSetOf<ScreenshotImageLease>()

    /** Service-wide outstanding readers (preview leases plus the save reader); at most two. */
    private val outstandingReaders = AtomicInteger(0)

    private var saveJob: Job? = null
    private var saveDeadlineJob: Job? = null
    private var saveTimedOut = false

    private var isClosed = false
    private var closeDeadlineMillis = 0L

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
        lateinit var lease: ScreenshotImageLease
        lease =
            ScreenshotImageLease(imageId, entry.jpeg.copyOf()) { releasePreview(lease) }
        synchronized(jobsLock) { previewLeases += lease }
        return lease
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
        val drained = images.values.filter { it.totalReaders() == 0 }
        drained.forEach { removeImageLocked(it) }
        publish()
    }

    /** Null while unsettled work may still finish before the deadline; the count once due. */
    fun closeResult(): CloseReport? {
        if (!isClosed) return CloseReport(closed = true)
        val unsettled = unsettledCount()
        if (unsettled == 0) return CloseReport(closed = true)
        return if (clock.nowMillis() >= closeDeadlineMillis) {
            CloseReport(closed = false, failedOwner = OWNER, unsettled = unsettled)
        } else {
            null
        }
    }

    private fun unsettledCount(): Int = synchronized(jobsLock) { jobs.size + previewLeases.size }

    private fun availability(): CaptureAvailability =
        when {
            !isConnected || trackedIdcSessionId == 0L -> CaptureAvailability.NO_CONNECTION
            rcsVersion == null -> CaptureAvailability.UNKNOWN
            checkNotNull(rcsVersion) < IdcConst.SCREENSHOT_MIN_RCS_VERSION -> CaptureAvailability.UNSUPPORTED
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
                control.turn {
                    if (!group.isFinished) frame.isStarted = true
                }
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

    /** Writes one registered frame; false means the group loop must stop (all settled or gone). */
    private suspend fun sendFrame(
        group: Group,
        frame: Frame,
    ): Boolean {
        val body = IdcCodec.encodeScreenshotRequestBody(frame.wireId)
        val admission =
            writeFrame(group.selectionId, group.idcSessionId, IdcConst.ID_CMD_SCREENSHOT_REQ, body)
        val handle =
            when (admission) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    control.turn {
                        frame.state = FrameState.NOT_WRITTEN
                        group.frames
                            .drop(frame.index + 1)
                            .forEach { if (it.state == FrameState.WAITING) it.state = FrameState.NOT_WRITTEN }
                        maybeFinishLocked(group)
                    }
                    return false
                }
            }
        if (group.isFinished) {
            // The group was cancelled or timed out while admission was being granted;
            // this write must never reach the wire.
            handle.revoke()
            handle.release()
            return false
        }
        group.currentHandle = handle
        var outcome: IdcTransport.WriteResult? = null
        try {
            val remaining = group.timeoutMillis - elapsedSince(group)
            outcome =
                if (remaining <= 0) null else withTimeoutOrNull(remaining) { handle.result.await() }
            if (outcome == null) handle.revoke()
        } catch (error: CancellationException) {
            handle.revoke()
            throw error
        } finally {
            handle.release()
            if (group.currentHandle === handle) group.currentHandle = null
        }
        val settledOutcome = outcome
        control.turn {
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
        return !group.isFinished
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
        val jpeg = response.jpeg
        if (jpeg.isEmpty() || jpeg.size > imageBudgetBytes - residentBytes - rawBytes + evictableBytesLocked()) {
            frame.state = FrameState.IMAGE_UNAVAILABLE
            maybeFinishLocked(group)
            publish()
            return
        }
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
            if (reservation.isReleased.compareAndSet(false, true)) {
                rawBytes -= jpeg.size
            }
            if (!group.isFinished && frame.state == FrameState.DECODING) {
                if (valid && retainImageLocked(group, jpeg)) {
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
        jpeg: ByteArray,
    ): Boolean {
        evictForLocked(jpeg.size)
        if (jpeg.size > imageBudgetBytes - residentBytes - rawBytes) return false
        val id = ++nextImageId
        images[id] = StoredImage(id, group.selectionId, jpeg)
        residentBytes += jpeg.size
        latestId = id
        val isPreviewPinned =
            synchronized(jobsLock) { previewLeases.any { it.imageId == displayedId } }
        if (!isPreviewPinned) displayedId = id
        return true
    }

    /** Bytes of retained frames that may be evicted: not displayed, not latest, not being read. */
    private fun evictableBytesLocked(): Int =
        images.values
            .filter { entry -> entry.id != displayedId && entry.id != latestId && entry.totalReaders() == 0 }
            .sumOf { it.jpeg.size }

    private fun evictForLocked(incomingBytes: Int) {
        // Other frames still decoding already hold rawBytes of the same budget, so they
        // count here too; otherwise eviction stops short and retention wrongly rejects.
        while (residentBytes + rawBytes + incomingBytes > imageBudgetBytes) {
            val victim =
                images.values.firstOrNull { entry ->
                    entry.id != displayedId && entry.id != latestId && entry.totalReaders() == 0
                } ?: return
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
            if (entry.totalReaders() == 0 && isClosed) removeImageLocked(entry)
        }
        if (wasCancelled) throw CancellationException()
    }

    private fun saveResultText(result: ScreenshotSaveResult): String =
        when (result) {
            ScreenshotSaveResult.Saved -> SAVED_TEXT
            ScreenshotSaveResult.PermissionDenied -> PERMISSION_TEXT
            is ScreenshotSaveResult.Failed -> "截图保存失败：${result.reason}"
        }

    private fun releasePreview(lease: ScreenshotImageLease) {
        outstandingReaders.decrementAndGet()
        synchronized(jobsLock) { previewLeases -= lease }
        control.turn {
            val entry = images[lease.imageId]
            if (entry != null) {
                entry.previewReaders = (entry.previewReaders - 1).coerceAtLeast(0)
                if (entry.id == displayedId) {
                    val stillPinned =
                        synchronized(jobsLock) { previewLeases.any { it.imageId == displayedId } }
                    if (!stillPinned) {
                        latestId?.takeIf { images.containsKey(it) }?.let { displayedId = it }
                    }
                }
                if (isClosed && entry.totalReaders() == 0) removeImageLocked(entry)
            }
            publish()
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
