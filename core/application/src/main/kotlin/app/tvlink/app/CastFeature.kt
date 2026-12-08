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

        @Volatile
        var isFinalized: Boolean = false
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
    private var trackedIdcSessionId = 0L
    private var trackedConnected = false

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

    private var boundRoute: EffectiveRoute? = null
    private var buildJob: Job? = null
    private var pollJob: Job? = null

    /** Channel [pollJob] is polling; a heal to a new channel must not wait for the old job. */
    private var pollChannel: CastController? = null
    private var seekDeadlineJob: Job? = null

    @Volatile
    private var canHeal = true

    /** Test fixture: runs after a trial dial succeeds and before it is installed or reused. */
    internal var beforeChannelInstall: () -> Unit = {}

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
        idcSessionId: Long,
        connected: Boolean,
        route: EffectiveRoute?,
    ) {
        requireTurn()
        if (isClosed) return
        val isSelectionChanged = selectionId != trackedSelectionId
        val isEndpointChanged =
            route != null && lastRoute != null && !sameEndpoint(route, checkNotNull(lastRoute))
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        trackedConnected = connected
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
        preparation?.isCancelled = true
        preparation = null
        preparingBytes = null
        preparingTotalBytes = null
        controller?.disconnect()
        controller = null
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
                val retained =
                    retired.size +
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
        val current = preparation ?: return
        current.isCancelled = true
        current.job?.cancel()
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
        preparation = null
        cancelLockedJobs()
        controller?.disconnect()
        controller = null
        boundRoute = null
        mediaServer.shutdown()
        synchronized(jobsLock) {
            jobs.toList().forEach { it.cancel() }
        }
        // Retire after cancelling the running jobs, so the deletion jobs launched here are
        // not cancelled before they can run; closeResult waits for them by tracked count.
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
        cacheReady.await()
        var committed: StoredMedia? = null
        var coverCommitted: StoredMedia? = null
        try {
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
                    cache.delete(stored.id)
                    finishPreparation(preparation)
                    return
                }
            }
            activate(preparation, source, stored, coverCommitted, coverSource)
        } catch (error: CancellationException) {
            deleteCommitted(committed, coverCommitted)
            finishPreparation(preparation)
            throw error
        } catch (_: Exception) {
            deleteCommitted(committed, coverCommitted)
            notifyAfterTurn(PREPARE_FAILED_TEXT)
            finishPreparation(preparation)
        }
    }

    private fun deleteCommitted(
        committed: StoredMedia?,
        coverCommitted: StoredMedia?,
    ) {
        committed?.let { runCatching { cache.delete(it.id) } }
        coverCommitted?.let { runCatching { cache.delete(it.id) } }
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
        cache.delete(stored.id)
        coverStored?.let { cache.delete(it.id) }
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
        val played = runCatching { channel.play { isGenerationLive(generation) } }.getOrDefault(false)
        control.turn {
            if (controller === channel && isGenerationLive(generation)) {
                if (played) {
                    playState = PLAYING_STATE
                    startPollingLocked(channel)
                } else {
                    notify(PLAY_UNCONFIRMED_TEXT)
                }
                publishLocked()
            }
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
        var channel = controller?.takeIf { it.isConnected }
        if (channel == null) {
            channel = buildChannel(route, generation)
        }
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

    /** Endpoint identity ignores the IDC session incarnation: same TV, same addresses. */
    private fun sameEndpoint(
        first: EffectiveRoute,
        second: EffectiveRoute,
    ): Boolean =
        first.targetIp == second.targetIp &&
            first.localHost == second.localHost &&
            first.remoteHost == second.remoteHost &&
            first.isIpv6 == second.isIpv6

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
        replaced?.disconnect()
        replaced?.awaitStopped()
    }

    private fun dialCandidateChannel(
        route: EffectiveRoute,
        candidatePort: Int,
    ): CastController? {
        val trial = CastController(route.remoteHost, candidatePort)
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

    private fun ensureMediaServer(
        route: EffectiveRoute,
        generation: Int,
    ): Boolean =
        synchronized(mediaLock) {
            if (!isGenerationLive(generation)) {
                false
            } else if (mediaServer.isRunning && boundRoute != null && sameEndpoint(checkNotNull(boundRoute), route)) {
                boundRoute = route
                true
            } else {
                mediaServer.writeTimeoutMillis = writeTimeoutMillis()
                val started = mediaServer.start(route.localHost, route.remoteHost)
                if (started) boundRoute = route
                started
            }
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

    private fun launchControl(
        generation: Int,
        route: EffectiveRoute?,
        send: (CastController) -> Boolean,
        onSuccess: (CastController) -> Unit,
        onFailure: (() -> Unit)? = null,
    ) {
        launchTracked {
            controlMutex.withLock {
                if (!isGenerationLive(generation) || route == null) return@withLock
                var channel = acquireControlChannel(route, generation, onFailure) ?: return@withLock
                var accepted = runCatching { send(channel) }.getOrDefault(false)
                if (!accepted && controller === channel && !channel.isConnected && canHeal) {
                    canHeal = false
                    val rebuilt = buildChannel(route, generation)
                    if (rebuilt != null) {
                        channel = rebuilt
                        accepted = runCatching { send(channel) }.getOrDefault(false)
                    }
                }
                val settledChannel = channel
                val settledAccepted = accepted
                control.turn {
                    if (isGenerationLive(generation) && controller === settledChannel) {
                        if (settledAccepted) {
                            onSuccess(settledChannel)
                        } else {
                            onFailure?.invoke()
                            notify(CONTROL_UNCONFIRMED_TEXT)
                        }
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
        publishLocked()
        return info.state in STOP_POLLING_STATES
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
        val channel = controller
        publishLocked()
        if (wasActivating) {
            channel?.disconnect()
        } else if (channel != null) {
            launchTracked {
                val stoppedChannel = runCatching { channel.stop() }.getOrDefault(false)
                if (!stoppedChannel && isGenerationLive(generation)) {
                    notifyAfterTurn(STOP_UNCONFIRMED_TEXT)
                }
            }
        } else if (hadEntries) {
            notify(STOP_UNCONFIRMED_TEXT)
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
        }
    }

    /** Seals [entry] against new readers; deletion follows the last reader. Caller holds mediaLock. */
    private fun retireLocked(entry: PreparedEntry) {
        synchronized(mediaLock) {
            if (entry.isSealed) return
            entry.isSealed = true
            mediaServer.unregister(entry.id)
            entry.coverId?.let { mediaServer.unregister(it) }
            if (entry.readers.get() == 0) {
                finalizeEntryLocked(entry)
            } else if (entry !in retired) {
                retired += entry
            }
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
            scope.launch {
                control.turn { finalizeEntryLocked(entry) }
            }
        }
    }

    private fun finalizeEntryLocked(entry: PreparedEntry) {
        synchronized(mediaLock) {
            if (entry.isFinalized) return
            entry.isFinalized = true
            retired.remove(entry)
        }
        launchTracked {
            val mainDeleted = runCatching { cache.delete(entry.stored.id) }.getOrDefault(false)
            val coverDeleted =
                entry.coverStored?.let { runCatching { cache.delete(it.id) }.getOrDefault(false) } ?: true
            if ((!mainDeleted || !coverDeleted) && deleteFailureNotified.compareAndSet(false, true)) {
                control.turn {
                    if (!isClosed) notify(CACHE_DELETE_FAILED_TEXT)
                }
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
