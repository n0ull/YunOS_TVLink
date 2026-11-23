package app.tvlink.cast

import app.tvlink.connection.SelectedTarget
import app.tvlink.device.SelectionSnapshot
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 投屏功能状态持有者：控制通道（CastController）+ 内嵌媒体服务器 + 播放快照。
 * 生命周期由 AppViewModel 托管（scope 即其 viewModelScope，destroy 经 onCleared 链调用）。
 */
@Suppress("LargeClass") // 投屏控制通道与媒体资源在换台和关闭时需要一起撤销。
class CastFeature(
    parent: CoroutineScope,
    private val permitsTarget: (Long) -> Boolean = { true },
    private val permitsVisit: (Long) -> Boolean = { true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mediaHost: () -> String? = { null },
    private val showNotice: (String) -> Unit,
) {
    private val owner = SupervisorJob(parent.coroutineContext.job)
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val isClosed = AtomicBoolean()
    private val preparing = AtomicBoolean()
    private val controlling = AtomicBoolean()
    private val isStopping = AtomicBoolean()
    private val mediaGeneration = AtomicInteger()
    val picker = CastPicker({ allows(it.selectionId) && permitsVisit(it.visitId) }, ::receivePick, scope)

    private class Preparation(
        val media: PreparedCastMedia,
        val type: String,
        val selectionId: Long,
        val visitId: Long?,
    ) {
        val id = "$type-${UUID.randomUUID()}"
        val coverId = "cover-${UUID.randomUUID()}"
        var isRegistered = false
        val isReleased: Boolean get() = media.isReleased
    }

    companion object {
        /** 投屏控制端口兜底候选（ddh/mDNS 均未提供时按序尝试）。
         *  原 App 默认 13520；本 TV 固件实际监听 13521（ddh 实证）。
         *  不同固件端口可能不同，兜底时两个都试，避免写死单一端口。 */
        private val CAST_FALLBACK_PORTS = intArrayOf(CastController.DEFAULT_PORT, 13521)

        private const val AWAIT_CHANNEL_TIMEOUT_MS = 15_000L
        private const val AWAIT_POLL_MS = 200L
    }

    private val stateValue = MutableStateFlow(CastState())
    val state: StateFlow<CastState> = stateValue

    private val mediaServer = MediaHttpServer()

    @Volatile
    private var controller: CastController? = null

    @Volatile
    private var candidate: CastController? = null

    // 保护媒体服务地址、注册与内容包容量；严禁跨建连或网络请求持锁。
    private val mediaLock = Any()
    private var mediaSelectionId: Long? = null
    private var configured: Preparation? = null
    private var activating: Preparation? = null

    @Volatile
    private var uncertain: Preparation? = null
    private val retired = mutableListOf<Preparation>()

    /** 控制通道重建单飞，不阻塞选媒预留。 */
    private val connectMutex = Mutex()

    // 序列化意图接纳与控制通道发布，Socket 和供片 I/O 在锁外执行；加锁顺序 connectMutex -> mediaLock -> intentLock。
    private val intentLock = Any()
    private var observedSelectionId = 0L
    private val generation = AtomicInteger(0)

    /** 有在途建连标志：file() 据此等待建连完成，而非立即判“投屏通道未就绪”。 */
    @Volatile
    private var isConnecting = false

    /** 最近一次建连目标：通道死亡(TV 杀会话/半开)时 file() 自愈重建用。 */
    @Volatile
    private var lastTarget: SelectedTarget? = null

    /** Test fixture that pauses after a successful TCP connect, immediately before controller publication. */
    internal var beforeControllerPublication: () -> Unit = { }

    /** 控制通道存活。 */
    val isChannelAlive: Boolean
        get() = controller?.state == CastController.State.CONNECTED
    internal val isPreparing: Boolean
        get() = preparing.get()

    /** Reconciles Cast with the selected target without coupling it to IDC reconnects. */
    fun onSelectionChanged(snapshot: SelectionSnapshot) {
        val target = snapshot.target?.let { SelectedTarget(snapshot.selectionId, it) }
        val oldCandidate: CastController?
        val oldController: CastController?
        val gen =
            synchronized(intentLock) {
                if (isClosed.get() || snapshot.selectionId < observedSelectionId) return
                if (target != null && (!permitsTarget(target.selectionId) || hasCurrentEndpoint(target))) return

                val isSelectionRetired = snapshot.selectionId != observedSelectionId || target == null
                oldCandidate = if (isSelectionRetired) candidate else null
                oldController = if (isSelectionRetired) controller else null
                if (isSelectionRetired) stateValue.update { it.copy(ui = CastUiState.Unavailable) }
                observedSelectionId = snapshot.selectionId
                recordIntent(target)
            }

        oldCandidate?.disconnect()
        oldController?.disconnect()
        if (target == null) clearDisconnected(gen) else connect(gen, target)
    }

    /** Foreground recovery is explicit; IDC/IB progress does not schedule Cast retries. */
    fun ensureAlive(snapshot: SelectionSnapshot) {
        val target = snapshot.target ?: return
        recover(SelectedTarget(snapshot.selectionId, target))
    }

    private fun hasCurrentEndpoint(target: SelectedTarget): Boolean {
        val current = lastTarget ?: return false
        return current.selectionId == target.selectionId &&
            current.description.ip == target.description.ip &&
            current.description.projectionPort == target.description.projectionPort
    }

    private fun recover(target: SelectedTarget) {
        val gen =
            synchronized(intentLock) {
                if (isChannelAlive || isConnecting || !hasCurrentEndpoint(target)) return
                if (!allows(target.selectionId)) return
                recordIntent(target)
            }
        connect(gen, target)
    }

    private fun recordIntent(target: SelectedTarget?): Int {
        val gen = generation.incrementAndGet()
        lastTarget = target
        isConnecting = target != null
        return gen
    }

    private fun clearDisconnected(gen: Int) {
        scope.launch(ioDispatcher) {
            connectMutex.withLock {
                if (generation.get() != gen) return@withLock // 之后已有新建连意图，清理由其接管
                stateValue.update { it.copy(serverInfo = null) }
                flushMedia()
                retireController()
            }
        }
    }

    fun destroy() {
        val (oldCandidate, oldController) =
            synchronized(intentLock) {
                if (!isClosed.compareAndSet(false, true)) return
                recordIntent(null)
                candidate to controller
            }
        picker.close()
        scope.cancel()
        oldCandidate?.disconnect()
        oldController?.disconnect()
        mediaServer.stop()
    }

    suspend fun awaitStopped() {
        owner.join()
        picker.awaitPreparation()
        candidate?.disconnect()
        candidate?.awaitStopped()
        retireController()
        flushMedia()
        mediaServer.awaitStopped()
        check(!picker.hasCacheReleaseFailure) { "Cast cache release failed" }
    }

    private suspend fun retireController() {
        val old = synchronized(intentLock) { controller.also { controller = null } }
        old?.disconnect()
        old?.awaitStopped()
    }

    /**
     * 投屏控制通道建立。先断旧通道再建新——2026-07-25 真机实证:重复建连
     * 不断旧通道会残留双控制会话,TV 侧会话归属错乱致播放/暂停/退出/音量全部失效。
     *
     * port=0 时（ddh/mDNS 均未提供）依次尝试 CAST_FALLBACK_PORTS；
     * 原 App 默认 13520，本 TV 固件实际监听 13521（ddh 实证），不同固件可能不同。
     */
    private fun connect(
        gen: Int,
        target: SelectedTarget,
    ) {
        scope.launch(ioDispatcher) {
            val built = runConnect(gen, target)
            publishServerInfo(built, gen, target.selectionId)
        }
    }

    private suspend fun runConnect(
        gen: Int,
        target: SelectedTarget,
    ): CastController? =
        connectMutex.withLock {
            try {
                buildAndInstall(gen, target)
            } finally {
                candidate?.disconnect()
                synchronized(intentLock) {
                    if (generation.get() == gen) isConnecting = false
                }
            }
        }

    /** 锁内完成「断旧 → 尝试候选端口 → 装回或清理」，返回装回的通道（未装回为 null）。 */
    private suspend fun buildAndInstall(
        gen: Int,
        target: SelectedTarget,
    ): CastController? {
        val selectionId = target.selectionId
        // 等锁期间已出现更新意图（断开/另一次建连）：直接退出——
        // 无条件断旧会杀掉新 connect 刚建好的通道（M4）
        if (isSuperseded(gen, selectionId)) return null
        val hasStaleMedia =
            synchronized(mediaLock) { mediaSelectionId != selectionId || mediaServer.baseUrl.isEmpty() }
        if (hasStaleMedia) flushMedia()
        retireController()
        val connected = tryConnectCandidates(gen, target)
        if (connected != null) {
            beforeControllerPublication()
            if (!isSuperseded(gen, selectionId)) {
                prepareMediaServer(target.description.ip, selectionId)
                if (installController(connected, gen, selectionId)) return connected
            }
        }
        discardFailedAttempt(connected, selectionId)
        return null
    }

    private suspend fun tryConnectCandidates(
        gen: Int,
        target: SelectedTarget,
    ): CastController? {
        val endpoint = target.description
        val ports = if (endpoint.projectionPort != 0) intArrayOf(endpoint.projectionPort) else CAST_FALLBACK_PORTS
        for (port in ports) {
            val trial = CastController(endpoint.ip, port)
            trial.permitsWrite = { !isSuperseded(gen, target.selectionId) }
            wireEvents(trial, gen, target.selectionId)
            synchronized(intentLock) {
                if (isSuperseded(gen, target.selectionId)) return null
                candidate = trial
            }
            if (trial.permitsWrite() && trial.connect()) return trial
            trial.disconnect()
            trial.awaitStopped()
            candidate = null
        }
        return null
    }

    private fun installController(
        cc: CastController,
        gen: Int,
        selectionId: Long,
    ): Boolean =
        synchronized(intentLock) {
            if (isSuperseded(gen, selectionId)) return false
            controller = cc
            candidate = null
            // 重建保留旧快照：重连时 TV 可能仍在播放，标题和进度由轮询随后校准。
            stateValue.update { state ->
                val retainedStatus = (state.ui as? CastUiState.Ready)?.status ?: CastStatus()
                state.copy(ui = CastUiState.Ready(retainedStatus))
            }
            true
        }

    /**
     * 建连失败，或建连期间发生显式断开/更新建连（世代已变）——放弃装回。
     * 已有 configured/uncertain 媒体且目标仍允许时保留媒体服务；否则停掉，
     * 避免旧 registry 持续运行且陈旧 mediaServerUrl 绕过 file() 的 isEmpty() 守卫。
     */
    private suspend fun discardFailedAttempt(
        cc: CastController?,
        expectedSelectionId: Long,
    ) {
        cc?.disconnect()
        cc?.awaitStopped()
        synchronized(intentLock) {
            candidate = null
            stateValue.update { it.copy(ui = CastUiState.Unavailable, serverInfo = null) }
        }
        val hasRetainedMedia = synchronized(mediaLock) { configured != null || uncertain != null }
        if (!allows(expectedSelectionId) || !hasRetainedMedia) flushMedia()
    }

    private fun isSuperseded(
        gen: Int,
        expectedSelectionId: Long,
    ): Boolean = generation.get() != gen || !allows(expectedSelectionId)

    /** serverInfo 是同步 HTTP 请求（秒级）——移出锁外，并发建连尝试不被其阻塞。 */
    private fun publishServerInfo(
        built: CastController?,
        gen: Int,
        selectionId: Long,
    ) {
        if (built == null) return
        val info = built.serverInfo()
        synchronized(intentLock) {
            if (controller === built && !isSuperseded(gen, selectionId)) {
                stateValue.update { it.copy(serverInfo = info) }
            }
        }
    }

    private fun wireEvents(
        cc: CastController,
        gen: Int,
        selectionId: Long,
    ) {
        cc.onEvent = { st, dur, pos, vol, rate ->
            synchronized(intentLock) {
                if (controller !== cc || isSuperseded(gen, selectionId)) return@synchronized
                updateStatus { s ->
                    s.copy(
                        playState = st,
                        duration = if (dur > 0) dur else s.duration,
                        position = pos,
                        volume = if (vol >= 0) vol else s.volume,
                        rate = if (rate > 0) rate else s.rate,
                    )
                }
            }
        }
    }

    private fun prepareMediaServer(
        tvIp: String,
        selectionId: Long,
    ) {
        val hasActiveServer =
            synchronized(mediaLock) {
                mediaSelectionId == selectionId &&
                    mediaServer.baseUrl.isNotEmpty()
            }
        if (hasActiveServer) return
        val localIp = mediaHost()
        if (!allows(selectionId)) return
        synchronized(mediaLock) {
            if (!allows(selectionId)) {
                flushMediaLocked()
                return
            }
            val isStarted =
                localIp != null &&
                    mediaServer.start(localIp, allowedClientIp = tvIp) { allows(selectionId) }
            // A bind that raced with revocation must settle before a cancellable controller wait.
            if (isStarted && allows(selectionId)) {
                mediaSelectionId = selectionId
                stateValue.update { it.copy(mediaServerUrl = mediaServer.baseUrl) }
            } else {
                flushMediaLocked()
            }
        }
    }

    private fun flushMedia() {
        synchronized(mediaLock) { flushMediaLocked() }
    }

    private fun flushMediaLocked() {
        mediaServer.stop()
        mediaSelectionId = null
        stateValue.update { it.copy(mediaServerUrl = "") }
        configured?.let(retired::add)
        activating?.let(retired::add)
        uncertain?.let(retired::add)
        configured = null
        activating = null
        uncertain = null
        retired.removeAll { it.isReleased }
    }

    private fun retire(operation: Preparation) {
        mediaServer.unregister(operation.id)
        mediaServer.unregister(operation.coverId)
        if (!operation.isReleased && operation !in retired) retired.add(operation)
    }

    /** 等待在途建连完成并返回 CONNECTED 通道；无在途建连且无活通道时立即返回 null（不空等）。
     *  死通道(DISCONNECTED)不算数——照常返回会让 setMedia 必败(用户真机音频投屏回归)。 */
    private suspend fun awaitChannel(operation: Preparation): CastController? {
        // 上限覆盖兜底端口依次尝试（13520 超时 → 13521）的最坏耗时
        var waited = 0L
        while (waited <= AWAIT_CHANNEL_TIMEOUT_MS) {
            if (!allowsPreparation(operation.selectionId, operation.visitId)) return null
            controller?.takeIf { it.state == CastController.State.CONNECTED }?.let { return it }
            if (!isConnecting) return null
            delay(AWAIT_POLL_MS)
            waited += AWAIT_POLL_MS
        }
        return null
    }

    /** 通道死亡时按最近目标重建一次（TV 杀会话/半开自愈）；返回新通道或 null。 */
    private suspend fun healChannel(operation: Preparation): CastController? {
        if (!allowsPreparation(operation.selectionId, operation.visitId)) return null
        val target = lastTarget ?: return null
        if (target.selectionId != operation.selectionId) return null
        recover(target)
        return awaitChannel(operation)
    }

    /** 仅在 Ready 时更新投屏快照（Unavailable 无通道，丢弃事件）。 */
    private fun updateStatus(block: (CastStatus) -> CastStatus) {
        stateValue.update { state ->
            val ready = state.ui as? CastUiState.Ready ?: return@update state
            state.copy(ui = ready.copy(status = block(ready.status)))
        }
    }

    private fun allows(expectedSelectionId: Long) =
        !isClosed.get() &&
            lastTarget?.selectionId == expectedSelectionId &&
            permitsTarget(expectedSelectionId)

    private fun allowsPreparation(
        selectionId: Long,
        visitId: Long?,
    ): Boolean = allows(selectionId) && (visitId == null || permitsVisit(visitId))

    fun pick(
        kind: CastPicker.Kind,
        selectionId: Long,
        visitId: Long,
    ) {
        if (!allowsPreparation(selectionId, visitId)) {
            showNotice("投屏页面或设备已变化")
            return
        }
        if (!reservePick(kind, selectionId, visitId)) showNotice("投屏繁忙，请结算上一项媒体后重试")
    }

    private fun reservePick(
        kind: CastPicker.Kind,
        selectionId: Long,
        visitId: Long,
    ): Boolean =
        synchronized(mediaLock) {
            !preparing.get() &&
                hasContentCapacityLocked() &&
                picker.queue(selectionId, visitId, kind)
        }

    private fun hasContentCapacityLocked(): Boolean {
        retired.removeAll { it.isReleased }
        val retained = retired.size + if (configured == null) 0 else 1
        return uncertain == null && activating == null && retained < 2
    }

    private fun receivePick(
        request: CastPicker.Request,
        media: PreparedCastMedia?,
        isFailure: Boolean,
    ) {
        if (!allowsPreparation(request.selectionId, request.visitId)) {
            media?.close()
            return
        }
        if (media != null) {
            file(media, request.kind.wireName, request.selectionId, request.visitId)
        } else if (isFailure) {
            showNotice("无法准备所选媒体")
        }
    }

    internal fun file(
        media: PreparedCastMedia,
        type: String,
        expectedSelectionId: Long,
        visitId: Long? = null,
    ) {
        if (!allowsPreparation(expectedSelectionId, visitId) || !media.file.isFile) {
            media.close()
            showNotice("投屏通道未就绪或设备已变化")
            return
        }
        if (!preparing.compareAndSet(false, true)) {
            media.close()
            showNotice("上一项媒体仍在准备")
            return
        }
        val operation = Preparation(media, type, expectedSelectionId, visitId)
        val revision = mediaGeneration.get()
        val task = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { castFile(operation, revision) }
        task.invokeOnCompletion {
            if (!operation.isRegistered) media.close()
            preparing.set(false)
        }
        task.start()
    }

    private suspend fun castFile(
        operation: Preparation,
        previousRevision: Int,
    ) {
        val cc = awaitChannel(operation) ?: healChannel(operation)
        if (!allowsPreparation(operation.selectionId, operation.visitId)) return
        if (cc == null) {
            if (allows(operation.selectionId)) showNotice("投屏通道未就绪，请稍后重试")
            return
        }
        val request = register(operation, cc, previousRevision) ?: return
        val canUseMedia = { mediaGeneration.get() == request.revision }
        val reply =
            cc.setMediaResult(operation.type, request.url, operation.media.title, request.thumbnail) {
                canUseMedia()
            }
        if (settle(operation, reply) && !cc.play(canUseMedia) && allows(operation.selectionId)) {
            showNotice("媒体已配置，播放结果未确认")
        }
    }

    private data class Activation(
        val revision: Int,
        val url: String,
        val thumbnail: String?,
    )

    private fun register(
        operation: Preparation,
        cc: CastController,
        previousRevision: Int,
    ): Activation? {
        var rejectionNotice: String? = null
        val activation =
            synchronized(mediaLock) {
                if (!allowsPreparation(operation.selectionId, operation.visitId) || controller !== cc) {
                    return@synchronized null
                }
                if (mediaGeneration.get() != previousRevision) return@synchronized null
                if (stateValue.value.mediaServerUrl.isEmpty()) {
                    rejectionNotice = "媒体服务未就绪"
                    return@synchronized null
                }
                if (!hasContentCapacityLocked()) {
                    rejectionNotice = "媒体资源尚未结算，请先退出投屏或稍后重试"
                    return@synchronized null
                }
                val revision = mediaGeneration.incrementAndGet()
                mediaServer.register(operation.id, operation.media)
                val thumbnail =
                    operation.media.cover?.let { cover ->
                        mediaServer.register(operation.coverId, cover)
                        mediaServer.urlFor(operation.coverId)
                    }
                operation.isRegistered = true
                activating = operation
                Activation(revision, mediaServer.urlFor(operation.id), thumbnail)
            }
        rejectionNotice?.let(showNotice)
        return activation
    }

    private fun settle(
        operation: Preparation,
        reply: CastController.MediaReply,
    ): Boolean {
        var noticeMessage: String? = null
        val isAccepted =
            synchronized(mediaLock) {
                if (activating !== operation) return@synchronized false
                activating = null
                if (!allows(operation.selectionId)) {
                    retire(operation)
                    return@synchronized false
                }
                when (reply) {
                    CastController.MediaReply.ACCEPTED -> {
                        configured?.let(::retire)
                        configured = operation
                        updateStatus { it.copy(title = operation.media.title) }
                        true
                    }

                    CastController.MediaReply.UNKNOWN -> {
                        uncertain = operation
                        noticeMessage = "投屏结果未确认，可以退出投屏后重新选择"
                        false
                    }

                    CastController.MediaReply.NOT_SENT, CastController.MediaReply.REJECTED -> {
                        retire(operation)
                        noticeMessage =
                            if (reply == CastController.MediaReply.NOT_SENT) "媒体指令未写出" else "设备拒绝这项媒体"
                        false
                    }
                }
            }
        noticeMessage?.let(showNotice)
        return isAccepted
    }

    private fun control(
        target: Long,
        isMediaScoped: Boolean = true,
        action: (CastController, () -> Boolean) -> Boolean,
    ) {
        if (!allows(target)) return
        val current = controller
        if (current?.state != CastController.State.CONNECTED) {
            showNotice("投屏通道未就绪")
            return
        }
        val media = mediaGeneration.get()
        val canSend = {
            val isGenerationCurrent = isMediaScoped && mediaGeneration.get() == media
            val isMediaSettled = !preparing.get() && uncertain == null
            !isMediaScoped || (isGenerationCurrent && isMediaSettled)
        }
        runControl {
            if (!allows(target) || controller !== current) return@runControl
            if (!canSend()) {
                showNotice("媒体正在切换或状态未确认")
                return@runControl
            }
            if (!action(current, canSend) && allows(target)) showNotice("投屏控制结果未确认")
        }
    }

    fun seek(
        ms: Long,
        target: Long,
    ) = control(target) { cc, canSend -> cc.seek(ms, canSend) }

    fun play(target: Long) = control(target) { cc, canSend -> cc.play(canSend) }

    fun pause(target: Long) = control(target) { cc, canSend -> cc.pause(canSend) }

    fun stop(target: Long) {
        if (!allows(target)) return
        if (!isStopping.compareAndSet(false, true)) {
            showNotice("正在退出投屏")
            return
        }
        val task =
            scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                val (current, isActivating) =
                    synchronized(mediaLock) {
                        if (!allows(target)) return@launch
                        mediaGeneration.incrementAndGet()
                        val isPendingActivation = activating != null
                        configured?.let(::retire)
                        activating?.let(::retire)
                        uncertain?.let(::retire)
                        configured = null
                        activating = null
                        uncertain = null
                        updateStatus { CastStatus(volume = it.volume) }
                        controller to isPendingActivation
                    }
                if (isActivating) {
                    current?.disconnect()
                    if (allows(target)) showNotice("本地供片已结束，电视停止结果未确认")
                } else if (current?.stop() != true && allows(target)) {
                    showNotice("本地供片已结束，电视停止结果未确认")
                }
            }
        task.invokeOnCompletion { isStopping.set(false) }
        task.start()
    }

    private fun runControl(action: suspend () -> Unit) {
        if (!controlling.compareAndSet(false, true)) {
            showNotice("上一条投屏操作尚未结算")
            return
        }
        val task = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { action() }
        task.invokeOnCompletion { controlling.set(false) }
        task.start()
    }

    /** 调 TV 音量并乐观更新本地值(轮询随后校准)。 */
    fun volumeTo(
        v: Int,
        target: Long,
    ) {
        if (!allows(target)) return
        control(target, isMediaScoped = false) { cc, _ ->
            cc.volume(v).also { accepted -> if (accepted && allows(target)) updateStatus { it.copy(volume = v) } }
        }
    }

    /** 播放倍速（POST /rate）：乐观更新本地值，轮询随后校准（与音量同模式）。 */
    fun rateTo(
        r: Int,
        target: Long,
    ) {
        if (!allows(target)) return
        control(target) { cc, canSend ->
            cc.rate(r, canSend).also { accepted ->
                if (accepted && allows(target) && canSend()) updateStatus { it.copy(rate = r) }
            }
        }
    }
}
