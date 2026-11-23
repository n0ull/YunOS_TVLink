package app.tvlink.screenshot

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.ScreenShotReq
import app.tvlink.proto.idc.ScreenShotResp
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

sealed interface ScreenshotInput {
    data class Action(
        val action: ScreenshotAction,
    ) : ScreenshotInput

    data object ContextChanged : ScreenshotInput

    data object Closing : ScreenshotInput
}

private sealed interface Completion : ScreenshotInput

private data class Response(
    val observation: CommandObservation,
) : Completion

private data class Decoded(
    val operationId: Long,
    val index: Int,
    val image: RawImage?,
    val isValid: Boolean,
) : Completion

private class RawImage(
    bytes: ByteArray,
    release: () -> Unit,
) : AutoCloseable {
    private val isClosed = AtomicBoolean()
    private var onRelease: (() -> Unit)? = release

    @Volatile var bytes: ByteArray? = bytes
        private set

    @Volatile var isInWorker = false

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        bytes = null
        val release = onRelease
        onRelease = null
        release?.invoke()
    }
}

private data class SendDue(
    val operationId: Long,
    val index: Int,
) : Completion

private data class Written(
    val operationId: Long,
    val index: Int,
    val result: IdcConnection.WriteResult,
) : Completion

private data class Deadline(
    val operationId: Long,
) : Completion

private data class Saved(
    val operationId: Long,
    val result: ImageSaveResult,
) : Completion

private data class SaveDeadline(
    val operationId: Long,
) : Completion

class ScreenshotUpdate internal constructor(
    val view: ScreenshotView,
    internal val owner: Screenshot,
    internal val turn: Long,
    internal val work: List<() -> Unit>,
) {
    internal var isStarted = false
}

class Screenshot(
    private val control: ControlAccess,
    private val idc: IdcAccess,
    private val clock: MonotonicClock,
    private val imageAccess: ScreenshotImages,
    private val emit: (ScreenshotInput) -> Boolean,
    private val imageBudget: Int = 8 * 1024 * 1024,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private enum class FrameState { WAITING, DECODING, RECEIVED, NOT_WRITTEN, IMAGE_UNAVAILABLE }

    private class Frame(
        val requestId: Int,
        val index: Int,
    ) {
        var state = FrameState.WAITING
        var isStarted = false
    }

    private class Operation(
        val id: Long,
        val context: IdcContext,
        val writer: IdcWriter,
        val frames: List<Frame>,
        val startedAt: Long,
        var deadline: Long,
    ) {
        var previewIndex = -1
    }

    private class StoredImageRef(
        val id: Long,
    ) : ImageRef()

    private class ImageEntry(
        val ref: ImageRef,
        val bytes: ByteArray,
    ) {
        var isLatest = true
        var readers = 0
    }

    val initialView = ScreenshotView()
    private var view = initialView
    private var operation: Operation? = null
    private var idCounter = 0L
    private var requestSession: IdcSessionRef? = null
    private var nextRequestId = 1L
    private var awaitingCommit: ScreenshotUpdate? = null
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val jobsLock = Any()
    private val jobs = mutableMapOf<Job, Long>()
    private val retainedWriters = mutableSetOf<IdcWriter>()
    private val captureGroups = mutableSetOf<Long>()
    private val retiringGroups = mutableSetOf<Long>()
    private val saveReads = mutableMapOf<Long, ImageRead>()
    private val saveGroups = mutableSetOf<Long>()
    private val imageLock = Any()
    private val images = mutableMapOf<ImageRef, ImageEntry>()
    private val reads = mutableSetOf<RetainedRead>()
    private var residentBytes = 0
    private var rawBytes = 0
    private val rawImages = mutableSetOf<RawImage>()

    @Volatile private var isClosed = false
    private val subscription =
        idc.observeCommands(setOf(IdcConst.ID_CMD_SCREENSHOT_RESP)) {
            val input = Response(it)
            if (!emit(input)) discard(input)
        }

    fun handle(
        context: IdcContext,
        input: ScreenshotInput,
        time: Long,
    ): ScreenshotUpdate {
        val turn = control.requireTurn()
        check(awaitingCommit == null || input == ScreenshotInput.Closing) {
            "Screenshot.afterCommit must complete before the next handle"
        }
        if (isClosed && input != ScreenshotInput.Closing) {
            discard(input)
            return ScreenshotUpdate(view, this, turn, emptyList()).also { awaitingCommit = it }
        }
        val work = mutableListOf<() -> Unit>()
        if (input != ScreenshotInput.Closing) reconcileContext(context, work)
        when (input) {
            is ScreenshotInput.Action -> action(context, input.action, time, work)
            ScreenshotInput.ContextChanged -> Unit
            ScreenshotInput.Closing -> closing(work)
            is Completion -> complete(input, time, work)
        }
        return ScreenshotUpdate(view, this, turn, work.toList()).also { awaitingCommit = it }
    }

    private fun complete(
        input: Completion,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        try {
            when (input) {
                is Response -> {
                    receive(input.observation, work)
                }

                is Decoded -> {
                    decoded(input, work)
                }

                is SendDue -> {
                    send(input, time, work)
                }

                is Written -> {
                    written(input, work)
                }

                is Deadline -> {
                    deadline(input, time, work)
                }

                is Saved -> {
                    if ((view.save as? SaveProgress.Running)?.operationId == input.operationId) {
                        view = view.copy(save = SaveProgress.Finished(input.operationId, input.result))
                        work += { cancelJobs(input.operationId) }
                    }
                }

                is SaveDeadline -> {
                    if ((view.save as? SaveProgress.Running)?.operationId == input.operationId) {
                        view = view.copy(save = SaveProgress.Finished(input.operationId, ImageSaveResult.Unconfirmed))
                        work += { cancelJobs(input.operationId) }
                    }
                }
            }
        } finally {
            discard(input)
        }
    }

    private fun closing(work: MutableList<() -> Unit>) {
        isClosed = true
        finish(CaptureEndReason.CLOSED, work)
        view = view.copy(availability = CaptureAvailability.NO_CONNECTION)
        val save = view.save as? SaveProgress.Running
        if (save != null) view = view.copy(save = SaveProgress.Finished(save.operationId, ImageSaveResult.Unconfirmed))
    }

    private fun reconcileContext(
        context: IdcContext,
        work: MutableList<() -> Unit>,
    ) {
        val active = operation
        if (active != null && active.context.session != context.session) {
            val isSameTarget = active.context.target?.selectionId == context.target?.selectionId
            finish(if (isSameTarget) CaptureEndReason.CONNECTION_ENDED else CaptureEndReason.TARGET_CHANGED, work)
        }
        val version = context.rcsVersion
        val availability =
            when {
                context.session == null -> CaptureAvailability.NO_CONNECTION
                version == null -> CaptureAvailability.UNKNOWN
                version < IdcConst.SCREENSHOT_MIN_RCS_VERSION -> CaptureAvailability.UNSUPPORTED
                else -> CaptureAvailability.AVAILABLE
            }
        view = view.copy(availability = availability)
    }

    private fun action(
        context: IdcContext,
        action: ScreenshotAction,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        when (action) {
            is ScreenshotAction.Capture -> {
                start(context, action.expectedSelectionId, 1, time, work)
            }

            is ScreenshotAction.Burst -> {
                start(context, action.expectedSelectionId, 5, time, work)
            }

            is ScreenshotAction.Save -> {
                save(action.image, time, work)
            }

            is ScreenshotAction.Cancel -> {
                if (operation?.id == action.operationId) finish(CaptureEndReason.CANCELLED, work)
                val saving = view.save as? SaveProgress.Running
                if (saving?.operationId == action.operationId) {
                    view = view.copy(save = SaveProgress.Finished(action.operationId, ImageSaveResult.Unconfirmed))
                    work += { cancelJobs(action.operationId) }
                }
            }
        }
    }

    private fun deadline(
        input: Deadline,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation?.takeIf { it.id == input.operationId } ?: return
        if (time < current.deadline) {
            work += {
                launch(current.id) {
                    clock.waitUntil(current.deadline)
                    emit(input)
                }
            }
            return
        }
        finish(CaptureEndReason.DEADLINE_EXCEEDED, work)
        val session = checkNotNull(current.context.session)
        work += { idc.suspectUnresponsive(session) }
    }

    fun afterCommit(update: ScreenshotUpdate) {
        check(update.owner === this && update.turn == control.requireTurn()) {
            "Screenshot update belongs to another owner/turn"
        }
        if (update.isStarted) return
        check(awaitingCommit === update)
        update.isStarted = true
        awaitingCommit = null
        update.work.forEach { it() }
    }

    fun discard(input: ScreenshotInput) {
        when (input) {
            is Response -> input.observation.close()
            is Decoded -> input.image?.close()
            else -> Unit
        }
    }

    private fun start(
        context: IdcContext,
        expected: Long,
        count: Int,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        captureRejection(context, expected)?.let { return reject(it) }
        val target = checkNotNull(context.target)
        val session = checkNotNull(context.session)
        if (requestSession != session) {
            requestSession = session
            nextRequestId = 1
        }
        if (nextRequestId + count - 1 > Int.MAX_VALUE) return reject(CaptureRejection.REQUEST_IDS_EXHAUSTED)
        val id = nextId()
        val writer =
            when (val admission = idc.writer(session)) {
                is WriterAdmission.Created -> admission.writer
                WriterAdmission.Busy -> return reject(CaptureRejection.BUSY)
                WriterAdmission.Unavailable -> return reject(CaptureRejection.UNAVAILABLE)
            }
        synchronized(jobsLock) {
            retainedWriters.add(writer)
            captureGroups.add(id)
        }
        val frames = List(count) { index -> Frame((nextRequestId++).toInt(), index) }
        val current = Operation(id, context, writer, frames, time, time + if (count == 1) 10_000 else 20_000)
        operation = current
        view = view.copy(capture = CaptureProgress.Running(id, target, count, 0), lastRejection = null)
        work += {
            launch(id) {
                clock.waitUntil(current.deadline)
                emit(Deadline(id))
            }
        }
        work += { launch(id) { emit(SendDue(id, 0)) } }
    }

    private fun captureRejection(
        context: IdcContext,
        expected: Long,
    ): CaptureRejection? {
        if (isClosed) return CaptureRejection.CLOSED
        if (operation != null) return CaptureRejection.BUSY
        if (synchronized(jobsLock) { captureGroups.size >= 2 }) return CaptureRejection.RETIRING
        val target = context.target ?: return CaptureRejection.UNAVAILABLE
        if (context.session == null) return CaptureRejection.UNAVAILABLE
        if (target.selectionId != expected) return CaptureRejection.TARGET_CHANGED
        if (view.availability == CaptureAvailability.UNSUPPORTED) return CaptureRejection.UNSUPPORTED
        if (synchronized(imageLock) { residentBytes + rawBytes >= imageBudget }) {
            return CaptureRejection.IMAGE_BUDGET_EXCEEDED
        }
        return null
    }

    private fun send(
        input: SendDue,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation?.takeIf { it.id == input.operationId } ?: return
        if (time >= current.deadline) {
            finish(CaptureEndReason.DEADLINE_EXCEEDED, work)
            return
        }
        val frame = current.frames[input.index]
        if (frame.isStarted) return
        frame.isStarted = true
        work += {
            launch(current.id) {
                val result = current.writer.writeCommand(ScreenShotReq(cmdReqId = frame.requestId))
                emit(Written(current.id, frame.index, result))
            }
        }
    }

    private fun written(
        input: Written,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation?.takeIf { it.id == input.operationId } ?: return
        val frame = current.frames[input.index]
        if (input.result is IdcConnection.WriteResult.NotWritten && frame.state == FrameState.WAITING) {
            frame.state = FrameState.NOT_WRITTEN
        }
        if (current.frames.all(::isSettled)) {
            finish(CaptureEndReason.ALL_FRAMES_SETTLED, work)
            return
        }
        val next = frame.index + 1
        if (next < current.frames.size) {
            val due = current.startedAt + next * 300
            work += {
                launch(current.id) {
                    clock.waitUntil(due)
                    emit(SendDue(current.id, next))
                }
            }
        }
    }

    private fun receive(
        observation: CommandObservation,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation?.takeIf { it.context.session == observation.session } ?: return
        val packet = observation.packet as? ScreenShotResp ?: return
        val frame = current.frames.firstOrNull { it.requestId == packet.cmdReqId } ?: return
        if (!frame.isStarted || frame.state != FrameState.WAITING) return
        frame.state = FrameState.DECODING
        val raw = retainRaw(packet.imgData)
        if (raw == null) {
            decoded(Decoded(current.id, frame.index, null, false), work)
            return
        }
        work += {
            val transferred = AtomicBoolean()
            raw.isInWorker = true
            launch(current.id, { if (isClosed || !transferred.get()) raw.close() }) {
                val isValid =
                    try {
                        imageAccess.isDecodable(checkNotNull(raw.bytes))
                    } catch (_: Exception) {
                        false
                    }
                raw.isInWorker = false
                transferred.set(emit(Decoded(current.id, frame.index, raw, isValid)))
            }
        }
    }

    private fun decoded(
        input: Decoded,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation?.takeIf { it.id == input.operationId } ?: return
        val frame = current.frames[input.index]
        if (frame.state != FrameState.DECODING) return
        val isPreviewNewer = frame.index > current.previewIndex
        val bytes = input.image?.bytes
        input.image?.close()
        val isAccepted =
            input.isValid && bytes != null && (!isPreviewNewer || retain(bytes, checkNotNull(current.context.target)))
        frame.state = if (isAccepted) FrameState.RECEIVED else FrameState.IMAGE_UNAVAILABLE
        if (isAccepted && isPreviewNewer) current.previewIndex = frame.index
        val received = current.frames.count { it.state == FrameState.RECEIVED }
        view =
            view.copy(
                capture =
                    CaptureProgress.Running(
                        current.id,
                        checkNotNull(current.context.target),
                        current.frames.size,
                        received,
                    ),
            )
        if (current.frames.all(::isSettled)) finish(CaptureEndReason.ALL_FRAMES_SETTLED, work)
    }

    private fun isSettled(frame: Frame): Boolean =
        frame.state != FrameState.WAITING && frame.state != FrameState.DECODING

    private fun finish(
        reason: CaptureEndReason,
        work: MutableList<() -> Unit>,
    ) {
        val current = operation ?: return
        current.writer.revoke()
        synchronized(jobsLock) { retainedWriters.remove(current.writer) }
        val received = current.frames.count { it.state == FrameState.RECEIVED }
        val unavailable = current.frames.count { it.state == FrameState.IMAGE_UNAVAILABLE }
        val notWritten = current.frames.count { it.state == FrameState.NOT_WRITTEN || !it.isStarted }
        val summary =
            CaptureFrameSummary(
                received,
                notWritten,
                unavailable,
                current.frames.size - received - notWritten - unavailable,
            )
        view =
            view.copy(
                capture = CaptureProgress.Finished(current.id, checkNotNull(current.context.target), summary, reason),
            )
        operation = null
        work += { cancelJobs(current.id) }
    }

    private fun reject(reason: CaptureRejection) {
        view = view.copy(lastRejection = reason)
    }

    private fun nextId(): Long {
        check(idCounter != Long.MAX_VALUE) { "Screenshot identities exhausted" }
        return ++idCounter
    }

    private fun retain(
        bytes: ByteArray,
        source: SelectedTarget,
    ): Boolean =
        synchronized(imageLock) {
            val old = view.latest?.ref?.let(images::get)
            val reclaimable = if (old?.readers == 0) old.bytes.size else 0
            if (bytes.size > imageBudget - residentBytes - rawBytes + reclaimable) return@synchronized false
            if (old != null) {
                old.isLatest = false
                discardUnused(old)
            }
            val ref = StoredImageRef(nextId())
            images[ref] = ImageEntry(ref, bytes)
            residentBytes += bytes.size
            view = view.copy(latest = ScreenshotImage(ref, source))
            true
        }

    private fun retainRaw(bytes: ByteArray): RawImage? =
        synchronized(imageLock) {
            if (bytes.isEmpty() || bytes.size > imageBudget - residentBytes - rawBytes) return@synchronized null
            val size = bytes.size
            lateinit var image: RawImage
            image =
                RawImage(bytes.copyOf()) {
                    synchronized(imageLock) {
                        rawImages.remove(image)
                        rawBytes -= size
                    }
                }
            rawImages.add(image)
            rawBytes += bytes.size
            image
        }

    fun acquireImage(image: ImageRef): ImageReadAdmission =
        synchronized(imageLock) {
            if (isClosed) return@synchronized ImageReadAdmission.Closed
            val entry = images[image] ?: return@synchronized ImageReadAdmission.Expired
            if (reads.size >= 2) return@synchronized ImageReadAdmission.Busy
            entry.readers++
            lateinit var read: RetainedRead
            read =
                RetainedRead(entry.bytes) {
                    synchronized(imageLock) {
                        reads.remove(read)
                        entry.readers--
                        discardUnused(entry)
                    }
                }
            reads.add(read)
            ImageReadAdmission.Acquired(read)
        }

    private class RetainedRead(
        bytes: ByteArray,
        release: () -> Unit,
    ) : ImageRead {
        private val lock = Any()
        private var content: ByteArray? = bytes
        private var onRelease: (() -> Unit)? = release
        private val streams = mutableSetOf<InputStream>()
        override val size: Int = bytes.size

        override fun openStream(): InputStream =
            synchronized(lock) {
                val bytes = content ?: throw IOException("Image read isClosed")
                if (streams.size >= 1) throw IOException("Image read already has an open stream")
                val stream =
                    object : InputStream() {
                        private var input: ByteArrayInputStream? = ByteArrayInputStream(bytes)

                        override fun read(): Int =
                            synchronized(lock) {
                                (input ?: throw IOException("Image stream isClosed")).read()
                            }

                        override fun read(
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int =
                            synchronized(lock) {
                                (input ?: throw IOException("Image stream isClosed")).read(buffer, offset, length)
                            }

                        override fun close() =
                            synchronized(lock) {
                                input = null
                                streams.remove(this)
                                Unit
                            }
                    }
                streams.add(stream)
                stream
            }

        override fun close() {
            val release =
                synchronized(lock) {
                    if (content == null) return
                    content = null
                    streams.toList().forEach { it.close() }
                    onRelease.also { onRelease = null }
                }
            release?.invoke()
        }
    }

    private fun discardUnused(entry: ImageEntry) {
        if (!entry.isLatest && entry.readers == 0 && images.remove(entry.ref) != null) residentBytes -= entry.bytes.size
    }

    private fun save(
        image: ImageRef,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        if (isClosed) return reject(CaptureRejection.CLOSED)
        val hasRetainedSave = synchronized(jobsLock) { saveReads.isNotEmpty() || saveGroups.size >= 2 }
        if (view.save is SaveProgress.Running || hasRetainedSave) return reject(CaptureRejection.SAVE_BUSY)
        val admission = acquireImage(image)
        if (admission !is ImageReadAdmission.Acquired) return reject(CaptureRejection.IMAGE_EXPIRED_OR_BUSY)
        val id = nextId()
        synchronized(jobsLock) {
            saveReads[id] = admission.read
            saveGroups.add(id)
        }
        view = view.copy(save = SaveProgress.Running(id, image))
        work += {
            val release = {
                admission.read.close()
                synchronized(jobsLock) { saveReads.remove(id) }
                Unit
            }
            launch(id, release) {
                val result =
                    try {
                        imageAccess.save(admission.read)
                    } catch (e: Exception) {
                        ImageSaveResult.Failed(e.javaClass.simpleName)
                    }
                emit(Saved(id, result))
            }
        }
        work += {
            launch(id) {
                clock.waitUntil(time + 5_000)
                emit(SaveDeadline(id))
            }
        }
    }

    private fun launch(
        operationId: Long,
        onStopped: () -> Unit = {},
        work: suspend () -> Unit,
    ) {
        if (isClosed) {
            onStopped()
            return
        }
        lateinit var job: Job
        val released = AtomicBoolean()
        val stopped = {
            if (released.compareAndSet(false, true)) {
                onStopped()
                synchronized(jobsLock) {
                    jobs.remove(job)
                    releaseGroup(operationId)
                }
            }
        }
        job =
            scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    work()
                } finally {
                    stopped()
                }
            }
        synchronized(jobsLock) { jobs[job] = operationId }
        job.invokeOnCompletion { stopped() }
        job.start()
    }

    suspend fun awaitStopped() {
        scope.coroutineContext[Job]?.join()
        while (remainingResources() != 0) delay(10)
    }

    private fun remainingResources(): Int =
        synchronized(jobsLock) { jobs.size } +
            synchronized(imageLock) { rawImages.size + images.size + reads.size }

    fun revokeResources() {
        synchronized(jobsLock) {
            isClosed = true
            retainedWriters.forEach { it.revoke() }
        }
    }

    private fun cancelJobs(operationId: Long) {
        val cancel =
            synchronized(jobsLock) {
                retiringGroups.add(operationId)
                releaseGroup(operationId)
                jobs.filterValues { it == operationId }.keys.toList()
            }
        cancel.forEach { it.cancel() }
    }

    private fun releaseGroup(id: Long) {
        if (id in retiringGroups && id !in jobs.values) {
            captureGroups.remove(id)
            saveGroups.remove(id)
            retiringGroups.remove(id)
        }
    }

    suspend fun close(deadline: Long): CloseReport {
        revokeResources()
        subscription.close()
        synchronized(imageLock) {
            rawImages.filter { !it.isInWorker }.toList().forEach { it.close() }
            reads.toList().forEach { it.close() }
            images.values.toList().forEach {
                it.isLatest = false
                discardUnused(it)
            }
        }
        scope.cancel()
        @Suppress("InjectDispatcher") // The deadline observer must stay independent of a blocked image worker.
        val watchdog = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stopped = watchdog.launch { awaitStopped() }
        val expired = watchdog.launch { clock.waitUntil(deadline) }
        try {
            select<Unit> {
                stopped.onJoin { }
                expired.onJoin { }
            }
        } finally {
            watchdog.cancel()
        }
        val remaining = remainingResources()
        return if (remaining == 0) CloseReport.Closed else CloseReport.Failed("Screenshot", remaining)
    }
}
