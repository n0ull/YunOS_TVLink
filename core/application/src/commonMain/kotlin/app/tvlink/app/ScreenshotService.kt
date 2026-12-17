package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Lowest IDC login version whose TV supports screenshot capture. */
internal const val SCREENSHOT_MIN_RCS_VERSION = 2_100_200_800

/**
 * Owns S11 screenshot capture: version gate, single/5-frame burst (max 2 concurrent groups),
 * bounded 8 MiB in-memory JPEG cache keeping the displayed & latest frames pinned, and save.
 */
@Suppress("LongParameterList")
internal class ScreenshotService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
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
    private enum class FrameState { WAITING, DECODING, RECEIVED, FAILED }

    private class Frame(
        val wireId: Int,
    ) {
        var state = FrameState.WAITING
        var arrivalSeq = 0L
    }

    private class Group(
        val selectionId: Long,
        val idcSessionId: Long,
        val frames: List<Frame>,
        val timeoutMillis: Long,
    ) {
        var isFinished = false
        var endReason: String? = null
        var currentHandle: IdcFrameWriterHandle? = null
        var job: Job? = null
        var deadlineJob: Job? = null
        val decodeJobs = mutableListOf<Job>()

        fun receivedCount(): Int = frames.count { it.state == FrameState.RECEIVED }

        fun isSettled(): Boolean = frames.all { it.state != FrameState.WAITING && it.state != FrameState.DECODING }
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
    private var isClosed = false

    private val groups = mutableListOf<Group>()
    private var foregroundGroup: Group? = null
    private var nextWireId = 1

    private val images = linkedMapOf<Long, ByteArray>()
    private var residentBytes = 0
    private var latestId: Long? = null
    private var displayedId: Long? = null
    private var nextImageId = 0L
    private var nextArrivalSeq = 0L
    private var latestArrivalSeq = 0L

    private var saveJob: Job? = null
    private var savedId: Long? = null
    private var saveError: String? = null
    private var saveDeadlineJob: Job? = null
    private var saveTimedOut = false

    fun capture(
        burst: Boolean,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId) {
            notify(TARGET_CHANGED_TEXT)
            return
        }
        when (availability()) {
            CaptureAvailability.UNSUPPORTED -> {
                notify(UNSUPPORTED_TEXT)
                return
            }

            CaptureAvailability.NO_CONNECTION -> {
                notify(UNAVAILABLE_TEXT)
                return
            }

            CaptureAvailability.UNKNOWN -> {
                notify(UNKNOWN_TEXT)
            }

            CaptureAvailability.AVAILABLE -> {
                Unit
            }
        }
        if (groups.size >= MAX_GROUPS) {
            notify(BUSY_TEXT)
            return
        }
        val planned = if (burst) BURST_FRAMES else 1
        val frames = List(planned) { Frame(nextWireId++) }
        val group =
            Group(trackedSelectionId, trackedIdcSessionId, frames, if (burst) BURST_TIMEOUT_MS else SINGLE_TIMEOUT_MS)
        groups += group
        saveError = null
        foregroundGroup = group
        group.deadlineJob =
            scope.launch {
                clock.sleep(group.timeoutMillis)
                control.turn { if (!group.isFinished) finishGroup(group, TIMEOUT_TEXT) }
            }
        group.job = scope.launch { runGroup(group) }
        publish()
    }

    fun cancelCapture() {
        control.requireTurn()
        if (isClosed || groups.isEmpty()) return
        groups.toList().forEach { finishGroup(it, CANCELLED_TEXT) }
        publish()
    }

    fun screenshotBytes(imageId: Long): ByteArray? {
        control.requireTurn()
        return if (isClosed) null else images[imageId]
    }

    fun displayScreenshot(imageId: Long) {
        control.requireTurn()
        if (isClosed || imageId !in images) return
        if (displayedId != imageId) {
            displayedId = imageId
            publish()
        }
    }

    fun save(imageId: Long) {
        control.requireTurn()
        if (isClosed) return
        if (saveJob?.isActive == true) {
            notify(SAVE_BUSY_TEXT)
            return
        }
        val jpeg = images[imageId]
        if (jpeg == null) {
            reportSaveError(EXPIRED_TEXT)
            return
        }
        saveError = null
        saveTimedOut = false
        saveDeadlineJob?.cancel()
        saveDeadlineJob =
            scope.launch {
                clock.sleep(SAVE_TIMEOUT_MS)
                control.turn {
                    if (saveJob?.isActive == true && !saveTimedOut && !isClosed) {
                        saveTimedOut = true
                        reportSaveError(UNCONFIRMED_SAVE_TEXT)
                    }
                }
            }
        saveJob =
            scope.launch {
                val result =
                    try {
                        screenshotImages.save(jpeg)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ScreenshotSaveResult.Failed("Error")
                    }
                control.turn {
                    saveDeadlineJob?.cancel()
                    saveDeadlineJob = null
                    saveJob = null
                    if (isClosed) return@turn
                    if (saveTimedOut) publish() else reportSave(imageId, result)
                }
            }
        publish()
    }

    private fun reportSave(
        imageId: Long,
        result: ScreenshotSaveResult,
    ) {
        when (result) {
            ScreenshotSaveResult.Saved -> {
                savedId = imageId
                publish()
            }

            ScreenshotSaveResult.PermissionDenied -> {
                reportSaveError(PERMISSION_TEXT)
            }

            is ScreenshotSaveResult.Failed -> {
                reportSaveError(UNCONFIRMED_SAVE_TEXT)
            }
        }
    }

    private fun reportSaveError(message: String) {
        saveError = message
        notify(message)
        publish()
    }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
        rcsVersion: Int?,
    ) {
        control.requireTurn()
        if (isClosed) return
        val selectionChanged = selectionId != trackedSelectionId
        val lostSession = selectionChanged || idcSessionId != trackedIdcSessionId || (isConnected && !connected)
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        this.rcsVersion = if (connected) rcsVersion else null
        if (lostSession) {
            val reason = if (selectionChanged) TARGET_CHANGED_END_TEXT else CONNECTION_ENDED_TEXT
            groups.toList().forEach { finishGroup(it, reason) }
        }
        publish()
    }

    fun close() {
        control.requireTurn()
        if (isClosed) return
        isClosed = true
        subscription.close()
        groups.toList().forEach { finishGroup(it, CLOSED_TEXT) }
        saveDeadlineJob?.cancel()
        saveDeadlineJob = null
        saveJob?.cancel()
        saveJob = null
        images.clear()
        residentBytes = 0
        latestId = null
        displayedId = null
        savedId = null
        saveError = null
        publish()
    }

    // ------------------------------------------------------------------ capture & decode

    private suspend fun runGroup(group: Group) {
        for ((index, frame) in group.frames.withIndex()) {
            if (!currentCoroutineContext().isActive || group.isFinished || isClosed) return
            if (index > 0) clock.sleep(BURST_GAP_MS)
            if (group.isFinished || isClosed) return
            sendFrame(group, frame)
        }
    }

    private suspend fun sendFrame(
        group: Group,
        frame: Frame,
    ) {
        val handle = admitFrame(group, frame) ?: return
        val outcome =
            try {
                withTimeoutOrNull(group.timeoutMillis) { handle.result.await() } ?: run {
                    handle.revoke()
                    handle.result.await()
                }
            } catch (cancelled: CancellationException) {
                handle.revoke()
                throw cancelled
            } finally {
                handle.release()
            }
        control.turn {
            if (group.currentHandle === handle) group.currentHandle = null
            if (!group.isFinished && frame.state == FrameState.WAITING &&
                outcome !is IdcWriteResult.Written
            ) {
                failFrame(group, frame)
            }
        }
    }

    private fun admitFrame(
        group: Group,
        frame: Frame,
    ): IdcFrameWriterHandle? =
        control.turn {
            if (group.isFinished || isClosed) return@turn null
            val body = IdcCodec.encodeScreenshotRequestBody(frame.wireId)
            when (
                val admission =
                    writeFrame(
                        group.selectionId,
                        group.idcSessionId,
                        IdcConst.ID_CMD_SCREENSHOT_REQ,
                        body,
                    )
            ) {
                is IdcFrameAdmission.Accepted -> {
                    group.currentHandle = admission.handle
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    failFrame(group, frame)
                    null
                }
            }
        }

    private fun failFrame(
        group: Group,
        frame: Frame,
    ) {
        frame.state = FrameState.FAILED
        if (group.isSettled()) finishGroup(group, SETTLED_TEXT) else publish()
    }

    private fun onInbound(event: IdcInboundEvent) {
        control.requireTurn()
        if (isClosed) return
        val command = event as? IdcInboundEvent.Command ?: return
        if (command.packetId != IdcConst.ID_CMD_SCREENSHOT_RESP) return
        val response = runCatching { IdcCodec.decodeScreenshotResponseBody(command.body) }.getOrNull() ?: return
        val (group, frame) = findWaitingFrame(command, response.cmdReqId) ?: return
        val jpeg = response.jpeg
        if (jpeg.isEmpty() || jpeg.size > imageBudgetBytes) {
            if (jpeg.size > imageBudgetBytes) notify(BUDGET_TEXT)
            failFrame(group, frame)
            return
        }
        frame.state = FrameState.DECODING
        frame.arrivalSeq = ++nextArrivalSeq
        group.decodeJobs += scope.launch { decodeAndRetain(group, frame, jpeg) }
    }

    private fun findWaitingFrame(
        command: IdcInboundEvent.Command,
        cmdReqId: Int,
    ): Pair<Group, Frame>? =
        groups
            .asSequence()
            .filter {
                it.selectionId == command.selectionId && it.idcSessionId == command.idcSessionId && !it.isFinished
            }.mapNotNull { g ->
                g.frames.firstOrNull { it.wireId == cmdReqId && it.state == FrameState.WAITING }?.let { g to it }
            }.firstOrNull()

    private fun decodeAndRetain(
        group: Group,
        frame: Frame,
        jpeg: ByteArray,
    ) {
        val decodable = runCatching { screenshotImages.isDecodable(jpeg) }.getOrDefault(false)
        control.turn {
            if (isClosed || group.isFinished || frame.state != FrameState.DECODING) return@turn
            if (!decodable || !retainImage(jpeg, frame.arrivalSeq)) {
                if (decodable) notify(BUDGET_TEXT)
                failFrame(group, frame)
            } else {
                frame.state = FrameState.RECEIVED
                if (group.isSettled()) finishGroup(group, SETTLED_TEXT) else publish()
            }
        }
    }

    private fun retainImage(
        jpeg: ByteArray,
        arrivalSeq: Long,
    ): Boolean {
        val needed = residentBytes + jpeg.size - imageBudgetBytes
        if (needed > 0) evict(needed)
        if (residentBytes + jpeg.size > imageBudgetBytes) return false
        val id = ++nextImageId
        images[id] = jpeg
        residentBytes += jpeg.size
        if (arrivalSeq >= latestArrivalSeq) {
            latestArrivalSeq = arrivalSeq
            latestId = id
            if (displayedId == null) displayedId = id
        }
        return true
    }

    private fun evict(bytesNeeded: Int) {
        var freed = 0
        val iter = images.entries.iterator()
        while (iter.hasNext() && freed < bytesNeeded) {
            val (id, bytes) = iter.next()
            if (id == displayedId || id == latestId) continue
            iter.remove()
            residentBytes -= bytes.size
            freed += bytes.size
        }
    }

    private fun finishGroup(
        group: Group,
        reason: String,
    ) {
        if (group.isFinished) return
        group.isFinished = true
        group.endReason = reason
        groups.remove(group)
        group.currentHandle?.revoke()
        group.deadlineJob?.cancel()
        group.job?.cancel()
        group.decodeJobs.forEach { it.cancel() }
        group.decodeJobs.clear()
        publish()
    }

    private fun availability(): CaptureAvailability =
        when {
            !isConnected || trackedIdcSessionId == 0L -> CaptureAvailability.NO_CONNECTION
            rcsVersion == null -> CaptureAvailability.UNKNOWN
            checkNotNull(rcsVersion) < SCREENSHOT_MIN_RCS_VERSION -> CaptureAvailability.UNSUPPORTED
            else -> CaptureAvailability.AVAILABLE
        }

    private fun publish() {
        val shown = foregroundGroup
        view =
            ScreenshotView(
                availability = availability(),
                latestId = latestId,
                displayedId = displayedId,
                savedId = savedId,
                saving = saveJob?.isActive == true,
                saveError = saveError,
                planned = shown?.frames?.size ?: 0,
                received = shown?.receivedCount() ?: 0,
                running = groups.isNotEmpty(),
                activeGroups = groups.size,
                endReason = shown?.endReason,
            )
        onStateChanged()
    }

    private companion object {
        const val MAX_GROUPS = 2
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
        const val EXPIRED_TEXT = "截图已失效，无法保存"
        const val SAVE_BUSY_TEXT = "上一保存仍在结束"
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
