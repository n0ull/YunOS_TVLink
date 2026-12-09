package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.ConnectionPorts
import app.tvlink.link.ControlAccess
import app.tvlink.link.EffectiveRoute
import app.tvlink.link.MonotonicClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns S10 casting for the current selection: the cast control channel, media preparation
 * through [CastCache], the embedded HTTP media server, playback polling with optimistic
 * seek, and the two-copy media registry with reader-lease deletion.
 *
 * The control channel is rebuilt at most once per media session ([canHeal]): a control
 * operation that finds it dead (or watches it die) rebuilds a single time and retries; a
 * second death surfaces "投屏控制结果未确认" instead of rebuilding forever. Replacing media
 * disconnects the old control channel before building the new one — two live control
 * sessions scramble the TV's session ownership. Stop is independent of the ordinary
 * control gate: it retires every medium and bumps the generation inside the turn, then
 * disconnects (while a setmedia is in flight) or sends `/stop`.
 *
 * Media copies are reader-leased: retiring seals new readers, the last reader's close
 * deletes the copy. A failed delete is reported once per session and retried by the next
 * startup clear; it never disables picking again in this session.
 */
@Suppress("LongParameterList", "LargeClass") // Cast owns channel, registry and serving as one.
internal class CastFeature(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    private val picker: MediaPicker,
    private val cache: CastCache,
    private val ports: ConnectionPorts,
    private val writeTimeoutMillis: () -> Long,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class PreparedEntry(
        val id: String,
        val coverId: String?,
        val stored: StoredMedia,
        val coverStored: StoredMedia?,
        val title: String,
        val mime: String,
        val coverMime: String?,
    ) {
        val readers = AtomicInteger(0)

        @Volatile
        var isSealed: Boolean = false

        /** Set only after the copies' `cache.delete` actually succeeded. */
        @Volatile
        var isFinalized: Boolean = false

        /** True while one delete job for this entry is in flight (guarded by mediaLock). */
        var isDeleteScheduled: Boolean = false

        /** The in-flight delete job, so a cancel-before-start can reset exactly itself. */
        var deleteJob: Job? = null

        /** Set when deletion failed: the entry stays tracked for close, stops counting capacity. */
        @Volatile
        var hasDeleteFailed: Boolean = false
    }

    private class Preparation(
        val kind: MediaKind,
        val selectionId: Long,
        val generation: Int,
    ) {
        @Volatile
        var isCancelled: Boolean = false

        @Volatile
        var job: Job? = null
    }

    private inner class LeaseReader(
        private val entry: PreparedEntry,
        private val delegate: CastCacheReader,
    ) : CastCacheReader {
        private val closed = AtomicBoolean(false)

        override val size: Long get() = delegate.size

        override fun readAt(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = delegate.readAt(position, buffer, offset, length)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { delegate.close() }
                onEntryReaderReleased(entry)
            }
        }
    }

    private val mediaServer = MediaHttpServer()
    private val mediaLock = Any()
    private val controlMutex = Mutex()

    /** Serializes all control-channel builds: at most one trial dial/install at a time. */
    private val connectMutex = Mutex()
    private val jobsLock = Any()
    private val jobs = mutableSetOf<Job>()
    private val cacheReady = CompletableDeferred<Unit>()
    private val deleteFailureNotified = AtomicBoolean(false)

    var view: CastView = CastView()
        private set

    @Volatile
    private var isClosed = false

    @Volatile
    private var closeDeadlineMillis = 0L

    private var frozenCloseReport: CloseReport? = null

    private var trackedSelectionId = 0L

    /** Currently delivered IDC route; null while IDC is down. Gates *new* preparations. */
    @Volatile
    private var liveRoute: EffectiveRoute? = null

    /**
     * Last delivered route for this selection. An IDC session drop inside the same
     * selection does not tear the cast session down (its TCP channel and media server are
     * independent of IDC): control operations heal against this route, and a reconnected
     * IDC session with the same endpoints resumes delivery without a rebuild.
     */
    @Volatile
    private var lastRoute: EffectiveRoute? = null

    @Volatile
    private var liveGeneration = 0

    @Volatile
    private var controller: CastController? = null

    @Volatile
    private var boundRoute: EffectiveRoute? = null

    /**
     * Controllers detached in a turn, disconnected on a worker before the next dial.
     * A set (not a single slot) so overlapping retirements never overwrite each other;
     * guarded by [pendingRetiredLock].
     */
    private val pendingRetiredLock = Any()
    private val pendingRetiredControllers = mutableSetOf<CastController>()

    private var buildJob: Job? = null
    private var pollJob: Job? = null

    /** Channel [pollJob] is polling; a heal to a new channel must not wait for the old job. */
    private var pollChannel: CastController? = null
    private var seekDeadlineJob: Job? = null

    @Volatile
    private var canHeal = true

    /** Test fixture: runs after a trial dial succeeds and before it is installed or reused. */
    internal var beforeChannelInstall: () -> Unit = {}

    /** Test fixture: runs in [ensureMediaServer] after a successful bind, before the generation re-check. */
    internal var afterMediaServerStart: () -> Unit = {}

    /** Test fixture: runs in [acquireActivationChannel] before the replacement disconnect turn. */
    internal var beforeReplacementDisconnect: () -> Unit = {}

    // Media slots and the retired pending-release list; guarded by mediaLock.
    private var configured: PreparedEntry? = null
    private var activating: PreparedEntry? = null
    private var uncertain: PreparedEntry? = null
    private val retired = mutableListOf<PreparedEntry>()

    // Playback view state; mutated only inside the control turn.
    private var serverInfo: CastServerInfo? = null
    private var title: String? = null
    private var playState: String? = null
    private var viewPositionMs = 0L
    private var lastActualPositionMs = 0L
    private var durationMs = 0L
    private var volume = 0
    private var rate = 1
    private var pendingSeekTarget: Long? = null

    private var preparation: Preparation? = null
    private var preparingBytes: Long? = null
    private var preparingTotalBytes: Long? = null

    private var isStarted = false

    fun onStart() {
        requireTurn()
        if (isStarted || isClosed) return
        isStarted = true
        launchTracked {
            val cleared = runCatching { cache.clearOnStartup() }.getOrDefault(false)
            cacheReady.complete(Unit)
            if (!cleared) {
                control.turn {
                    if (!isClosed) notify(CACHE_CLEAR_FAILED_TEXT)
                }
            }
        }
    }

    fun onSelectionState(
        selectionId: Long,
        route: EffectiveRoute?,
    ) {
        requireTurn()
        if (isClosed) return
        val isSelectionChanged = selectionId != trackedSelectionId
        val isEndpointChanged =
            route != null && lastRoute != null && !sameEndpoint(route, checkNotNull(lastRoute))
        trackedSelectionId = selectionId
        if (!isSelectionChanged && !isEndpointChanged) {
            // Same selection, same endpoints: IDC flapping (null -> route -> null) only
            // gates new preparations; the cast session itself survives untouched.
            liveRoute = route
            if (route != null) {
                lastRoute = route
                if (boundRoute != null && sameEndpoint(checkNotNull(boundRoute), route)) {
                    boundRoute = route
                }
                if (controller == null && buildJob?.isActive != true) {
                    val generation = liveGeneration
                    buildJob = launchTracked { buildChannel(route, generation) }
                }
            }
            publishLocked()
            return
        }

        liveRoute = route
        lastRoute = route
        liveGeneration++
        cancelLockedJobs()
        cancelInFlightPreparationLocked()
        preparation = null
        preparingBytes = null
        preparingTotalBytes = null
        // Detach in the turn and hand the socket close to a worker: the turn only
        // advances generations and ownership, it never blocks on socket work.
        val retiredController = controller
        controller = null
        if (retiredController != null) retireControllerAsync(retiredController)
        mediaServer.stop()
        boundRoute = null
        retireAllLocked()
        serverInfo = null
        title = null
        playState = null
        pendingSeekTarget = null
        viewPositionMs = 0L
        lastActualPositionMs = 0L
        durationMs = 0L
        volume = 0
        rate = 1
        canHeal = true
        publishLocked()
        if (route != null) {
            val generation = liveGeneration
            buildJob = launchTracked { buildChannel(route, generation) }
        }
    }

    fun pickMedia(
        kind: MediaKind,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId || liveRoute == null) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        if (preparation != null) {
            notify(BUSY_TEXT)
            return
        }
        val hasCapacity =
            synchronized(mediaLock) {
                retired.removeAll { it.isFinalized }
                // A delete in flight still holds its capacity; only an entry whose
                // delete already failed (left for the next startup clear) stops counting,
                // so one undeletable copy can never disable picking for the whole session.
                val retained =
                    retired.count { !it.hasDeleteFailed } +
                        (if (configured != null) 1 else 0) +
                        (if (uncertain != null) 1 else 0) +
                        (if (activating != null) 1 else 0)
                uncertain == null && activating == null && retained < MAX_RETAINED_PACKAGES
            }
        if (!hasCapacity) {
            notify(BUSY_TEXT)
            return
        }
        val preparation = Preparation(kind, trackedSelectionId, liveGeneration)
        this.preparation = preparation
        preparingBytes = 0L
        preparingTotalBytes = null
        publishLocked()
        preparation.job =
            launchTracked {
                runPreparation(preparation)
            }
    }

    fun cancelPreparation() {
        requireTurn()
        if (isClosed) return
        cancelInFlightPreparationLocked()
    }

    /**
     * Cancels the in-flight preparation for real: the flag for the copy loops, the job
     * cancel for a suspended pick/copy (including one still waiting on `cacheReady`),
     * and an explicit SAF cancel so a late system-picker result can never complete the
     * next pick. Runs in the turn; coroutine cleanup settles asynchronously.
     */
    private fun cancelInFlightPreparationLocked() {
        val current = preparation ?: return
        current.isCancelled = true
        current.job?.cancel()
        picker.cancelPick()
    }

    fun cast(
        action: CastAction,
        selectionId: Long,
    ) {
        when (action) {
            CastAction.PLAY -> {
                if (!checkMediaControlReady(selectionId, true)) return
                val generation = liveGeneration
                launchControl(
                    generation = generation,
                    route = controlRoute(),
                    send = { channel -> channel.play { isGenerationLive(generation) } },
                    onSuccess = { channel ->
                        playState = PLAYING_STATE
                        startPollingLocked(channel)
                    },
                )
            }

            CastAction.PAUSE -> {
                if (!checkMediaControlReady(selectionId, true)) return
                val generation = liveGeneration
                launchControl(
                    generation = generation,
                    route = controlRoute(),
                    send = { channel -> channel.pause { isGenerationLive(generation) } },
                    onSuccess = { playState = PAUSED_STATE },
                )
            }

            CastAction.STOP -> {
                stop(selectionId)
            }
        }
    }

    fun seekTo(
        millis: Long,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (!checkMediaControlReady(selectionId, true)) return
        val target = millis.coerceAtLeast(0)
        pendingSeekTarget = target
        viewPositionMs = target
        seekDeadlineJob?.cancel()
        val generation = liveGeneration
        seekDeadlineJob =
            launchTracked {
                clock.sleep(SEEK_CONFIRM_WINDOW_MS)
                control.turn {
                    if (pendingSeekTarget == target && liveGeneration == generation) {
                        pendingSeekTarget = null
                        viewPositionMs = lastActualPositionMs
                        publishLocked()
                    }
                }
            }
        publishLocked()
        launchControl(
            generation = generation,
            route = controlRoute(),
            send = { channel -> channel.seek(target) { isGenerationLive(generation) } },
            onSuccess = {},
            onFailure = {
                if (pendingSeekTarget == target) {
                    pendingSeekTarget = null
                    viewPositionMs = lastActualPositionMs
                    seekDeadlineJob?.cancel()
                    seekDeadlineJob = null
                }
            },
        )
    }

    fun setRate(
        value: Int,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (value !in VALID_RATES) {
            notify(INVALID_RATE_TEXT)
            return
        }
        if (!checkMediaControlReady(selectionId, true)) return
        val generation = liveGeneration
        launchControl(
            generation = generation,
            route = controlRoute(),
            send = { channel -> channel.setRate(value) },
            onSuccess = { rate = value },
        )
    }

    fun setVolume(
        value: Int,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (value !in 0..MAX_VOLUME) {
            notify(INVALID_VOLUME_TEXT)
            return
        }
        if (selectionId != trackedSelectionId || controlRoute() == null) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val generation = liveGeneration
        launchControl(
            generation = generation,
            route = controlRoute(),
            send = { channel -> channel.setVolume(value) },
            onSuccess = { volume = value },
        )
    }

    fun beginClose(deadlineMillis: Long) {
        requireTurn()
        if (isClosed) return
        isClosed = true
        closeDeadlineMillis = deadlineMillis
        liveGeneration++
        preparation?.isCancelled = true
        preparation?.job?.cancel()
        picker.cancelPick()
        preparation = null
        cancelLockedJobs()
        val retiredController = controller
        controller = null
        boundRoute = null
        mediaServer.shutdown()
        synchronized(jobsLock) {
            jobs.toList().forEach { it.cancel() }
        }
        // Launch the disconnect/deletion jobs only after cancelling the running ones, so
        // they are not cancelled before they can run; closeResult waits for them by
        // tracked count (control reader included via the disconnect job). Controllers
        // an earlier retire job never reached (cancelled before start) are consumed
        // from the pending set and scheduled again here.
        val pendingControllers = drainPendingRetiredControllers()
        if (retiredController != null) retireControllerAsync(retiredController)
        for (pendingController in pendingControllers) {
            if (pendingController !== retiredController) retireControllerAsync(pendingController)
        }
        retireAllLocked()
        if (allEntriesFinalizedLocked() && mediaServer.unsettledHandlers == 0) {
            synchronized(jobsLock) {
                if (frozenCloseReport == null && jobs.isEmpty()) {
                    frozenCloseReport = CloseReport(closed = true)
                }
            }
        }
        publishLocked()
    }

    fun closeResult(): CloseReport? {
        if (!isClosed) return CloseReport(closed = true)
        expireCloseLocked()
        // Entry finalization is sampled outside jobsLock: finalization takes mediaLock
        // before jobsLock when it launches its delete job, so the reverse nesting here
        // could deadlock.
        val entriesSettled = allEntriesFinalizedLocked()
        return synchronized(jobsLock) {
            frozenCloseReport?.let { return@synchronized it }
            if (jobs.isEmpty() && entriesSettled && mediaServer.unsettledHandlers == 0) {
                CloseReport(closed = true).also { frozenCloseReport = it }
            } else {
                null
            }
        }
    }

    private fun expireCloseLocked() {
        if (!isClosed || clock.nowMillis() < closeDeadlineMillis) return
        val unsettledEntries = synchronized(mediaLock) { unfinalizedCountLocked() }
        synchronized(jobsLock) {
            if (frozenCloseReport != null) return
            val unsettled = jobs.size + mediaServer.unsettledHandlers + unsettledEntries
            if (unsettled > 0) {
                frozenCloseReport = CloseReport(closed = false, failedOwner = OWNER, unsettled = unsettled)
            }
        }
    }

    private fun unfinalizedCountLocked(): Int {
        val held = listOfNotNull(configured, uncertain, activating) + retired
        return held.count { !it.isFinalized }
    }

    private fun allEntriesFinalizedLocked(): Boolean = synchronized(mediaLock) { unfinalizedCountLocked() == 0 }

    // ------------------------------------------------------------------ preparation

    private suspend fun runPreparation(preparation: Preparation) {
        var committed: StoredMedia? = null
        var coverCommitted: StoredMedia? = null
        try {
            // The await sits inside the try: a cancel landing while the startup clear is
            // still running (or before this job ever starts) must still release the slot.
            cacheReady.await()
            val source = picker.pick(preparation.kind)
            if (source == null || preparation.isCancelled || !isPreparationLive(preparation)) {
                finishPreparation(preparation)
                return
            }
            val totalBytes = source.totalBytes
            if (totalBytes != null && totalBytes > MAX_MEDIA_BYTES) {
                notifyAfterTurn(TOO_LARGE_TEXT)
                finishPreparation(preparation)
                return
            }
            val stored =
                copySourceOrNull(preparation, source, MAX_MEDIA_BYTES, publishProgress = true)
            if (stored == null) {
                finishPreparation(preparation)
                return
            }
            committed = stored
            val coverSource = source.cover
            if (coverSource != null) {
                coverCommitted =
                    copySourceOrNull(preparation, coverSource, MAX_COVER_BYTES, publishProgress = false)
                if (coverCommitted == null) {
                    deleteCopy(stored.id)
                    finishPreparation(preparation)
                    return
                }
            }
            activate(preparation, source, stored, coverCommitted, coverSource)
        } catch (error: CancellationException) {
            deleteCommitted(committed, coverCommitted)
            throw error
        } catch (_: Exception) {
            deleteCommitted(committed, coverCommitted)
            notifyAfterTurn(PREPARE_FAILED_TEXT)
        } finally {
            finishPreparation(preparation)
        }
    }

    private fun deleteCommitted(
        committed: StoredMedia?,
        coverCommitted: StoredMedia?,
    ) {
        committed?.let { deleteCopy(it.id) }
        coverCommitted?.let { deleteCopy(it.id) }
    }

    /** Deletes one prepared copy off-turn; a failure is reported once, never swallowed. */
    private fun deleteCopy(entryId: String) {
        val deleted = runCatching { cache.delete(entryId) }.getOrDefault(false)
        if (!deleted && deleteFailureNotified.compareAndSet(false, true)) {
            notifyAfterTurn(CACHE_DELETE_FAILED_TEXT)
        }
    }

    /**
     * Opens [source] and copies it through the cache. The input is closed on every path —
     * including [CastCache.begin] failing after the open (the writer is created inside the
     * try whose finally owns the input) and cancellation mid-copy.
     */
    private suspend fun copySourceOrNull(
        preparation: Preparation,
        source: MediaSource,
        budget: Long,
        publishProgress: Boolean,
    ): StoredMedia? {
        val input = source.open()
        try {
            val writer = cache.begin()
            return try {
                val copied = copyStream(preparation, input, writer, budget, source.totalBytes, publishProgress)
                if (copied == null) writer.discard()
                copied
            } finally {
                runCatching { writer.close() }
            }
        } finally {
            runCatching { input.close() }
        }
    }

    /**
     * Copies one stream into [writer] under the size budget, publishing main-stream
     * progress. Returns the committed copy, or null after reporting the reason (cancelled
     * preparations stay silent; over-limit and I/O failures notify). Partial copies are
     * discarded by the caller.
     */
    private suspend fun copyStream(
        preparation: Preparation,
        input: MediaInput,
        writer: CastCacheWriter,
        budget: Long,
        totalBytes: Long?,
        publishProgress: Boolean,
    ): StoredMedia? {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (preparation.isCancelled || !isPreparationLive(preparation)) {
                throw CancellationException("cast preparation cancelled")
            }
            val count = input.read(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > 0) {
                copied += count
                if (copied > budget) {
                    notifyAfterTurn(if (budget == MAX_COVER_BYTES) COVER_TOO_LARGE_TEXT else TOO_LARGE_TEXT)
                    return null
                }
                writer.write(buffer, 0, count)
                if (publishProgress) {
                    val snapshot = copied
                    control.turn {
                        if (this.preparation === preparation) {
                            preparingBytes = snapshot
                            preparingTotalBytes = totalBytes
                            publishLocked()
                        }
                    }
                }
            }
        }
        return writer.commit()
    }

    private class Registration(
        val entry: PreparedEntry,
        val mediaUrl: String,
        val thumbnailUrl: String?,
    )

    private fun discardCopies(
        stored: StoredMedia,
        coverStored: StoredMedia?,
    ) {
        deleteCopy(stored.id)
        coverStored?.let { deleteCopy(it.id) }
    }

    /** Registers the prepared copies with the media server and claims the activating slot. */
    private fun registerEntry(
        preparation: Preparation,
        source: MediaSource,
        stored: StoredMedia,
        coverStored: StoredMedia?,
        coverSource: MediaSource?,
        wireType: String,
        generation: Int,
    ): Registration? {
        val entry =
            PreparedEntry(
                id = "$wireType-${UUID.randomUUID()}",
                coverId = coverStored?.let { "cover-${UUID.randomUUID()}" },
                stored = stored,
                coverStored = coverStored,
                title = source.displayName,
                mime = source.mimeType?.takeIf { it.isNotBlank() } ?: MediaHttpServer.mimeOf(source.displayName),
                coverMime =
                    coverStored?.let {
                        coverSource?.mimeType?.takeIf { mime -> mime.isNotBlank() }
                            ?: MediaHttpServer.mimeOf(coverSource?.displayName.orEmpty())
                    },
            )
        return synchronized(mediaLock) {
            if (!isGenerationLive(generation) || preparation.isCancelled || activating != null) {
                null
            } else {
                mediaServer.register(entry.id, entry.mime, stored.size) { acquireReader(entry, stored) }
                val thumbnailUrl =
                    if (coverStored != null) {
                        val coverId = checkNotNull(entry.coverId)
                        mediaServer.register(coverId, entry.coverMime.orEmpty(), coverStored.size) {
                            acquireReader(entry, coverStored)
                        }
                        mediaServer.urlFor(coverId)
                    } else {
                        null
                    }
                activating = entry
                Registration(entry, mediaServer.urlFor(entry.id), thumbnailUrl)
            }
        }
    }

    /**
     * Settles a setmedia reply into the registry slots. True only when accepted as the
     * configured medium; an entry no longer occupying the activating slot was already
     * retired by stop or a route change, and its readers own deletion.
     */
    private fun settleActivation(
        entry: PreparedEntry,
        reply: CastController.MediaReply,
        source: MediaSource,
    ): Boolean =
        control.turn {
            var accepted = false
            var settleNotice: String? = null
            synchronized(mediaLock) {
                if (activating === entry) {
                    activating = null
                    when (reply) {
                        CastController.MediaReply.ACCEPTED -> {
                            configured?.let { retireLocked(it) }
                            configured = entry
                            title = source.displayName
                            playState = null
                            viewPositionMs = 0L
                            lastActualPositionMs = 0L
                            durationMs = 0L
                            rate = 1
                            canHeal = true
                            accepted = true
                        }

                        CastController.MediaReply.UNCERTAIN -> {
                            uncertain = entry
                            settleNotice = UNCERTAIN_MEDIA_TEXT
                        }

                        CastController.MediaReply.NOT_SENT -> {
                            retireLocked(entry)
                            settleNotice = NOT_SENT_TEXT
                        }

                        CastController.MediaReply.REJECTED -> {
                            retireLocked(entry)
                            settleNotice = REJECTED_TEXT
                        }
                    }
                }
            }
            settleNotice?.let { notify(it) }
            publishLocked()
            accepted
        }

    private suspend fun playConfirmedMedia(
        channel: CastController,
        generation: Int,
    ) {
        if (!isGenerationLive(generation)) return
        val reply =
            runCatching { channel.play { isGenerationLive(generation) } }
                .getOrDefault(CastController.ControlReply.UNCERTAIN)
        // A write that may have landed is never replayed: tear the channel down here on
        // the worker; the notice below survives the disconnect callback clearing it.
        if (reply == CastController.ControlReply.UNCERTAIN) channel.disconnect()
        control.turn {
            if (!isGenerationLive(generation)) return@turn
            if (reply == CastController.ControlReply.ACCEPTED && controller === channel) {
                playState = PLAYING_STATE
                startPollingLocked(channel)
            } else {
                notify(PLAY_UNCONFIRMED_TEXT)
            }
            publishLocked()
        }
    }

    private suspend fun activate(
        preparation: Preparation,
        source: MediaSource,
        stored: StoredMedia,
        coverStored: StoredMedia?,
        coverSource: MediaSource?,
    ) {
        val generation = preparation.generation
        val route = liveRoute
        if (route == null || !isPreparationLive(preparation)) {
            discardCopies(stored, coverStored)
            finishPreparation(preparation)
            return
        }
        val channel = acquireActivationChannel(route, generation)
        if (channel == null || !isPreparationLive(preparation)) {
            discardCopies(stored, coverStored)
            if (isGenerationLive(generation)) notifyAfterTurn(CHANNEL_NOT_READY_TEXT)
            finishPreparation(preparation)
            return
        }
        if (!mediaServer.isRunning && !ensureMediaServer(route, generation)) {
            discardCopies(stored, coverStored)
            notifyAfterTurn(CHANNEL_NOT_READY_TEXT)
            finishPreparation(preparation)
            return
        }
        val wireType = wireType(preparation.kind)
        val registration =
            registerEntry(preparation, source, stored, coverStored, coverSource, wireType, generation)
        if (registration == null) {
            discardCopies(stored, coverStored)
            finishPreparation(preparation)
            return
        }
        val entry = registration.entry
        val mediaUrl = registration.mediaUrl
        val thumbnailUrl = registration.thumbnailUrl
        val reply =
            runCatching {
                channel.setMediaResult(wireType, mediaUrl, source.displayName, thumbnailUrl) {
                    isGenerationLive(generation) && !preparation.isCancelled
                }
            }.getOrDefault(CastController.MediaReply.UNCERTAIN)
        val accepted = settleActivation(entry, reply, source)
        if (accepted) playConfirmedMedia(channel, generation)
        finishPreparation(preparation)
    }

    /**
     * The channel a new medium activates on. Replacing an active medium disconnects the
     * old control channel first: two live control sessions would scramble the TV's
     * session ownership, so the replacement always dials a clean session.
     */
    private suspend fun acquireActivationChannel(
        route: EffectiveRoute,
        generation: Int,
    ): CastController? {
        if (!isGenerationLive(generation)) return null
        beforeReplacementDisconnect()
        disconnectCurrentChannelForReplacement(generation)
        if (!isGenerationLive(generation)) return null
        val current = controller?.takeIf { it.isConnected }
        return current ?: buildChannel(route, generation)
    }

    private fun finishPreparation(preparation: Preparation) {
        control.turn {
            if (this.preparation === preparation) {
                this.preparation = null
                preparingBytes = null
                preparingTotalBytes = null
                publishLocked()
            }
        }
    }

    // ------------------------------------------------------------------ control channel

    private fun isGenerationLive(generation: Int): Boolean = !isClosed && liveGeneration == generation

    /**
     * Endpoint identity ignores the IDC session incarnation: same TV, same addresses.
     * Any change in the canonical hosts, the scoped bind/dial hosts, or the cast port
     * makes the route a different endpoint for retirement purposes.
     */
    private fun sameEndpoint(
        first: EffectiveRoute,
        second: EffectiveRoute,
    ): Boolean =
        first.targetIp == second.targetIp &&
            first.localHost == second.localHost &&
            first.remoteHost == second.remoteHost &&
            first.localBindHost == second.localBindHost &&
            first.remoteDialHost == second.remoteDialHost &&
            first.isIpv6 == second.isIpv6 &&
            first.projectionPort == second.projectionPort

    /** Route for control operations: the live one, or the last one while IDC recovers. */
    private fun controlRoute(): EffectiveRoute? = liveRoute ?: lastRoute

    private fun isPreparationLive(preparation: Preparation): Boolean =
        isGenerationLive(preparation.generation) && preparation.selectionId == trackedSelectionId

    private fun candidatePorts(route: EffectiveRoute): List<Int> {
        val override = ports.castPortFor(route.targetIp) ?: ports.castPort
        return when {
            override != null && override in 1..65535 -> listOf(override)
            route.projectionPort in 1..65535 -> listOf(route.projectionPort)
            else -> listOf(FALLBACK_PORT_1, FALLBACK_PORT_2)
        }
    }

    /**
     * Builds (or reuses) the control channel under [connectMutex]: selection builds,
     * activation builds and heal rebuilds all funnel through here, so two builders can
     * never hold simultaneous sessions to the TV and orphan the loser's reader thread.
     */
    private suspend fun buildChannel(
        route: EffectiveRoute,
        generation: Int,
    ): CastController? =
        connectMutex.withLock {
            buildChannelLocked(route, generation)
        }

    private suspend fun buildChannelLocked(
        route: EffectiveRoute,
        generation: Int,
    ): CastController? {
        if (!isGenerationLive(generation)) return null
        // A controller detached by a turn (selection change/stop) is disconnected here,
        // on this worker, before any new dial — never two live sessions at once.
        for (pendingRetired in drainPendingRetiredControllers()) {
            pendingRetired.disconnect()
            pendingRetired.awaitStopped(CANDIDATE_STOP_WAIT_MS)
        }
        val existing = controller
        if (existing != null && existing.isConnected) return existing
        disconnectReplacedController()
        for (candidatePort in candidatePorts(route)) {
            if (!isGenerationLive(generation)) return null
            val trial = dialCandidateChannel(route, candidatePort) ?: continue
            return installCandidateChannel(trial, route, generation)
        }
        return null
    }

    private fun disconnectReplacedController() {
        val replaced =
            control.turn {
                val old = controller
                controller = null
                old
            }
        val pending = drainPendingRetiredControllers()
        replaced?.disconnect()
        replaced?.awaitStopped()
        for (pendingController in pending) {
            if (pendingController !== replaced) {
                pendingController.disconnect()
                pendingController.awaitStopped()
            }
        }
    }

    private fun drainPendingRetiredControllers(): List<CastController> =
        synchronized(pendingRetiredLock) {
            pendingRetiredControllers.toList().also { pendingRetiredControllers.clear() }
        }

    private fun untrackPendingRetiredController(channel: CastController) {
        synchronized(pendingRetiredLock) { pendingRetiredControllers.remove(channel) }
    }

    /**
     * Hands a turn-detached controller to a worker: the pending slot lets the next
     * build disconnect it before dialing, and this tracked job guarantees the reader
     * thread is awaited even when no build follows (reported in the close account).
     */
    private fun retireControllerAsync(channel: CastController) {
        synchronized(pendingRetiredLock) { pendingRetiredControllers += channel }
        launchTracked {
            channel.disconnect()
            channel.awaitStopped(CANDIDATE_STOP_WAIT_MS)
            untrackPendingRetiredController(channel)
        }
    }

    /**
     * Replacement disconnect for [activate]: runs on the preparation worker. The
     * active-media check and the controller detach happen in one turn only when
     * [generation] is still live — a stale activation thread resumed after a reselection
     * must never detach (and disconnect) the new generation's control channel.
     */
    private fun disconnectCurrentChannelForReplacement(generation: Int) {
        val detached =
            control.turn {
                if (!isGenerationLive(generation)) {
                    null
                } else {
                    val hasActiveMedia =
                        synchronized(mediaLock) { configured != null || activating != null || uncertain != null }
                    if (!hasActiveMedia) {
                        null
                    } else {
                        val old = controller
                        controller = null
                        old
                    }
                }
            }
        val pending = drainPendingRetiredControllers()
        detached?.disconnect()
        detached?.awaitStopped(CANDIDATE_STOP_WAIT_MS)
        for (pendingController in pending) {
            if (pendingController !== detached) {
                pendingController.disconnect()
                pendingController.awaitStopped(CANDIDATE_STOP_WAIT_MS)
            }
        }
    }

    private fun dialCandidateChannel(
        route: EffectiveRoute,
        candidatePort: Int,
    ): CastController? {
        val trial = CastController(route.remoteDialHost, candidatePort)
        // Write permission follows channel identity, not the build generation: a
        // stop() that bumps the generation must still be able to send /stop on the
        // current channel, and the same channel stays reusable for the next pick.
        trial.permitsWrite = { !isClosed && controller === trial }
        trial.onEvent = { state, duration, position, eventVolume, eventRate ->
            control.turn { applyPlaybackEventLocked(trial, state, duration, position, eventVolume, eventRate) }
        }
        trial.onDisconnected = {
            scope.launch {
                control.turn { onControllerDisconnectedLocked(trial) }
            }
        }
        if (trial.connect()) return trial
        trial.disconnect()
        trial.awaitStopped(CANDIDATE_STOP_WAIT_MS)
        return null
    }

    private suspend fun installCandidateChannel(
        trial: CastController,
        route: EffectiveRoute,
        generation: Int,
    ): CastController? {
        if (!isGenerationLive(generation)) {
            trial.disconnect()
            return null
        }
        beforeChannelInstall()
        if (!ensureMediaServer(route, generation)) {
            trial.disconnect()
            trial.awaitStopped(CANDIDATE_STOP_WAIT_MS)
            return null
        }
        val installedChannel =
            control.turn {
                val current = controller
                val currentRoute = lastRoute
                when {
                    current != null && current.isConnected -> {
                        current
                    }

                    isGenerationLive(generation) && currentRoute != null && sameEndpoint(currentRoute, route) -> {
                        controller = trial
                        trial
                    }

                    else -> {
                        null
                    }
                }
            }
        if (installedChannel !== trial) {
            trial.disconnect()
            trial.awaitStopped(CANDIDATE_STOP_WAIT_MS)
            return installedChannel
        }
        publishFromTurn()
        fetchServerInfo(trial, generation)
        return trial
    }

    /**
     * Binds the media server for [route] off any lock: only the bound-route check/update
     * touch [mediaLock], the blocking bind runs on this worker thread, and a generation
     * rejected while binding stops only the listener this call installed (by bind token)
     * instead of leaking it — a newer generation's listener is never touched.
     * Binding uses the scoped [EffectiveRoute.localBindHost]; the advertised URL and the
     * source check use the canonical hosts (the TV cannot resolve a local `%zone`).
     */
    private fun ensureMediaServer(
        route: EffectiveRoute,
        generation: Int,
    ): Boolean {
        if (!isGenerationLive(generation)) return false
        val isAlreadyBound =
            synchronized(mediaLock) {
                val currentBound = boundRoute
                if (mediaServer.isRunning && currentBound != null && sameEndpoint(currentBound, route)) {
                    boundRoute = route
                    true
                } else {
                    false
                }
            }
        if (isAlreadyBound) return true
        if (!isGenerationLive(generation)) return false
        mediaServer.writeTimeoutMillis = writeTimeoutMillis()
        val token = mediaServer.startWithToken(route.localBindHost, route.remoteHost, route.localHost) ?: return false
        afterMediaServerStart()
        if (!isGenerationLive(generation)) {
            mediaServer.stopIfCurrent(token)
            return false
        }
        synchronized(mediaLock) { boundRoute = route }
        return true
    }

    private fun fetchServerInfo(
        channel: CastController,
        generation: Int,
    ) {
        launchTracked {
            val info = runCatching { channel.serverInfo() }.getOrNull() ?: return@launchTracked
            control.turn {
                if (controller === channel && isGenerationLive(generation)) {
                    serverInfo = info
                    publishLocked()
                }
            }
        }
    }

    private fun onControllerDisconnectedLocked(channel: CastController) {
        requireTurn()
        if (controller === channel) {
            controller = null
            if (pollChannel === channel) {
                pollJob?.cancel()
                pollJob = null
                pollChannel = null
            }
            publishLocked()
        }
    }

    /**
     * Runs one ordinary control POST with typed settlement: only a pre-write refusal
     * ([CastController.ControlReply.NOT_SENT]) may heal-rebuild and resend, once, within
     * the [canHeal] budget. An UNCERTAIN write (bytes may have landed, no confirmation)
     * is never replayed — the wedged channel is disconnected here on the worker and the
     * failure is surfaced even if the disconnect callback already cleared [controller].
     */
    private fun launchControl(
        generation: Int,
        route: EffectiveRoute?,
        send: (CastController) -> CastController.ControlReply,
        onSuccess: (CastController) -> Unit,
        onFailure: (() -> Unit)? = null,
    ) {
        launchTracked {
            controlMutex.withLock {
                if (!isGenerationLive(generation) || route == null) return@withLock
                var channel = acquireControlChannel(route, generation, onFailure) ?: return@withLock
                var reply = runCatching { send(channel) }.getOrDefault(CastController.ControlReply.UNCERTAIN)
                if (reply == CastController.ControlReply.NOT_SENT && canHeal && isGenerationLive(generation)) {
                    canHeal = false
                    val rebuilt = buildChannel(route, generation)
                    if (rebuilt != null) {
                        channel = rebuilt
                        reply =
                            runCatching { send(channel) }.getOrDefault(CastController.ControlReply.UNCERTAIN)
                    }
                }
                if (reply == CastController.ControlReply.UNCERTAIN) {
                    channel.disconnect()
                }
                val settledChannel = channel
                val settledReply = reply
                control.turn {
                    if (!isGenerationLive(generation)) return@turn
                    if (settledReply == CastController.ControlReply.ACCEPTED) {
                        if (controller === settledChannel) {
                            onSuccess(settledChannel)
                            publishLocked()
                        }
                    } else {
                        // Failure settlement does not depend on the channel still being
                        // installed: a disconnect callback may have cleared it already.
                        onFailure?.invoke()
                        notify(CONTROL_UNCONFIRMED_TEXT)
                        publishLocked()
                    }
                }
            }
        }
    }

    /** The live channel, rebuilding a dead one once within the heal budget. */
    private suspend fun acquireControlChannel(
        route: EffectiveRoute,
        generation: Int,
        onFailure: (() -> Unit)?,
    ): CastController? {
        val current = controller
        if (current != null && current.isConnected) return current
        if (!canHeal) {
            notifyControlFailure(onFailure)
            return null
        }
        canHeal = false
        val rebuilt = buildChannel(route, generation)
        if (rebuilt == null) notifyControlFailure(onFailure)
        return rebuilt
    }

    private fun notifyControlFailure(onFailure: (() -> Unit)?) {
        control.turn {
            if (!isClosed) {
                onFailure?.invoke()
                notify(CONTROL_UNCONFIRMED_TEXT)
                publishLocked()
            }
        }
    }

    private fun startPollingLocked(channel: CastController) {
        requireTurn()
        if (pollJob?.isActive == true && pollChannel === channel) return
        if (pollJob?.isActive == true) pollJob?.cancel()
        pollChannel = channel
        pollJob =
            launchTracked {
                while (currentCoroutineContext().isActive) {
                    val info = runCatching { channel.playbackInfo() }.getOrNull()
                    val settled =
                        control.turn {
                            if (controller === channel) applyPlaybackInfoLocked(info) else false
                        }
                    if (settled || controller !== channel || !channel.isConnected) return@launchTracked
                    clock.sleep(POLL_INTERVAL_MS)
                }
            }
    }

    /** Returns true when polling must stop (completed/stopped/error or a dead channel). */
    private fun applyPlaybackInfoLocked(info: CastController.PlaybackInfo?): Boolean {
        requireTurn()
        if (info == null) return controller == null
        if (info.state.isNotBlank()) playState = info.state
        if (info.duration > 0) durationMs = info.duration
        if (info.volume != 0) volume = info.volume
        if (info.rate > 0) rate = info.rate
        applyActualPositionLocked(info.position)
        if (info.state == COMPLETED_STATE) retireCompletedMediaLocked()
        publishLocked()
        return info.state in STOP_POLLING_STATES
    }

    /** Natural completion ends the cast: retire the finished copy (readers drain first). */
    private fun retireCompletedMediaLocked() {
        requireTurn()
        synchronized(mediaLock) {
            val completed = configured
            configured = null
            completed?.let { retireLocked(it) }
        }
    }

    private fun applyPlaybackEventLocked(
        channel: CastController,
        state: String,
        duration: Long,
        position: Long,
        eventVolume: Int,
        eventRate: Int,
    ) {
        requireTurn()
        if (controller !== channel) return
        if (state.isNotBlank()) playState = state
        if (duration > 0) durationMs = duration
        if (eventVolume >= 0) volume = eventVolume
        if (eventRate > 0) rate = eventRate
        applyActualPositionLocked(position)
        if (state == COMPLETED_STATE) retireCompletedMediaLocked()
        publishLocked()
        if (state in STOP_POLLING_STATES) {
            pollJob?.cancel()
            pollJob = null
            pollChannel = null
        }
    }

    private fun applyActualPositionLocked(actualPosition: Long) {
        requireTurn()
        lastActualPositionMs = actualPosition
        val target = pendingSeekTarget
        if (target == null) {
            viewPositionMs = actualPosition
            return
        }
        if (abs(actualPosition - target) <= SEEK_CONFIRM_TOLERANCE_MS) {
            pendingSeekTarget = null
            seekDeadlineJob?.cancel()
            seekDeadlineJob = null
            viewPositionMs = actualPosition
        }
        // Otherwise the optimistic target stays on screen until the confirm deadline.
    }

    // ------------------------------------------------------------------ stop / readiness

    private fun stop(selectionId: Long) {
        requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId) {
            notify(STALE_TEXT)
            return
        }
        liveGeneration++
        val generation = liveGeneration
        pollJob?.cancel()
        pollJob = null
        pollChannel = null
        seekDeadlineJob?.cancel()
        seekDeadlineJob = null
        pendingSeekTarget = null
        var wasActivating = false
        var hadEntries = false
        synchronized(mediaLock) {
            wasActivating = activating != null
            hadEntries = configured != null || activating != null || uncertain != null
            retireAllLocked()
        }
        title = null
        playState = null
        viewPositionMs = 0L
        lastActualPositionMs = 0L
        durationMs = 0L
        rate = 1
        canHeal = true
        publishLocked()
        if (wasActivating) {
            // A setmedia is in flight on this channel: disconnect instead of writing
            // /stop into an unknown session state. Detach here, close on a worker.
            val activatingChannel = controller
            controller = null
            if (activatingChannel != null) retireControllerAsync(activatingChannel)
        } else {
            val channel = controller
            if (channel != null) {
                launchTracked {
                    val reply =
                        runCatching { channel.stop() }.getOrDefault(CastController.ControlReply.UNCERTAIN)
                    if (reply == CastController.ControlReply.UNCERTAIN) channel.disconnect()
                    if (reply != CastController.ControlReply.ACCEPTED && isGenerationLive(generation)) {
                        notifyAfterTurn(STOP_UNCONFIRMED_TEXT)
                    }
                }
            } else if (hadEntries) {
                notify(STOP_UNCONFIRMED_TEXT)
            }
        }
    }

    private fun checkMediaControlReady(
        selectionId: Long,
        mediaScoped: Boolean,
    ): Boolean {
        requireTurn()
        if (isClosed) return false
        if (selectionId != trackedSelectionId) {
            notify(STALE_TEXT)
            return false
        }
        if (controlRoute() == null) {
            notify(UNAVAILABLE_TEXT)
            return false
        }
        if (!mediaScoped) return true
        if (preparation != null) {
            notify(BUSY_TEXT)
            return false
        }
        val uncertainPresent = synchronized(mediaLock) { uncertain != null }
        if (uncertainPresent) {
            notify(UNCERTAIN_BUSY_TEXT)
            return false
        }
        val hasConfigured = synchronized(mediaLock) { configured != null }
        if (!hasConfigured) {
            notify(NO_MEDIA_TEXT)
            return false
        }
        return true
    }

    private fun cancelLockedJobs() {
        pollJob?.cancel()
        pollJob = null
        pollChannel = null
        seekDeadlineJob?.cancel()
        seekDeadlineJob = null
        buildJob?.cancel()
        buildJob = null
    }

    // ------------------------------------------------------------------ registry leases

    private fun retireAllLocked() {
        synchronized(mediaLock) {
            configured?.let { retireLocked(it) }
            activating?.let { retireLocked(it) }
            uncertain?.let { retireLocked(it) }
            configured = null
            activating = null
            uncertain = null
            // Entries retired earlier whose delete never settled (e.g. cancelled by a
            // close sweep before it started) get their delete rescheduled here.
            for (entry in retired.toList()) {
                if (entry.readers.get() == 0) scheduleFinalizeLocked(entry)
            }
        }
    }

    /**
     * Seals [entry] against new readers; deletion follows the last reader. Caller holds
     * mediaLock. Sealing/unregistering never blocks (socket closes are handed to the
     * media server's lifecycle thread); the entry stays in [retired] — holding its
     * capacity — until a worker delete actually succeeds.
     */
    private fun retireLocked(entry: PreparedEntry) {
        synchronized(mediaLock) {
            if (entry.isSealed) {
                // Already retired (e.g. a delete cancelled before it started): give a
                // drained entry its delete another chance instead of stranding it.
                if (entry.readers.get() == 0) scheduleFinalizeLocked(entry)
                return
            }
            entry.isSealed = true
            mediaServer.unregister(entry.id)
            entry.coverId?.let { mediaServer.unregister(it) }
            if (entry.readers.get() == 0) {
                scheduleFinalizeLocked(entry)
            } else if (entry !in retired) {
                retired += entry
            }
        }
    }

    /** Starts the off-turn delete for a drained entry exactly once. Caller holds mediaLock. */
    private fun scheduleFinalizeLocked(entry: PreparedEntry) {
        if (entry.isFinalized || entry.hasDeleteFailed || entry.isDeleteScheduled) return
        entry.isDeleteScheduled = true
        if (entry !in retired) retired += entry
        lateinit var job: Job
        job =
            launchTracked {
                deleteEntry(entry)
            }
        entry.deleteJob = job
        job.invokeOnCompletion { cause ->
            // A job cancelled (or failed) before deleteEntry settles must not leave the
            // entry permanently marked scheduled; reset only this exact job's claim.
            if (cause != null) {
                synchronized(mediaLock) {
                    if (entry.deleteJob === job && entry.isDeleteScheduled && !entry.isFinalized) {
                        entry.isDeleteScheduled = false
                        entry.deleteJob = null
                    }
                }
            }
        }
    }

    /**
     * Deletes the entry's copies on this worker, then settles in a turn: only a
     * successful delete marks the entry finalized and releases its capacity. A failed
     * delete keeps the entry tracked (close reports it) but stops counting capacity and
     * is reported once; the next startup clear retries the file removal.
     */
    private suspend fun deleteEntry(entry: PreparedEntry) {
        val mainDeleted = runCatching { cache.delete(entry.stored.id) }.getOrDefault(false)
        val coverDeleted =
            entry.coverStored?.let { runCatching { cache.delete(it.id) }.getOrDefault(false) } ?: true
        val isDeleted = mainDeleted && coverDeleted
        control.turn {
            synchronized(mediaLock) {
                entry.isDeleteScheduled = false
                entry.deleteJob = null
                if (isDeleted) {
                    entry.isFinalized = true
                    retired.remove(entry)
                } else {
                    entry.hasDeleteFailed = true
                }
            }
            if (!isDeleted && !isClosed && deleteFailureNotified.compareAndSet(false, true)) {
                notify(CACHE_DELETE_FAILED_TEXT)
            }
            publishLocked()
        }
    }

    private fun acquireReader(
        entry: PreparedEntry,
        stored: StoredMedia,
    ): CastCacheReader? {
        val acquired =
            synchronized(entry) {
                if (entry.isSealed) {
                    false
                } else {
                    entry.readers.incrementAndGet()
                    true
                }
            }
        if (!acquired) return null
        val reader = cache.open(stored.id)
        if (reader == null) {
            onEntryReaderReleased(entry)
            return null
        }
        return LeaseReader(entry, reader)
    }

    private fun onEntryReaderReleased(entry: PreparedEntry) {
        val drained = entry.readers.decrementAndGet() == 0
        if (drained && entry.isSealed) {
            // Runs on the handler thread that just released the last reader: scheduling
            // is a brief mediaLock section, the delete itself runs on a tracked worker.
            synchronized(mediaLock) {
                if (entry.readers.get() == 0) scheduleFinalizeLocked(entry)
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun notifyAfterTurn(text: String) {
        control.turn {
            if (!isClosed) notify(text)
        }
    }

    private fun publishFromTurn() {
        control.turn { publishLocked() }
    }

    private fun publishLocked() {
        requireTurn()
        view =
            CastView(
                preparingBytes = if (preparation != null) preparingBytes else null,
                preparingTotalBytes = if (preparation != null) preparingTotalBytes else null,
                canCancelPreparation = preparation != null,
                title = title,
                playState = playState,
                positionMs = viewPositionMs,
                durationMs = durationMs,
                volume = volume,
                rate = rate,
                mediaServerUrl = mediaServer.baseUrl.ifEmpty { null },
                serverInfo = serverInfo,
            )
        onStateChanged()
    }

    private fun wireType(kind: MediaKind): String =
        when (kind) {
            MediaKind.IMAGE -> "image"
            MediaKind.VIDEO -> "video"
            MediaKind.AUDIO -> "audio"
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
        const val OWNER = "Cast"
        const val FALLBACK_PORT_1 = 13520
        const val FALLBACK_PORT_2 = 13521
        const val CANDIDATE_STOP_WAIT_MS = 200L
        const val COPY_BUFFER_SIZE = 64 * 1024
        const val MAX_MEDIA_BYTES = 1024L * 1024L * 1024L
        const val MAX_COVER_BYTES = 16L * 1024L * 1024L
        const val MAX_RETAINED_PACKAGES = 2
        const val POLL_INTERVAL_MS = 1_000L
        const val SEEK_CONFIRM_WINDOW_MS = 2_500L
        const val SEEK_CONFIRM_TOLERANCE_MS = 3_000L
        const val MAX_VOLUME = 30
        val VALID_RATES = setOf(1, 2, 3)
        val STOP_POLLING_STATES = setOf("completed", "stopped", "error")
        const val PLAYING_STATE = "playing"
        const val PAUSED_STATE = "paused"
        const val COMPLETED_STATE = "completed"

        const val UNAVAILABLE_TEXT = "电视控制通道不可用"
        const val BUSY_TEXT = "投屏繁忙，请结算上一项媒体后重试"
        const val NO_MEDIA_TEXT = "暂无投屏媒体"
        const val STALE_TEXT = "设备已切换，请重试"
        const val CHANNEL_NOT_READY_TEXT = "投屏通道未就绪，请稍后重试"
        const val TOO_LARGE_TEXT = "媒体超过 1 GiB，已停止投屏"
        const val COVER_TOO_LARGE_TEXT = "封面超过 16 MiB，已停止投屏"
        const val PREPARE_FAILED_TEXT = "无法准备所选媒体"
        const val UNCERTAIN_MEDIA_TEXT = "投屏结果未确认，可以退出投屏后重新选择"
        const val UNCERTAIN_BUSY_TEXT = "媒体正在切换或状态未确认"
        const val NOT_SENT_TEXT = "媒体指令未写出"
        const val REJECTED_TEXT = "设备拒绝这项媒体"
        const val PLAY_UNCONFIRMED_TEXT = "媒体已配置，播放结果未确认"
        const val CONTROL_UNCONFIRMED_TEXT = "投屏控制结果未确认"
        const val STOP_UNCONFIRMED_TEXT = "本地供片已结束，电视停止结果未确认"
        const val INVALID_RATE_TEXT = "倍速只能是 1、2 或 3"
        const val INVALID_VOLUME_TEXT = "音量须在 0 到 30 之间"
        const val CACHE_DELETE_FAILED_TEXT = "投屏缓存删除失败，将在下次启动重试"
        const val CACHE_CLEAR_FAILED_TEXT = "投屏缓存清理失败，将在下次启动重试"
    }
}
