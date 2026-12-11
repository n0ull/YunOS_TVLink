package app.tvlink.app

import app.tvlink.link.EffectiveRoute
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
 * Owns S10 casting for the current selection: control channel (heal-once on death),
 * media preparation through [CastCache], embedded HTTP server, playback polling, and
 * optimistic seek.
 */
@Suppress("LongParameterList", "LargeClass")
internal class CastFeature(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlLoop,
    private val picker: MediaPicker,
    private val cache: CastCache,
    private val ports: ConnectionPorts,
    private val writeTimeoutMillis: () -> Long,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class ActiveMedia(
        val id: String,
        val coverId: String?,
        val stored: StoredMedia,
        val coverStored: StoredMedia?,
        var isUncertain: Boolean = false,
    )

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

    private val mediaServer = MediaHttpServer()
    private val controlMutex = Mutex()
    private val connectMutex = Mutex()
    private val cacheReady = CompletableDeferred<Unit>()
    private val deleteFailureNotified = AtomicBoolean(false)

    var view: CastView = CastView()
        private set

    @Volatile
    private var isClosed = false
    private var isStarted = false
    private var trackedSelectionId = 0L

    @Volatile
    private var liveRoute: EffectiveRoute? = null

    @Volatile
    private var lastRoute: EffectiveRoute? = null

    @Volatile
    private var liveGeneration = 0

    @Volatile
    private var controller: CastController? = null

    @Volatile
    private var canHeal = true

    private var activeMedia: ActiveMedia? = null
    private var isActivating = false
    private var buildJob: Job? = null

    @Volatile
    private var playJob: Job? = null
    private var pollJob: Job? = null
    private var seekDeadlineJob: Job? = null
    private var preparation: Preparation? = null
    private var preparingBytes: Long? = null
    private var preparingTotalBytes: Long? = null

    private var serverInfo: CastServerInfo? = null
    private var title: String? = null
    private var playState: String? = null
    private var viewPositionMs = 0L
    private var lastActualPositionMs = 0L
    private var durationMs = 0L
    private var volume = 0
    private var rate = 1
    private var pendingSeekTarget: Long? = null

    fun onStart() {
        control.requireTurn()
        if (isStarted || isClosed) return
        isStarted = true
        scope.launch {
            val cleared = runCatching { cache.clearOnStartup() }.getOrDefault(false)
            cacheReady.complete(Unit)
            if (!cleared) {
                control.turn { if (!isClosed) notify(CACHE_CLEAR_FAILED_TEXT) }
            }
        }
    }

    fun onSelectionState(
        selectionId: Long,
        route: EffectiveRoute?,
    ) {
        control.requireTurn()
        if (isClosed) return
        val selectionChanged = selectionId != trackedSelectionId
        val endpointChanged = route != null && lastRoute != null && !sameEndpoint(route, checkNotNull(lastRoute))
        trackedSelectionId = selectionId
        if (!selectionChanged && !endpointChanged) {
            liveRoute = route
            if (route != null) {
                lastRoute = route
                if (controller == null && buildJob?.isActive != true) {
                    val gen = liveGeneration
                    buildJob = scope.launch { buildChannel(route, gen) }
                }
            }
            publish()
            return
        }

        liveRoute = route
        lastRoute = route
        liveGeneration++
        cancelJobsAndPreparation()
        val oldController = controller
        controller = null
        if (oldController != null) scope.launch { oldController.disconnect() }
        retireActiveMedia()
        mediaServer.stop()
        isActivating = false
        serverInfo = null
        volume = 0
        resetPlaybackState()
        publish()
        if (route != null) {
            val gen = liveGeneration
            buildJob = scope.launch { buildChannel(route, gen) }
        }
    }

    fun pickMedia(
        kind: MediaKind,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId || liveRoute == null) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        if (preparation != null || isActivating || activeMedia?.isUncertain == true) {
            notify(BUSY_TEXT)
            return
        }
        val prep = Preparation(kind, trackedSelectionId, liveGeneration)
        preparation = prep
        preparingBytes = 0L
        preparingTotalBytes = null
        publish()
        prep.job = scope.launch { runPreparation(prep) }
    }

    fun cancelPreparation() {
        control.requireTurn()
        if (isClosed) return
        val current = preparation ?: return
        cancelCurrentPreparation()
        if (clearPreparation(current)) publish()
    }

    fun cast(
        action: CastAction,
        selectionId: Long,
    ) {
        control.requireTurn()
        when (action) {
            CastAction.PLAY -> {
                if (!checkMediaControlReady(selectionId)) return
                playJob?.cancel()
                playJob = null
                val gen = liveGeneration
                launchControl(gen, { it.play { isGenerationLive(gen) } }) { channel ->
                    playState = PLAYING_STATE
                    startPolling(channel)
                }
            }

            CastAction.PAUSE -> {
                if (!checkMediaControlReady(selectionId)) return
                playJob?.cancel()
                playJob = null
                val gen = liveGeneration
                launchControl(gen, { it.pause { isGenerationLive(gen) } }) {
                    playState = PAUSED_STATE
                }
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
        control.requireTurn()
        if (!checkMediaControlReady(selectionId)) return
        val target = millis.coerceAtLeast(0)
        pendingSeekTarget = target
        viewPositionMs = target
        seekDeadlineJob?.cancel()
        val gen = liveGeneration
        seekDeadlineJob =
            scope.launch {
                clock.sleep(SEEK_CONFIRM_WINDOW_MS)
                control.turn {
                    if (pendingSeekTarget == target && liveGeneration == gen) {
                        pendingSeekTarget = null
                        viewPositionMs = lastActualPositionMs
                        publish()
                    }
                }
            }
        publish()
        launchControl(
            generation = gen,
            send = { it.seek(target) { isGenerationLive(gen) } },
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
        control.requireTurn()
        if (isClosed) return
        if (value !in VALID_RATES) {
            notify(INVALID_RATE_TEXT)
            return
        }
        if (!checkMediaControlReady(selectionId)) return
        val gen = liveGeneration
        launchControl(gen, { it.setRate(value) }) { rate = value }
    }

    fun setVolume(
        value: Int,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (isClosed) return
        if (value !in 0..MAX_VOLUME) {
            notify(INVALID_VOLUME_TEXT)
            return
        }
        if (selectionId != trackedSelectionId || controlRoute() == null) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val gen = liveGeneration
        launchControl(gen, { it.setVolume(value) }) { volume = value }
    }

    fun close() {
        control.requireTurn()
        if (isClosed) return
        isClosed = true
        liveGeneration++
        cancelJobsAndPreparation()
        val old = controller
        controller = null
        retireActiveMedia()
        mediaServer.shutdown()
        isActivating = false
        old?.onEvent = null
        old?.onDisconnected = {}
        old?.disconnect()
        publish()
    }

    // ------------------------------------------------------------------ preparation

    private suspend fun runPreparation(prep: Preparation) {
        var committed: StoredMedia? = null
        var coverCommitted: StoredMedia? = null
        try {
            cacheReady.await()
            val source = picker.pick(prep.kind)
            if (source == null || prep.isCancelled || !isPreparationLive(prep)) return
            if (source.totalBytes != null && checkNotNull(source.totalBytes) > MAX_MEDIA_BYTES) {
                notifyAfterTurn(TOO_LARGE_TEXT)
                return
            }
            val stored = copySource(prep, source, MAX_MEDIA_BYTES, publishProgress = true) ?: return
            committed = stored
            val coverSource = source.cover
            if (coverSource != null) {
                coverCommitted = copySource(prep, coverSource, MAX_COVER_BYTES, publishProgress = false)
                if (coverCommitted == null) {
                    deleteCopies(stored, null)
                    committed = null
                    return
                }
            }
            activate(prep, source, stored, coverCommitted, coverSource)
            committed = null
            coverCommitted = null
        } catch (error: CancellationException) {
            deleteCopies(committed, coverCommitted)
            throw error
        } catch (_: Exception) {
            deleteCopies(committed, coverCommitted)
            notifyAfterTurn(PREPARE_FAILED_TEXT)
        } finally {
            control.turn {
                if (clearPreparation(prep)) publish()
            }
        }
    }

    private suspend fun copySource(
        prep: Preparation,
        source: MediaSource,
        budget: Long,
        publishProgress: Boolean,
    ): StoredMedia? =
        source.open().use { input ->
            cache.begin().use { writer ->
                copyStreamToWriter(prep, input, writer, budget, source.totalBytes, publishProgress)
            }
        }

    private suspend fun copyStreamToWriter(
        prep: Preparation,
        input: MediaInput,
        writer: CastCacheWriter,
        budget: Long,
        totalBytes: Long?,
        publishProgress: Boolean,
    ): StoredMedia? {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var copied = 0L
        var count = input.read(buffer, 0, buffer.size)
        while (count >= 0) {
            currentCoroutineContext().ensureActive()
            if (prep.isCancelled || !isPreparationLive(prep)) {
                throw CancellationException("cast preparation cancelled")
            }
            if (count > 0) {
                copied += count
                if (copied > budget) {
                    writer.discard()
                    notifyAfterTurn(if (budget == MAX_COVER_BYTES) COVER_TOO_LARGE_TEXT else TOO_LARGE_TEXT)
                    return null
                }
                writer.write(buffer, 0, count)
                if (publishProgress) reportCopyProgress(prep, copied, totalBytes)
            }
            count = input.read(buffer, 0, buffer.size)
        }
        return writer.commit()
    }

    private fun reportCopyProgress(
        prep: Preparation,
        copied: Long,
        totalBytes: Long?,
    ) {
        control.turn {
            if (preparation === prep) {
                preparingBytes = copied
                preparingTotalBytes = totalBytes
                publish()
            }
        }
    }

    private suspend fun activate(
        prep: Preparation,
        source: MediaSource,
        stored: StoredMedia,
        coverStored: StoredMedia?,
        coverSource: MediaSource?,
    ) {
        val gen = prep.generation
        val channel = acquireActivationChannel(prep, gen)
        if (channel == null) {
            deleteCopies(stored, coverStored)
            return
        }
        val entry = registerForActivation(prep, gen, source, stored, coverStored, coverSource)
        if (entry == null) {
            deleteCopies(stored, coverStored)
            return
        }
        val wireType = wireTypeOf(prep.kind)
        val mediaUrl = mediaServer.urlFor(entry.id)
        val thumbUrl = entry.coverId?.let { mediaServer.urlFor(it) }
        val reply =
            runCatching {
                channel.setMedia(wireType, mediaUrl, source.displayName, thumbUrl) {
                    isGenerationLive(gen) && !prep.isCancelled
                }
            }.getOrDefault(CastController.Reply.UNCERTAIN)
        control.turn {
            isActivating = false
            clearPreparation(prep)
            if (!isGenerationLive(gen)) {
                unregisterAndDeleteAsync(entry)
                publish()
            } else if (settleActivation(entry, reply, source.displayName)) {
                playJob?.cancel()
                val job = scope.launch(start = CoroutineStart.LAZY) { playConfirmed(channel, gen, entry) }
                playJob = job
                job.start()
            }
        }
    }

    private suspend fun acquireActivationChannel(
        prep: Preparation,
        gen: Int,
    ): CastController? {
        val route = liveRoute
        if (route == null || !isPreparationLive(prep)) return null
        val retired =
            control.turn {
                if (activeMedia != null) {
                    playJob?.cancel()
                    playJob = null
                    pollJob?.cancel()
                    pollJob = null
                    controller.also { controller = null }
                } else {
                    null
                }
            }
        retired?.disconnect()
        val channel = buildChannel(route, gen)
        if (channel == null || !isPreparationLive(prep)) {
            if (isGenerationLive(gen)) notifyAfterTurn(CHANNEL_NOT_READY_TEXT)
            return null
        }
        if (!mediaServer.isRunning) {
            notifyAfterTurn(CHANNEL_NOT_READY_TEXT)
            return null
        }
        return channel
    }

    private fun registerForActivation(
        prep: Preparation,
        gen: Int,
        source: MediaSource,
        stored: StoredMedia,
        coverStored: StoredMedia?,
        coverSource: MediaSource?,
    ): ActiveMedia? {
        val wireType = wireTypeOf(prep.kind)
        val entry =
            ActiveMedia(
                id = "$wireType-${UUID.randomUUID()}",
                coverId = coverStored?.let { "cover-${UUID.randomUUID()}" },
                stored = stored,
                coverStored = coverStored,
            )
        val mime = source.mimeType?.takeIf { it.isNotBlank() } ?: MediaHttpServer.mimeOf(source.displayName)
        val coverMime =
            coverSource?.mimeType?.takeIf { it.isNotBlank() }
                ?: MediaHttpServer.mimeOf(coverSource?.displayName.orEmpty())
        val registered =
            control.turn {
                if (!isGenerationLive(gen) || prep.isCancelled || isActivating) {
                    false
                } else {
                    mediaServer.register(entry.id, mime, stored.size) { cache.open(stored.id) }
                    if (coverStored != null && entry.coverId != null) {
                        mediaServer.register(entry.coverId, coverMime, coverStored.size) { cache.open(coverStored.id) }
                    }
                    isActivating = true
                    true
                }
            }
        return if (registered) entry else null
    }

    private fun wireTypeOf(kind: MediaKind): String =
        when (kind) {
            MediaKind.IMAGE -> "image"
            MediaKind.VIDEO -> "video"
            MediaKind.AUDIO -> "audio"
        }

    private fun settleActivation(
        entry: ActiveMedia,
        reply: CastController.Reply,
        displayName: String,
    ): Boolean {
        control.requireTurn()
        val notice: String?
        val accepted: Boolean
        when (reply) {
            CastController.Reply.ACCEPTED -> {
                retireActiveMedia()
                activeMedia = entry
                resetPlaybackState()
                title = displayName
                notice = null
                accepted = true
            }

            CastController.Reply.UNCERTAIN -> {
                retireActiveMedia()
                entry.isUncertain = true
                activeMedia = entry
                notice = UNCERTAIN_MEDIA_TEXT
                accepted = false
            }

            CastController.Reply.NOT_SENT -> {
                unregisterAndDeleteAsync(entry)
                notice = NOT_SENT_TEXT
                accepted = false
            }

            CastController.Reply.REJECTED -> {
                unregisterAndDeleteAsync(entry)
                notice = REJECTED_TEXT
                accepted = false
            }
        }
        notice?.let(notify)
        publish()
        return accepted
    }

    private suspend fun playConfirmed(
        channel: CastController,
        gen: Int,
        entry: ActiveMedia,
    ) {
        val myJob = currentCoroutineContext()[Job]
        controlMutex.withLock {
            if (!isGenerationLive(gen) || playJob !== myJob) return@withLock
            val reply =
                runCatching {
                    channel.play { isGenerationLive(gen) && controller === channel && playJob === myJob }
                }.getOrDefault(CastController.Reply.UNCERTAIN)
            if (reply == CastController.Reply.UNCERTAIN) channel.disconnect()
            control.turn {
                if (playJob !== myJob) return@turn
                playJob = null
                if (!isGenerationLive(gen) || activeMedia !== entry) return@turn
                if (reply == CastController.Reply.ACCEPTED && controller === channel) {
                    playState = PLAYING_STATE
                    startPolling(channel)
                } else {
                    notify(PLAY_UNCONFIRMED_TEXT)
                }
                publish()
            }
        }
    }

    // ------------------------------------------------------------------ channel & controls

    private suspend fun buildChannel(
        route: EffectiveRoute,
        gen: Int,
    ): CastController? =
        connectMutex.withLock {
            if (!isGenerationLive(gen)) return@withLock null
            controller?.takeIf { it.isConnected }?.let { existing ->
                if (!mediaServer.isRunning) startMediaServer(route, gen)
                return@withLock existing
            }
            val candidate = dialFirstPort(route, gen) ?: return@withLock null
            val installed =
                control.turn {
                    if (!isGenerationLive(gen) || !candidate.isConnected) {
                        false
                    } else {
                        controller = candidate
                        true
                    }
                }
            if (!installed) {
                candidate.disconnect()
                return@withLock null
            }
            if (!mediaServer.isRunning) startMediaServer(route, gen)
            val info = runCatching { candidate.serverInfo() }.getOrNull()
            if (info != null) {
                control.turn {
                    if (controller === candidate) {
                        serverInfo = info
                        publish()
                    }
                }
            }
            candidate
        }

    private fun dialFirstPort(
        route: EffectiveRoute,
        gen: Int,
    ): CastController? {
        for (port in candidatePorts(route)) {
            if (!isGenerationLive(gen)) return null
            val candidate = CastController(route.remoteDialHost, port)
            candidate.permitsWrite = { !isClosed && controller === candidate }
            candidate.onEvent = { state, dur, pos, vol, r ->
                control.turn {
                    if (controller === candidate) applyPlaybackUpdate(state, dur, pos, vol, r)
                }
            }
            candidate.onDisconnected = {
                control.turn {
                    if (controller === candidate) {
                        controller = null
                        pollJob?.cancel()
                        pollJob = null
                        publish()
                    }
                }
            }
            if (candidate.connect()) return candidate
        }
        return null
    }

    private fun startMediaServer(
        route: EffectiveRoute,
        gen: Int,
    ): Boolean {
        mediaServer.writeTimeoutMillis = writeTimeoutMillis()
        if (!mediaServer.start(route.localBindHost, route.remoteHost, route.localHost)) return false
        if (!isGenerationLive(gen)) {
            mediaServer.stop()
            return false
        }
        control.turn { publish() }
        return true
    }

    private fun launchControl(
        generation: Int,
        send: (CastController) -> CastController.Reply,
        onFailure: (() -> Unit)? = null,
        onSuccess: (CastController) -> Unit = {},
    ) {
        val route = controlRoute() ?: return
        scope.launch {
            controlMutex.withLock {
                if (!isGenerationLive(generation)) return@withLock
                var channel = acquireControlChannel(route, generation)
                if (channel == null) {
                    reportControlFailure(onFailure)
                    return@withLock
                }
                var reply = runCatching { send(channel) }.getOrDefault(CastController.Reply.UNCERTAIN)
                if (reply == CastController.Reply.NOT_SENT && canHeal && isGenerationLive(generation)) {
                    canHeal = false
                    val rebuilt = buildChannel(route, generation)
                    if (rebuilt != null) {
                        channel = rebuilt
                        reply = runCatching { send(channel) }.getOrDefault(CastController.Reply.UNCERTAIN)
                    }
                }
                if (reply == CastController.Reply.UNCERTAIN) channel.disconnect()
                val settledChannel = channel
                val settledReply = reply
                control.turn {
                    if (!isGenerationLive(generation)) return@turn
                    if (settledReply == CastController.Reply.ACCEPTED && controller === settledChannel) {
                        onSuccess(settledChannel)
                    } else {
                        onFailure?.invoke()
                        notify(CONTROL_UNCONFIRMED_TEXT)
                    }
                    publish()
                }
            }
        }
    }

    private suspend fun acquireControlChannel(
        route: EffectiveRoute,
        gen: Int,
    ): CastController? {
        controller?.takeIf { it.isConnected }?.let { return it }
        if (!canHeal) return null
        canHeal = false
        return buildChannel(route, gen)
    }

    private fun reportControlFailure(onFailure: (() -> Unit)?) {
        control.turn {
            if (!isClosed) {
                onFailure?.invoke()
                notify(CONTROL_UNCONFIRMED_TEXT)
                publish()
            }
        }
    }

    private fun startPolling(channel: CastController) {
        control.requireTurn()
        pollJob?.cancel()
        pollJob =
            scope.launch {
                while (currentCoroutineContext().isActive) {
                    val info = runCatching { channel.playbackInfo() }.getOrNull()
                    val stop =
                        control.turn {
                            if (controller !== channel) {
                                true
                            } else if (info == null) {
                                controller == null
                            } else {
                                applyPlaybackUpdate(
                                    info.state,
                                    info.duration,
                                    info.position,
                                    if (info.volume != 0) info.volume else -1,
                                    info.rate,
                                )
                                info.state in STOP_POLLING_STATES
                            }
                        }
                    if (stop || !channel.isConnected) return@launch
                    clock.sleep(POLL_INTERVAL_MS)
                }
            }
    }

    private fun applyPlaybackUpdate(
        state: String,
        duration: Long,
        position: Long,
        eventVolume: Int,
        eventRate: Int,
    ) {
        control.requireTurn()
        if (state.isNotBlank()) playState = state
        if (duration > 0) durationMs = duration
        if (eventVolume >= 0) volume = eventVolume
        if (eventRate > 0) rate = eventRate
        lastActualPositionMs = position
        val target = pendingSeekTarget
        if (target == null) {
            viewPositionMs = position
        } else if (abs(position - target) <= SEEK_CONFIRM_TOLERANCE_MS) {
            pendingSeekTarget = null
            seekDeadlineJob?.cancel()
            seekDeadlineJob = null
            viewPositionMs = position
        }
        if (state == COMPLETED_STATE) retireActiveMedia()
        if (state in STOP_POLLING_STATES) {
            pollJob?.cancel()
            pollJob = null
        }
        publish()
    }

    private fun stop(selectionId: Long) {
        control.requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId) {
            notify(STALE_TEXT)
            return
        }
        liveGeneration++
        val gen = liveGeneration
        playJob?.cancel()
        playJob = null
        pollJob?.cancel()
        pollJob = null
        seekDeadlineJob?.cancel()
        seekDeadlineJob = null
        val wasActivating = isActivating
        val hadMedia = activeMedia != null || wasActivating
        isActivating = false
        retireActiveMedia()
        resetPlaybackState()
        publish()
        if (wasActivating) {
            val old = controller
            controller = null
            if (old != null) scope.launch { old.disconnect() }
        } else {
            val channel = controller
            if (channel != null) {
                scope.launch {
                    val reply = runCatching { channel.stop() }.getOrDefault(CastController.Reply.UNCERTAIN)
                    if (reply == CastController.Reply.UNCERTAIN) channel.disconnect()
                    if (reply != CastController.Reply.ACCEPTED && isGenerationLive(gen)) {
                        notifyAfterTurn(STOP_UNCONFIRMED_TEXT)
                    }
                }
            } else if (hadMedia) {
                notify(STOP_UNCONFIRMED_TEXT)
            }
        }
    }

    private fun checkMediaControlReady(selectionId: Long): Boolean {
        control.requireTurn()
        if (isClosed) return false
        val error =
            when {
                selectionId != trackedSelectionId -> STALE_TEXT
                controlRoute() == null -> UNAVAILABLE_TEXT
                preparation != null -> BUSY_TEXT
                activeMedia?.isUncertain == true -> UNCERTAIN_BUSY_TEXT
                activeMedia == null -> NO_MEDIA_TEXT
                else -> null
            }
        if (error != null) notify(error)
        return error == null
    }

    // ------------------------------------------------------------------ helpers

    private fun retireActiveMedia() {
        val current = activeMedia ?: return
        activeMedia = null
        unregisterAndDeleteAsync(current)
    }

    private fun unregisterAndDeleteAsync(entry: ActiveMedia) {
        mediaServer.unregister(entry.id) { scope.launch { deleteCopies(entry.stored, null) } }
        val coverId = entry.coverId
        if (coverId != null) {
            mediaServer.unregister(coverId) { scope.launch { deleteCopies(null, entry.coverStored) } }
        } else if (entry.coverStored != null) {
            scope.launch { deleteCopies(null, entry.coverStored) }
        }
    }

    private fun deleteCopies(
        stored: StoredMedia?,
        coverStored: StoredMedia?,
    ) {
        listOfNotNull(stored?.id, coverStored?.id).forEach { id ->
            val deleted = runCatching { cache.delete(id) }.getOrDefault(false)
            if (!deleted && deleteFailureNotified.compareAndSet(false, true)) {
                notifyAfterTurn(CACHE_DELETE_FAILED_TEXT)
            }
        }
    }

    private fun cancelJobsAndPreparation() {
        playJob?.cancel()
        playJob = null
        pollJob?.cancel()
        pollJob = null
        seekDeadlineJob?.cancel()
        seekDeadlineJob = null
        buildJob?.cancel()
        buildJob = null
        cancelCurrentPreparation()
        preparation = null
        preparingBytes = null
        preparingTotalBytes = null
    }

    private fun clearPreparation(prep: Preparation): Boolean {
        if (preparation !== prep) return false
        preparation = null
        preparingBytes = null
        preparingTotalBytes = null
        return true
    }

    private fun cancelCurrentPreparation() {
        val current = preparation ?: return
        current.isCancelled = true
        current.job?.cancel()
        picker.cancelPick()
    }

    private fun resetPlaybackState() {
        title = null
        playState = null
        pendingSeekTarget = null
        viewPositionMs = 0L
        lastActualPositionMs = 0L
        durationMs = 0L
        rate = 1
        canHeal = true
    }

    private fun candidatePorts(route: EffectiveRoute): List<Int> {
        val override = ports.castPortFor(route.targetIp) ?: ports.castPort
        return when {
            override != null && override in 1..65535 -> listOf(override)
            route.projectionPort in 1..65535 -> listOf(route.projectionPort)
            else -> listOf(FALLBACK_PORT_1, FALLBACK_PORT_2)
        }
    }

    private fun isGenerationLive(gen: Int): Boolean = !isClosed && liveGeneration == gen

    private fun isPreparationLive(prep: Preparation): Boolean =
        isGenerationLive(prep.generation) && prep.selectionId == trackedSelectionId

    private fun controlRoute(): EffectiveRoute? = liveRoute ?: lastRoute

    private fun sameEndpoint(
        a: EffectiveRoute,
        b: EffectiveRoute,
    ): Boolean =
        a.targetIp == b.targetIp &&
            a.localHost == b.localHost &&
            a.remoteHost == b.remoteHost &&
            a.localBindHost == b.localBindHost &&
            a.remoteDialHost == b.remoteDialHost &&
            a.isIpv6 == b.isIpv6 &&
            a.projectionPort == b.projectionPort

    private fun notifyAfterTurn(text: String) {
        control.turn { if (!isClosed) notify(text) }
    }

    private fun publish() {
        control.requireTurn()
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

    private companion object {
        const val FALLBACK_PORT_1 = 13520
        const val FALLBACK_PORT_2 = 13521
        const val COPY_BUFFER_SIZE = 64 * 1024
        const val MAX_MEDIA_BYTES = 1024L * 1024L * 1024L
        const val MAX_COVER_BYTES = 16L * 1024L * 1024L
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
