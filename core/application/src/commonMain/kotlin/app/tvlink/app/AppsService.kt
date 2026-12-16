package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import app.tvlink.protocol.IpLiterals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class UrlAuthority(
    val scheme: String?,
    val host: String?,
    val port: Int,
    val hasUserInfo: Boolean,
)

/**
 * Owns S12 RPM application management: wake -> system info -> paginated list, at most 8
 * concurrent side-effect operations, 30 s uninstall confirmation, and install dialog state.
 */
@Suppress("LongParameterList", "LargeClass")
internal class AppsService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
    private val parseUrl: (String) -> UrlAuthority?,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeFrame: (
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ) -> IdcFrameAdmission,
    private val writeModule: (module: IdcModuleRef, payload: ByteArray) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class PendingOperation(
        val id: Long,
        val kind: AppsOperationKind,
        val packageName: String,
        val module: IdcModuleRef,
        val wireRequestId: Int,
        var stage: AppsStage = AppsStage.SENDING,
        var handle: IdcFrameWriterHandle? = null,
        var deadlineJob: Job? = null,
    ) {
        fun public(): AppsOperation = AppsOperation(kind, packageName, stage)
    }

    private class PendingSystem(
        val module: IdcModuleRef,
        val wireRequestId: Int,
        val handle: IdcFrameWriterHandle,
        var deadlineJob: Job? = null,
    )

    private class ListState(
        val module: IdcModuleRef,
        val wireRequestId: Int,
        val handle: IdcFrameWriterHandle,
        var deadlineJob: Job? = null,
        val accumulated: LinkedHashMap<String, TvApp> = linkedMapOf(),
        var hasFinished: Boolean = false,
        var hasInterrupted: Boolean = false,
    )

    private class PendingConfirmation(
        val id: Long,
        val packageName: String,
        val module: IdcModuleRef,
        val selectionId: Long,
        val idcSessionId: Long,
        val deadlineMillis: Long,
        var job: Job? = null,
    )

    var view: AppsView = AppsView()
        private set

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var isPageOpen = false
    private var module: IdcModuleRef? = null
    private var readyModule: IdcModuleRef? = null
    private var isUnsupported = false
    private var hasSentWake = false
    private var wakeDeadlineJob: Job? = null
    private var wakeHandle: IdcFrameWriterHandle? = null
    private var pendingSystem: PendingSystem? = null
    private var listState: ListState? = null
    private var needsInitialList = false
    private var systemInfoFailed = false
    private var appsList: List<TvApp> = emptyList()

    private val pendingOps = linkedMapOf<Long, PendingOperation>()
    private val finishedOps = mutableListOf<AppsOperation>()
    private var nextWireId = 1
    private var nextOperationId = 0L
    private var nextConfirmationId = 0L
    private var confirmation: PendingConfirmation? = null
    private var installDialogOpen = false
    private var installError: String? = null
    private var isClosed = false

    private val subscription =
        observeInboundFiltered(IdcInboundFilter(moduleKey = RpmCodec.MODULE_KEY)) { event -> onInbound(event) }

    // ------------------------------------------------------------------ actions

    fun action(action: AppsAction) {
        control.requireTurn()
        if (isClosed) return
        when (action) {
            is AppsAction.Refresh -> {
                refresh(action.selectionId)
            }

            is AppsAction.Open -> {
                if (rejectStaleSelection(action.selectionId)) return
                startOperation(AppsOperationKind.OPEN, action.packageName, url = null)
            }

            is AppsAction.AskUninstall -> {
                askUninstall(action.packageName, action.selectionId)
            }

            is AppsAction.ConfirmUninstall -> {
                confirmUninstall(action.id)
            }

            is AppsAction.DismissUninstall -> {
                if (confirmation?.id == action.id) {
                    dismissConfirmation()
                    publish()
                }
            }

            AppsAction.Cancel -> {
                cancelAll()
            }
        }
    }

    fun openInstallDialog() {
        control.requireTurn()
        if (isClosed) return
        installDialogOpen = true
        installError = null
        publish()
    }

    fun dismissInstallDialog() {
        control.requireTurn()
        if (isClosed) return
        installDialogOpen = false
        installError = null
        publish()
    }

    fun submitInstall(
        packageName: String,
        url: String,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (isClosed) return
        val error =
            when {
                !isValidPackage(packageName) || !isValidInstallUrl(url) -> INVALID_INSTALL_TEXT
                selectionId != trackedSelectionId -> STALE_TEXT
                !isReadyForOperations() -> readinessReasonText()
                pendingOps.size >= MAX_SLOTS -> BUSY_TEXT
                else -> null
            }
        if (error != null) {
            installDialogOpen = true
            installError = error
            publish()
            return
        }
        installDialogOpen = false
        installError = null
        startOperation(AppsOperationKind.INSTALL, packageName, url = url)
    }

    // ------------------------------------------------------------------ lifecycle

    fun setPageActive(active: Boolean) {
        control.requireTurn()
        if (isClosed) return
        if (active == isPageOpen) {
            if (active) ensureFlow()
            publish()
            return
        }
        isPageOpen = active
        if (active) {
            isUnsupported = false
            needsInitialList = true
            ensureFlow()
        } else {
            leavePageCleanup()
        }
        publish()
    }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
        pageActive: Boolean = isPageOpen,
    ) {
        control.requireTurn()
        if (isClosed) return
        val selectionChanged = selectionId != trackedSelectionId
        val lostIdentity = selectionChanged || idcSessionId != trackedIdcSessionId || (isConnected && !connected)
        val wasPageOpen = isPageOpen
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        isPageOpen = pageActive
        if (lostIdentity) {
            resetForIdentityLoss(selectionChanged)
            if (pageActive) needsInitialList = true
        } else if (wasPageOpen && !pageActive) {
            leavePageCleanup()
        }
        if (pageActive) ensureFlow()
        publish()
    }

    fun close() {
        control.requireTurn()
        if (isClosed) return
        isClosed = true
        subscription.close()
        cancelWakeFlow()
        cancelPendingSystem()
        cancelListLocal()
        pendingOps.values.forEach {
            it.deadlineJob?.cancel()
            it.handle?.revoke()
        }
        pendingOps.clear()
        dismissConfirmation()
        publish()
    }

    // ------------------------------------------------------------------ readiness flow

    private fun readiness(): AppsReadiness {
        val current = module
        return when {
            !isConnected || trackedIdcSessionId == 0L -> AppsReadiness.NO_CONNECTION
            isUnsupported && current == null -> AppsReadiness.UNSUPPORTED
            current == null -> AppsReadiness.WAITING_FOR_MODULE
            readyModule != current -> AppsReadiness.WAITING_FOR_SYSTEM_INFO
            listState != null -> AppsReadiness.LOADING
            else -> AppsReadiness.READY
        }
    }

    private fun isReadyForOperations(): Boolean =
        isConnected && module != null && readyModule == module && listState == null

    private fun readinessReasonText(): String =
        when (readiness()) {
            AppsReadiness.NO_CONNECTION -> UNAVAILABLE_TEXT
            AppsReadiness.WAITING_FOR_MODULE -> WAITING_MODULE_TEXT
            AppsReadiness.WAITING_FOR_SYSTEM_INFO -> WAITING_SYSTEM_TEXT
            AppsReadiness.LOADING -> LOADING_TEXT
            AppsReadiness.UNSUPPORTED -> UNSUPPORTED_TEXT
            AppsReadiness.READY -> NOT_READY_TEXT
        }

    private fun ensureFlow() {
        if (isClosed || !isConnected || trackedIdcSessionId == 0L) return
        if (!hasSentWake && !isUnsupported) startWakeFlow()
        val current = module ?: return
        if (readyModule != current) {
            if (pendingSystem == null) startSystemRequest(current)
            return
        }
        if (needsInitialList && listState == null) {
            needsInitialList = false
            startList(current)
        }
    }

    private fun startWakeFlow() {
        isUnsupported = false
        hasSentWake = true
        val body = IdcCodec.encodeLaunchSthBody(LAUNCH_TYPE_SERVICE, RpmCodec.WAKE_ACTION, "")
        val admission = writeFrame(trackedSelectionId, trackedIdcSessionId, IdcConst.ID_CMD_LAUNCH_STH, body)
        if (admission is IdcFrameAdmission.Accepted) {
            val handle = admission.handle
            wakeHandle = handle
            watchWrite(handle) { if (wakeHandle === handle) wakeHandle = null }
        }
        if (module == null) {
            wakeDeadlineJob =
                scope.launch {
                    clock.sleep(MODULE_TIMEOUT_MS)
                    control.turn {
                        // 离页后旧计时器可能才进入回合，不能清掉下次进入时的新计时器。
                        if (!isActive) return@turn
                        wakeDeadlineJob = null
                        if (module == null && isPageOpen) {
                            isUnsupported = true
                            publish()
                            notify(UNSUPPORTED_TEXT)
                        }
                    }
                }
        }
    }

    private fun startSystemRequest(moduleRef: IdcModuleRef) {
        val wireId = nextWireId++
        val handle =
            when (val admission = writeModule(moduleRef, RpmCodec.systemRequest(wireId))) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    systemInfoFailed = true
                    publish()
                    notify(UNAVAILABLE_TEXT)
                    return
                }
            }
        val pending = PendingSystem(moduleRef, wireId, handle)
        pendingSystem = pending
        systemInfoFailed = false
        watchWrite(handle) { outcome ->
            if (pendingSystem === pending && outcome !is IdcWriteResult.Written) {
                pendingSystem = null
                pending.deadlineJob?.cancel()
                if (outcome != null) systemInfoFailed = true
                publish()
            }
        }
        pending.deadlineJob =
            scope.launch {
                clock.sleep(SYSTEM_TIMEOUT_MS)
                control.turn {
                    if (pendingSystem === pending && !isClosed) {
                        pendingSystem = null
                        pending.handle.revoke()
                        systemInfoFailed = true
                        publish()
                        notify(SYSTEM_TIMEOUT_TEXT)
                    }
                }
            }
    }

    private fun startList(moduleRef: IdcModuleRef) {
        if (listState != null) return
        val wireId = nextWireId++
        val handle =
            when (val admission = writeModule(moduleRef, RpmCodec.listRequest(wireId, PAGE_SIZE))) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    notify(UNAVAILABLE_TEXT)
                    return
                }
            }
        val state = ListState(moduleRef, wireId, handle)
        listState = state
        watchWrite(handle) { outcome ->
            if (listState === state && outcome !is IdcWriteResult.Written) {
                finishListFailed(state, LIST_UNCONFIRMED_TEXT)
            }
        }
        state.deadlineJob =
            scope.launch {
                clock.sleep(LIST_TIMEOUT_MS)
                control.turn {
                    if (listState === state && !isClosed) finishListFailed(state, LIST_TIMEOUT_TEXT)
                }
            }
    }

    private fun finishListSuccess(state: ListState) {
        if (listState !== state) return
        listState = null
        state.deadlineJob?.cancel()
        appsList =
            state.accumulated.values
                .map { app -> app.copy(name = app.name.ifBlank { app.packageName }) }
                .sortedBy { it.name }
        publish()
    }

    private fun finishListFailed(
        state: ListState,
        noticeText: String,
    ) {
        if (listState !== state) return
        listState = null
        state.deadlineJob?.cancel()
        state.handle.revoke()
        publish()
        notify(noticeText)
    }

    private fun refresh(selectionId: Long) {
        if (rejectStaleSelection(selectionId)) return
        if (!isConnected || trackedIdcSessionId == 0L) {
            notify(UNAVAILABLE_TEXT)
            publish()
            return
        }
        val current = module
        if (current == null || readyModule != current) {
            needsInitialList = true
            isUnsupported = false
            ensureFlow()
            publish()
            return
        }
        if (listState != null) {
            notify(LIST_BUSY_TEXT)
            publish()
            return
        }
        needsInitialList = false
        startList(current)
        publish()
    }

    // ------------------------------------------------------------------ operations

    private fun startOperation(
        kind: AppsOperationKind,
        packageName: String,
        url: String?,
    ) {
        if (!isValidPackage(packageName)) {
            publish()
            notify(INVALID_PACKAGE_TEXT)
            return
        }
        val current = module
        if (!isReadyForOperations() || current == null) {
            publish()
            notify(readinessReasonText())
            return
        }
        if (pendingOps.size >= MAX_SLOTS) {
            publish()
            notify(BUSY_TEXT)
            return
        }
        val wireId = nextWireId++
        val op = PendingOperation(++nextOperationId, kind, packageName, current, wireId)
        pendingOps[op.id] = op
        when (val admission = writeModule(current, RpmCodec.operationRequest(kind, wireId, packageName, url))) {
            is IdcFrameAdmission.Accepted -> {
                val handle = admission.handle
                op.handle = handle
                watchWrite(handle) { outcome ->
                    if (pendingOps[op.id] === op) {
                        when (outcome) {
                            is IdcWriteResult.Written -> op.stage = AppsStage.SENT
                            is IdcWriteResult.NotWritten -> finishOperation(op, AppsStage.NOT_WRITTEN)
                            is IdcWriteResult.Uncertain -> finishOperation(op, AppsStage.UNCONFIRMED)
                            null -> Unit
                        }
                        publish()
                    }
                }
                op.deadlineJob =
                    scope.launch {
                        clock.sleep(OPERATION_TIMEOUT_MS)
                        control.turn {
                            if (pendingOps[op.id] === op && !isClosed) {
                                finishOperation(op, AppsStage.UNCONFIRMED)
                                publish()
                            }
                        }
                    }
            }

            IdcFrameAdmission.Unavailable -> {
                finishOperation(op, AppsStage.NOT_WRITTEN)
            }
        }
        publish()
    }

    private fun finishOperation(
        op: PendingOperation,
        stage: AppsStage,
    ) {
        if (pendingOps.remove(op.id) == null) return
        op.stage = stage
        op.deadlineJob?.cancel()
        op.handle?.revoke()
        recordFinished(op.public())
    }

    private fun recordFinished(entry: AppsOperation) {
        if (entry.kind == AppsOperationKind.INSTALL) {
            finishedOps.removeAll { it.kind == AppsOperationKind.INSTALL && it.packageName == entry.packageName }
        }
        finishedOps += entry
        while (finishedOps.size > MAX_FINISHED_OPERATIONS) {
            finishedOps.removeAt(0)
        }
    }

    private fun cancelAll() {
        val hadPending = pendingOps.isNotEmpty()
        val hadList = listState != null
        if (!hadPending && !hadList) return
        pendingOps.values.toList().forEach { finishOperation(it, AppsStage.CANCELLED) }
        if (hadList) cancelListLocal()
        publish()
        notify(CANCELLED_TEXT)
    }

    // ------------------------------------------------------------------ uninstall confirmation

    private fun askUninstall(
        packageName: String,
        selectionId: Long,
    ) {
        if (rejectStaleSelection(selectionId)) return
        if (!isValidPackage(packageName)) {
            publish()
            notify(INVALID_PACKAGE_TEXT)
            return
        }
        val current = module
        if (!isReadyForOperations() || current == null) {
            publish()
            notify(readinessReasonText())
            return
        }
        dismissConfirmation()
        val pending =
            PendingConfirmation(
                id = ++nextConfirmationId,
                packageName = packageName,
                module = current,
                selectionId = trackedSelectionId,
                idcSessionId = trackedIdcSessionId,
                deadlineMillis = clock.nowMillis() + CONFIRMATION_TIMEOUT_MS,
            )
        confirmation = pending
        pending.job =
            scope.launch {
                while (!isClosed) {
                    val remaining = pending.deadlineMillis - clock.nowMillis()
                    if (remaining <= 0) {
                        control.turn {
                            if (confirmation === pending && !isClosed) {
                                dismissConfirmation()
                                publish()
                                notify(EXPIRED_TEXT)
                            }
                        }
                        break
                    }
                    control.turn { if (confirmation === pending && !isClosed) publish() }
                    clock.sleep(minOf(CONFIRMATION_TICK_MS, remaining))
                }
            }
        publish()
    }

    private fun confirmUninstall(id: Long) {
        val pending = confirmation
        if (pending == null || pending.id != id) return
        dismissConfirmation()
        publish()
        if (clock.nowMillis() >= pending.deadlineMillis) {
            notify(EXPIRED_TEXT)
            return
        }
        val valid =
            pending.selectionId == trackedSelectionId &&
                pending.idcSessionId == trackedIdcSessionId &&
                module == pending.module &&
                readyModule == pending.module &&
                isConnected
        if (!valid) {
            notify(STALE_CONFIRMATION_TEXT)
            return
        }
        startOperation(AppsOperationKind.UNINSTALL, pending.packageName, url = null)
    }

    private fun dismissConfirmation() {
        confirmation?.job?.cancel()
        confirmation = null
    }

    // ------------------------------------------------------------------ inbound

    private fun onInbound(event: IdcInboundEvent) {
        control.requireTurn()
        if (isClosed) return
        when (event) {
            is IdcInboundEvent.SessionAccepted -> onSessionAccepted(event)
            is IdcInboundEvent.ModuleOnline -> onModuleOnline(event.module)
            is IdcInboundEvent.ModuleOffline -> onModuleOffline(event.module)
            is IdcInboundEvent.ModulePayload -> onModulePayload(event.module, event.payload)
            is IdcInboundEvent.Command -> Unit
        }
    }

    private fun onSessionAccepted(event: IdcInboundEvent.SessionAccepted) {
        val selectionChanged = event.selectionId != trackedSelectionId
        val identityChanged = selectionChanged || event.idcSessionId != trackedIdcSessionId
        trackedSelectionId = event.selectionId
        trackedIdcSessionId = event.idcSessionId
        isConnected = true
        if (identityChanged) {
            resetForIdentityLoss(selectionChanged)
            if (isPageOpen) {
                needsInitialList = true
                ensureFlow()
            }
        }
        publish()
    }

    private fun onModuleOnline(moduleRef: IdcModuleRef) {
        if (!matchesTrackedSession(moduleRef) || !isConnected || module == moduleRef) return
        val previous = module
        module = moduleRef
        if (readyModule != moduleRef) readyModule = null
        isUnsupported = false
        if (previous != null) retireModuleInstance(previous)
        if (isPageOpen || needsInitialList) ensureFlow()
        publish()
    }

    private fun onModuleOffline(moduleRef: IdcModuleRef) {
        if (!matchesTrackedSession(moduleRef)) return
        val wasCurrent =
            module == moduleRef ||
                readyModule == moduleRef ||
                pendingSystem?.module == moduleRef ||
                listState?.module == moduleRef ||
                pendingOps.values.any { it.module == moduleRef }
        if (!wasCurrent) return
        retireModuleInstance(moduleRef)
        if (module == moduleRef) module = null
        if (readyModule == moduleRef) readyModule = null
        isUnsupported = false
        systemInfoFailed = false
        cancelWakeFlow()
        if (isPageOpen) {
            needsInitialList = true
            ensureFlow()
        }
        publish()
    }

    private fun onModulePayload(
        moduleRef: IdcModuleRef,
        payload: ByteArray,
    ) {
        if (!matchesTrackedSession(moduleRef) || module != moduleRef) return
        val message = RpmCodec.decode(payload) ?: return
        when (message.type) {
            RpmCodec.SYSTEM_RESPONSE -> {
                onSystemResponse(moduleRef, message)
            }

            RpmCodec.LIST_RESPONSE -> {
                onListResponse(moduleRef, message)
            }

            RpmCodec.INSTALL_STATUS -> {
                if (message.requestId == 0) onInstallStatus(message)
            }

            RpmCodec.OPEN_RESPONSE -> {
                onOperationResponse(moduleRef, message, AppsOperationKind.OPEN)
            }

            RpmCodec.INSTALL_RESPONSE -> {
                onOperationResponse(moduleRef, message, AppsOperationKind.INSTALL)
            }

            RpmCodec.UNINSTALL_RESPONSE -> {
                onOperationResponse(moduleRef, message, AppsOperationKind.UNINSTALL)
            }
        }
    }

    private fun onSystemResponse(
        moduleRef: IdcModuleRef,
        message: RpmCodec.Message,
    ) {
        val pending = pendingSystem ?: return
        if (pending.module != moduleRef || pending.wireRequestId != message.requestId) return
        pendingSystem = null
        pending.deadlineJob?.cancel()
        readyModule = moduleRef
        if (isPageOpen || needsInitialList) ensureFlow()
        publish()
    }

    private fun onListResponse(
        moduleRef: IdcModuleRef,
        message: RpmCodec.Message,
    ) {
        val state = listState ?: return
        if (state.module != moduleRef || state.wireRequestId != message.requestId) return
        val pageApps = RpmCodec.apps(message)
        if (pageApps == null) {
            finishListFailed(state, LIST_INVALID_TEXT)
            return
        }
        pageApps.forEach { state.accumulated[it.packageName] = it }
        if (state.accumulated.size > MAX_APPS) {
            finishListFailed(state, LIST_INVALID_TEXT)
            return
        }
        if (message.flag("isFinished")) state.hasFinished = true
        if (message.flag("isInterrupt")) state.hasInterrupted = true
        when {
            state.hasInterrupted -> finishListFailed(state, LIST_INTERRUPTED_TEXT)
            state.hasFinished -> finishListSuccess(state)
            else -> publish()
        }
    }

    private fun onOperationResponse(
        moduleRef: IdcModuleRef,
        message: RpmCodec.Message,
        kind: AppsOperationKind,
    ) {
        val op =
            pendingOps.values.firstOrNull {
                it.module == moduleRef && it.wireRequestId == message.requestId && it.kind == kind
            } ?: return
        val resultCode = message.int("result") ?: return
        val responsePkg = message.string("packageName")
        if (responsePkg.isNotEmpty() && responsePkg != op.packageName) return
        finishOperation(op, RpmCodec.operationStage(kind, resultCode))
        publish()
    }

    private fun onInstallStatus(message: RpmCodec.Message) {
        val packageName = RpmCodec.installedPackage(message)
        if (packageName.isBlank() || packageName.length > MAX_PACKAGE_CHARS) return
        val statusCode = message.int("appStatus") ?: return
        recordFinished(AppsOperation(AppsOperationKind.INSTALL, packageName, RpmCodec.installationStage(statusCode)))
        publish()
    }

    // ------------------------------------------------------------------ cleanup & helpers

    private fun matchesTrackedSession(moduleRef: IdcModuleRef): Boolean =
        moduleRef.key == RpmCodec.MODULE_KEY &&
            moduleRef.selectionId == trackedSelectionId &&
            moduleRef.idcSessionId == trackedIdcSessionId

    private fun retireModuleInstance(moduleRef: IdcModuleRef) {
        if (pendingSystem?.module == moduleRef) cancelPendingSystem()
        if (listState?.module == moduleRef) cancelListLocal()
        pendingOps.values.filter { it.module == moduleRef }.forEach { finishOperation(it, AppsStage.UNCONFIRMED) }
        if (confirmation?.module == moduleRef) dismissConfirmation()
    }

    private fun resetForIdentityLoss(selectionChanged: Boolean) {
        cancelWakeFlow()
        cancelPendingSystem()
        cancelListLocal()
        pendingOps.values.toList().forEach { finishOperation(it, AppsStage.UNCONFIRMED) }
        dismissConfirmation()
        installDialogOpen = false
        installError = null
        module = null
        readyModule = null
        isUnsupported = false
        systemInfoFailed = false
        needsInitialList = false
        appsList = emptyList()
        if (selectionChanged) finishedOps.clear()
    }

    private fun leavePageCleanup() {
        cancelWakeFlow()
        dismissConfirmation()
        installDialogOpen = false
        installError = null
        needsInitialList = false
    }

    private fun cancelWakeFlow() {
        wakeDeadlineJob?.cancel()
        wakeDeadlineJob = null
        wakeHandle?.revoke()
        wakeHandle = null
        hasSentWake = false
    }

    private fun cancelPendingSystem() {
        val pending = pendingSystem ?: return
        pendingSystem = null
        pending.deadlineJob?.cancel()
        pending.handle.revoke()
    }

    private fun cancelListLocal() {
        val state = listState ?: return
        listState = null
        state.deadlineJob?.cancel()
        state.handle.revoke()
    }

    private fun rejectStaleSelection(selectionId: Long): Boolean {
        if (selectionId == trackedSelectionId) return false
        notify(STALE_TEXT)
        return true
    }

    private fun watchWrite(
        handle: IdcFrameWriterHandle,
        onOutcome: (IdcWriteResult?) -> Unit,
    ) {
        scope.launch {
            val outcome =
                try {
                    handle.result.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } finally {
                    handle.release()
                }
            control.turn { if (!isClosed) onOutcome(outcome) }
        }
    }

    private fun publish() {
        val currentConfirmation =
            confirmation?.let {
                UninstallConfirmation(
                    id = it.id,
                    packageName = it.packageName,
                    remainingMillis = (it.deadlineMillis - clock.nowMillis()).coerceAtLeast(0L),
                )
            }
        val canRetrySystemInfo =
            systemInfoFailed && isConnected && module != null && readyModule != module && pendingSystem == null
        view =
            AppsView(
                readiness = readiness(),
                apps = appsList,
                operations = pendingOps.values.map { it.public() } + finishedOps,
                confirmation = currentConfirmation,
                installDialogOpen = installDialogOpen,
                installError = installError,
                canRetrySystemInfo = canRetrySystemInfo,
            )
        onStateChanged()
    }

    // ------------------------------------------------------------------ validation

    private fun isValidPackage(packageName: String): Boolean {
        if (packageName.isEmpty() || packageName.length > MAX_PACKAGE_CHARS) return false
        val segments = packageName.split('.')
        if (segments.size < 2) return false
        return segments.all { seg ->
            seg.isNotEmpty() &&
                (seg[0].isAsciiLetter() || seg[0] == '_') &&
                seg.all { it.isAsciiLetter() || it.isAsciiDigit() || it == '_' }
        }
    }

    private fun isValidInstallUrl(url: String): Boolean {
        if (url.isEmpty() || url.length > MAX_URL_CHARS || hasControlOrSpace(url)) return false
        val parsed = parseUrl(url) ?: return false
        val scheme = parsed.scheme?.lowercase()
        val hasValidSchemeAndPort =
            (scheme == "http" || scheme == "https") &&
                !parsed.hasUserInfo &&
                parsed.port in -1..65535 &&
                parsed.port != 0
        if (!hasValidSchemeAndPort) return false
        return isValidUrlHost(parsed.host)
    }

    private fun hasControlOrSpace(text: String): Boolean = text.any { it <= ' ' || it == '\u007F' }

    private fun isValidUrlHost(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        if (host.startsWith('[') && host.endsWith(']')) {
            return IpLiterals.isIpLiteral(host.substring(1, host.length - 1))
        }
        return IpLiterals.isIpLiteral(host) || isValidHostname(host)
    }

    private fun isValidHostname(host: String): Boolean =
        host.length <= 253 &&
            host.split('.').all { label ->
                label.length in 1..63 &&
                    label.first().isAsciiLetterOrDigit() &&
                    label.last().isAsciiLetterOrDigit() &&
                    label.all { it.isAsciiLetterOrDigit() || it == '-' }
            }

    private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun Char.isAsciiLetterOrDigit(): Boolean = isAsciiLetter() || isAsciiDigit()

    private companion object {
        const val MODULE_TIMEOUT_MS = 10_000L
        const val SYSTEM_TIMEOUT_MS = 10_000L
        const val LIST_TIMEOUT_MS = 10_000L
        const val OPERATION_TIMEOUT_MS = 10_000L
        const val CONFIRMATION_TIMEOUT_MS = 30_000L
        const val CONFIRMATION_TICK_MS = 1_000L
        const val LAUNCH_TYPE_SERVICE = 1
        const val PAGE_SIZE = 100
        const val MAX_SLOTS = 8
        const val MAX_FINISHED_OPERATIONS = 8
        const val MAX_APPS = 1024
        const val MAX_PACKAGE_CHARS = 256
        const val MAX_URL_CHARS = 8192

        const val UNSUPPORTED_TEXT = "电视不支持应用管理"
        const val UNAVAILABLE_TEXT = "电视控制通道不可用"
        const val WAITING_MODULE_TEXT = "等待电视应用模块"
        const val WAITING_SYSTEM_TEXT = "等待系统信息"
        const val LOADING_TEXT = "正在读取应用列表"
        const val NOT_READY_TEXT = "应用尚未就绪"
        const val BUSY_TEXT = "操作正忙，请稍后重试"
        const val LIST_BUSY_TEXT = "应用列表正在读取"
        const val INVALID_PACKAGE_TEXT = "应用信息无效"
        const val INVALID_INSTALL_TEXT = "安装信息无效，请检查包名和 APK 地址"
        const val EXPIRED_TEXT = "卸载确认已过期"
        const val STALE_TEXT = "设备已切换，请重试"
        const val STALE_CONFIRMATION_TEXT = "卸载确认已失效"
        const val CANCELLED_TEXT = "已停止本地等待，电视端操作可能继续"
        const val SYSTEM_TIMEOUT_TEXT = "系统信息读取结果未确认"
        const val LIST_INVALID_TEXT = "应用列表读取失败"
        const val LIST_INTERRUPTED_TEXT = "应用列表读取中断"
        const val LIST_TIMEOUT_TEXT = "应用列表读取结果未确认"
        const val LIST_UNCONFIRMED_TEXT = "应用列表读取结果未确认"
    }
}
