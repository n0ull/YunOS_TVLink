package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Owns RPM application management: the wake -> system-info -> list readiness flow,
 * the merged application list, at most eight side-effect operations, the 30 second
 * uninstall confirmation and the install dialog state.
 *
 * Every reply is matched by module instance plus wire request id before it may
 * touch the view, so a page or answer belonging to a replaced module instance, a
 * dead session or a superseded request is discarded instead of landing on the new
 * list. A write keeps its slot until the transport actually settles it: cancelling
 * or timing out only stops the local wait and revokes the writer, and the slot is
 * returned by the settlement watcher. Inbound payloads are decoded and copied out
 * inside the delivery turn, after which DeviceLink returns their frame quota.
 * Readiness, list, slots and confirmation share this one owner in one turn.
 */
@Suppress("LongParameterList", "LargeClass")
internal class AppsService(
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
    private val writeModule: (
        module: IdcModuleRef,
        payload: ByteArray,
    ) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class OperationState(
        val id: Long,
        val kind: AppsOperationKind,
        val packageName: String,
        val module: IdcModuleRef,
        val wireRequestId: Int,
        var stage: AppsStage = AppsStage.SENDING,
        var handle: IdcFrameWriterHandle? = null,
        var deadlineJob: Job? = null,
        var isWriteSettled: Boolean = false,
        var isFinished: Boolean = false,
        var isSlotReleased: Boolean = false,
    ) {
        fun public(): AppsOperation = AppsOperation(kind = kind, packageName = packageName, stage = stage)
    }

    private class PendingSystem(
        val module: IdcModuleRef,
        val wireRequestId: Int,
        var handle: IdcFrameWriterHandle? = null,
        var deadlineJob: Job? = null,
    )

    private class ListState(
        val module: IdcModuleRef,
        val wireRequestId: Int,
        var handle: IdcFrameWriterHandle? = null,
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

    /** The wake frame goes out once per flow, before any system or list step of that flow. */
    private var hasSentWake = false
    private var wakeDeadlineJob: Job? = null
    private var wakeHandle: IdcFrameWriterHandle? = null
    private var pendingSystem: PendingSystem? = null
    private var listState: ListState? = null

    /** A list write whose settlement has not been processed yet keeps the next refresh busy. */
    private var isListWriteUnsettled = false
    private var needsInitialList = false
    private var appsList: List<TvApp> = emptyList()

    private val pendingOps = linkedMapOf<Long, OperationState>()
    private val finishedOps = mutableListOf<OperationState>()
    private var occupiedSlots = 0
    private var nextWireId = 1L
    private var nextOperationId = 0L
    private var nextConfirmationId = 0L
    private var confirmation: PendingConfirmation? = null
    private var installDialogOpen = false
    private var installError: String? = null

    private val jobsLock = Any()
    private val jobs = mutableSetOf<Job>()

    @Volatile
    private var isClosed = false

    @Volatile
    private var closeDeadlineMillis = 0L
    private var frozenCloseReport: CloseReport? = null

    private val subscription =
        observeInboundFiltered(IdcInboundFilter(moduleKey = RpmCodec.MODULE_KEY)) { event -> onInbound(event) }

    // ------------------------------------------------------------------ actions

    fun action(
        action: AppsAction,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        when (action) {
            AppsAction.Refresh -> {
                refresh(selectionId)
            }

            is AppsAction.Open -> {
                if (rejectStaleSelection(selectionId)) return
                startOperation(AppsOperationKind.OPEN, action.packageName, url = null)
            }

            is AppsAction.AskUninstall -> {
                askUninstall(action.packageName, selectionId)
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
        requireTurn()
        if (isClosed) return
        installDialogOpen = true
        installError = null
        publish()
    }

    fun dismissInstallDialog() {
        requireTurn()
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
        requireTurn()
        if (isClosed) return
        val isPackageValid = isValidPackage(packageName)
        val isUrlValid = isValidInstallUrl(url)
        if (!isPackageValid || !isUrlValid) {
            installDialogOpen = true
            installError = INVALID_INSTALL_TEXT
            publish()
            return
        }
        if (selectionId != trackedSelectionId) {
            installDialogOpen = true
            installError = STALE_TEXT
            publish()
            return
        }
        if (!isReadyForOperations()) {
            installDialogOpen = true
            installError = readinessReasonText()
            publish()
            return
        }
        if (occupiedSlots >= MAX_SLOTS) {
            installDialogOpen = true
            installError = BUSY_TEXT
            publish()
            return
        }
        installDialogOpen = false
        installError = null
        startOperation(AppsOperationKind.INSTALL, packageName, url = url)
    }

    // ------------------------------------------------------------------ lifecycle

    fun setPageActive(active: Boolean) {
        requireTurn()
        if (isClosed) return
        if (active == isPageOpen) {
            if (active) ensureFlow()
            publish()
            return
        }
        isPageOpen = active
        if (active) {
            // A fresh visit retries a module that timed out on an earlier visit.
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
        requireTurn()
        if (isClosed) return
        val isSelectionChanged = selectionId != trackedSelectionId
        val isSessionChanged = idcSessionId != trackedIdcSessionId
        val wasConnected = isConnected
        val wasPageOpen = isPageOpen
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        isPageOpen = pageActive
        val lostIdentity = isSelectionChanged || isSessionChanged || (wasConnected && !connected)
        if (lostIdentity) {
            resetForIdentityLoss(isSelectionChanged)
            if (pageActive) needsInitialList = true
        } else if (wasPageOpen && !pageActive) {
            leavePageCleanup()
        }
        if (pageActive) ensureFlow()
        publish()
    }

    fun beginClose(deadlineMillis: Long) {
        requireTurn()
        if (isClosed) return
        isClosed = true
        closeDeadlineMillis = deadlineMillis
        subscription.close()
        wakeDeadlineJob?.cancel()
        wakeDeadlineJob = null
        wakeHandle?.revoke()
        pendingSystem?.deadlineJob?.cancel()
        pendingSystem?.handle?.revoke()
        listState?.deadlineJob?.cancel()
        listState?.handle?.revoke()
        pendingOps.values.forEach { operation ->
            operation.deadlineJob?.cancel()
            operation.handle?.revoke()
        }
        confirmation?.job?.cancel()
        confirmation = null
        publish()
        synchronized(jobsLock) {
            if (frozenCloseReport == null && jobs.isEmpty()) {
                frozenCloseReport = CloseReport(closed = true)
            }
        }
    }

    fun closeResult(): CloseReport? {
        if (!isClosed) return CloseReport(closed = true)
        expireCloseLocked()
        return synchronized(jobsLock) {
            frozenCloseReport?.let { return@synchronized it }
            if (jobs.isEmpty()) {
                CloseReport(closed = true).also { frozenCloseReport = it }
            } else {
                null
            }
        }
    }

    private fun expireCloseLocked() {
        if (!isClosed || clock.nowMillis() < closeDeadlineMillis) return
        synchronized(jobsLock) {
            if (frozenCloseReport != null) return
            val unsettled = jobs.size
            if (unsettled > 0) {
                frozenCloseReport = CloseReport(closed = false, failedOwner = OWNER, unsettled = unsettled)
            }
        }
    }

    // ------------------------------------------------------------------ readiness flow

    private fun readiness(): AppsReadiness {
        val currentModule = module
        return when {
            !isConnected || trackedIdcSessionId == 0L -> AppsReadiness.NO_CONNECTION
            isUnsupported && currentModule == null -> AppsReadiness.UNSUPPORTED
            currentModule == null -> AppsReadiness.WAITING_FOR_MODULE
            readyModule != currentModule -> AppsReadiness.WAITING_FOR_SYSTEM_INFO
            listState != null -> AppsReadiness.LOADING
            else -> AppsReadiness.READY
        }
    }

    private fun isReadyForOperations(): Boolean {
        val currentModule = module ?: return false
        return isConnected && readyModule == currentModule && listState == null
    }

    private fun readinessReasonText(): String =
        when (readiness()) {
            AppsReadiness.NO_CONNECTION -> UNAVAILABLE_TEXT
            AppsReadiness.WAITING_FOR_MODULE -> WAITING_MODULE_TEXT
            AppsReadiness.WAITING_FOR_SYSTEM_INFO -> WAITING_SYSTEM_TEXT
            AppsReadiness.LOADING -> LOADING_TEXT
            AppsReadiness.UNSUPPORTED -> UNSUPPORTED_TEXT
            AppsReadiness.READY -> NOT_READY_TEXT
        }

    /**
     * Starts whichever step the flow is missing; every step is single-flight per
     * module instance. A flow always begins with the wake frame, even when the
     * module is already known from the initial directory: the transport FIFO
     * keeps it ahead of the system request admitted right after it in this turn.
     */
    private fun ensureFlow() {
        if (isClosed || !isConnected || trackedIdcSessionId == 0L) return
        if (!hasSentWake && !isUnsupported) startWakeFlow()
        val currentModule = module ?: return
        if (readyModule != currentModule) {
            if (pendingSystem == null) startSystemRequest(currentModule)
            return
        }
        val shouldStartList = needsInitialList && listState == null && !isListWriteUnsettled
        if (shouldStartList) {
            needsInitialList = false
            startList(currentModule)
        }
    }

    private fun startWakeFlow() {
        isUnsupported = false
        hasSentWake = true
        val body =
            IdcCodec.encodeLaunchSthBody(
                launchType = LAUNCH_TYPE_SERVICE,
                action = RpmCodec.WAKE_ACTION,
                extraStr = "",
            )
        val admission =
            writeFrame(trackedSelectionId, trackedIdcSessionId, IdcConst.ID_CMD_LAUNCH_STH, body)
        if (admission is IdcFrameAdmission.Accepted) {
            val handle = admission.handle
            wakeHandle = handle
            launchTracked { watchHandle(handle) { settled -> onWakeSettled(handle, settled) } }
        }
        // The unsupported verdict only applies while no module has shown up;
        // with a module already known there is nothing to wait for.
        if (module == null) {
            wakeDeadlineJob =
                launchTracked {
                    clock.sleep(MODULE_TIMEOUT_MS)
                    control.turn {
                        expireCloseLocked()
                        val timedOut =
                            !isClosed &&
                                isConnected &&
                                isPageOpen &&
                                module == null &&
                                wakeDeadlineJob != null
                        wakeDeadlineJob = null
                        if (timedOut) {
                            isUnsupported = true
                            publish()
                            notify(UNSUPPORTED_TEXT)
                        }
                    }
                }
        }
    }

    private fun onWakeSettled(
        handle: IdcFrameWriterHandle,
        @Suppress("UNUSED_PARAMETER") outcome: IdcTransport.WriteResult?,
    ) {
        if (wakeHandle === handle) wakeHandle = null
    }

    private fun startSystemRequest(moduleRef: IdcModuleRef) {
        val wireRequestId =
            nextWireRequestId() ?: run {
                notify(UNAVAILABLE_TEXT)
                return
            }
        val admission = writeModule(moduleRef, RpmCodec.systemRequest(wireRequestId))
        val handle =
            when (admission) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    notify(UNAVAILABLE_TEXT)
                    return
                }
            }
        val pending = PendingSystem(moduleRef, wireRequestId, handle)
        pendingSystem = pending
        launchTracked {
            watchHandle(handle) { outcome -> onSystemSettled(pending, outcome) }
        }
        pending.deadlineJob =
            launchTracked {
                clock.sleep(SYSTEM_TIMEOUT_MS)
                control.turn {
                    expireCloseLocked()
                    if (pendingSystem === pending && !isClosed) {
                        pendingSystem = null
                        pending.handle?.revoke()
                        publish()
                        notify(SYSTEM_TIMEOUT_TEXT)
                    }
                }
            }
    }

    private fun onSystemSettled(
        pending: PendingSystem,
        outcome: IdcTransport.WriteResult?,
    ) {
        if (pendingSystem !== pending) return
        val wasWritten = outcome is IdcTransport.WriteResult.Written
        if (!wasWritten) {
            pendingSystem = null
            pending.deadlineJob?.cancel()
            publish()
        }
    }

    private fun startList(moduleRef: IdcModuleRef) {
        if (listState != null || isListWriteUnsettled) return
        val wireRequestId =
            nextWireRequestId() ?: run {
                notify(UNAVAILABLE_TEXT)
                return
            }
        val admission = writeModule(moduleRef, RpmCodec.listRequest(wireRequestId, PAGE_SIZE))
        val handle =
            when (admission) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    notify(UNAVAILABLE_TEXT)
                    return
                }
            }
        val state = ListState(moduleRef, wireRequestId, handle)
        listState = state
        isListWriteUnsettled = true
        launchTracked {
            watchHandle(handle) { outcome -> onListSettled(state, outcome) }
        }
        state.deadlineJob =
            launchTracked {
                clock.sleep(LIST_TIMEOUT_MS)
                control.turn {
                    expireCloseLocked()
                    if (listState === state && !isClosed) {
                        finishListFailed(state, LIST_TIMEOUT_TEXT)
                    }
                }
            }
    }

    private fun onListSettled(
        state: ListState,
        outcome: IdcTransport.WriteResult?,
    ) {
        isListWriteUnsettled = false
        if (listState !== state) {
            // A deferred initial-list demand (page re-entry or module re-online
            // while this write was still unsettled) resumes now that it settled.
            if (!isClosed && isPageOpen && needsInitialList) {
                ensureFlow()
                publish()
            }
            return
        }
        val wasWritten = outcome is IdcTransport.WriteResult.Written
        if (!wasWritten) {
            finishListFailed(state, LIST_UNCONFIRMED_TEXT)
        }
    }

    private fun finishListSuccess(state: ListState) {
        if (listState !== state) return
        listState = null
        state.deadlineJob?.cancel()
        // A missing display name falls back to the package name, in the published
        // list itself, and that display name is the sort key.
        val displayNameOf: (TvApp) -> String = { app -> app.name.ifBlank { app.packageName } }
        appsList =
            state.accumulated.values
                .map { app -> app.copy(name = displayNameOf(app)) }
                .sortedBy { app -> app.name }
        publish()
    }

    private fun finishListFailed(
        state: ListState,
        noticeText: String,
    ) {
        if (listState !== state) return
        listState = null
        state.deadlineJob?.cancel()
        state.handle?.revoke()
        // The last complete list stays displayed; only a finished page replaces it.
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
        val currentModule = module
        if (currentModule == null) {
            needsInitialList = true
            isUnsupported = false
            ensureFlow()
            publish()
            return
        }
        if (readyModule != currentModule) {
            needsInitialList = true
            ensureFlow()
            publish()
            return
        }
        if (listState != null || isListWriteUnsettled) {
            notify(LIST_BUSY_TEXT)
            publish()
            return
        }
        needsInitialList = false
        startList(currentModule)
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
        val currentModule = module
        if (!isReadyForOperations() || currentModule == null) {
            publish()
            notify(readinessReasonText())
            return
        }
        if (occupiedSlots >= MAX_SLOTS) {
            publish()
            notify(BUSY_TEXT)
            return
        }
        val wireRequestId =
            nextWireRequestId() ?: run {
                publish()
                notify(UNAVAILABLE_TEXT)
                return
            }
        val operation =
            OperationState(
                id = ++nextOperationId,
                kind = kind,
                packageName = packageName,
                module = currentModule,
                wireRequestId = wireRequestId,
            )
        pendingOps[operation.id] = operation
        occupiedSlots++
        val admission = writeModule(currentModule, RpmCodec.operationRequest(kind, wireRequestId, packageName, url))
        when (admission) {
            is IdcFrameAdmission.Accepted -> {
                val handle = admission.handle
                operation.handle = handle
                launchTracked {
                    watchHandle(handle) { outcome -> onOperationWriteSettled(operation, outcome) }
                }
                operation.deadlineJob =
                    launchTracked {
                        clock.sleep(OPERATION_TIMEOUT_MS)
                        control.turn {
                            expireCloseLocked()
                            if (pendingOps[operation.id] === operation && !isClosed) {
                                finishOperation(operation, AppsStage.UNCONFIRMED)
                                publish()
                            }
                        }
                    }
            }

            IdcFrameAdmission.Unavailable -> {
                operation.isWriteSettled = true
                finishOperation(operation, AppsStage.NOT_WRITTEN)
            }
        }
        publish()
    }

    private fun onOperationWriteSettled(
        operation: OperationState,
        outcome: IdcTransport.WriteResult?,
    ) {
        operation.isWriteSettled = true
        if (pendingOps[operation.id] === operation) {
            when (outcome) {
                is IdcTransport.WriteResult.Written -> {
                    operation.stage = AppsStage.SENT
                }

                is IdcTransport.WriteResult.NotWritten -> {
                    finishOperation(operation, AppsStage.NOT_WRITTEN)
                    publish()
                    return
                }

                is IdcTransport.WriteResult.Uncertain -> {
                    finishOperation(operation, AppsStage.UNCONFIRMED)
                    publish()
                    return
                }

                null -> {
                    Unit
                }
            }
        }
        maybeReleaseSlot(operation)
        publish()
    }

    private fun finishOperation(
        operation: OperationState,
        stage: AppsStage,
    ) {
        if (operation.isFinished) return
        operation.stage = stage
        operation.isFinished = true
        pendingOps.remove(operation.id)
        operation.deadlineJob?.cancel()
        finishedOps += operation
        while (finishedOps.size > MAX_FINISHED_OPERATIONS) {
            finishedOps.removeAt(0)
        }
        operation.handle?.revoke()
        maybeReleaseSlot(operation)
    }

    /** A slot is held from admission until the operation finished and its write settled. */
    private fun maybeReleaseSlot(operation: OperationState) {
        if (operation.isSlotReleased) return
        val isSettled = operation.isFinished && operation.isWriteSettled
        if (!isSettled) return
        operation.isSlotReleased = true
        occupiedSlots--
    }

    private fun finishOperationsForModule(
        moduleRef: IdcModuleRef,
        stage: AppsStage,
    ) {
        val affected =
            pendingOps.values.filter { operation -> operation.module == moduleRef }
        affected.forEach { operation -> finishOperation(operation, stage) }
    }

    /**
     * Stops the local wait for every in-flight operation (and the list read) and
     * revokes their writers. They are reported cancelled immediately, but their
     * slots stay charged until the real write settlements arrive, because the
     * TV may still be executing them.
     */
    private fun cancelAll() {
        val hasPendingOperation = pendingOps.isNotEmpty()
        val hasList = listState != null
        if (!hasPendingOperation && !hasList) return
        pendingOps.values.toList().forEach { operation -> finishOperation(operation, AppsStage.CANCELLED) }
        if (hasList) cancelListLocal()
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
        val currentModule = module
        if (!isReadyForOperations() || currentModule == null) {
            publish()
            notify(readinessReasonText())
            return
        }
        dismissConfirmation()
        val pending =
            PendingConfirmation(
                id = ++nextConfirmationId,
                packageName = packageName,
                module = currentModule,
                selectionId = trackedSelectionId,
                idcSessionId = trackedIdcSessionId,
                deadlineMillis = clock.nowMillis() + CONFIRMATION_TIMEOUT_MS,
            )
        confirmation = pending
        pending.job = launchConfirmationCountdown(pending)
        publish()
    }

    private fun confirmUninstall(id: Long) {
        val pending = confirmation
        // The popup closes first, whatever the verdict: a used or expired token
        // can never be confirmed a second time through a lingering dialog.
        dismissConfirmation()
        publish()
        if (pending == null || pending.id != id) {
            notify(STALE_CONFIRMATION_TEXT)
            return
        }
        val isExpired = clock.nowMillis() >= pending.deadlineMillis
        if (isExpired) {
            notify(EXPIRED_TEXT)
            return
        }
        val isStillValid =
            pending.selectionId == trackedSelectionId &&
                pending.idcSessionId == trackedIdcSessionId &&
                module == pending.module &&
                readyModule == pending.module &&
                isConnected
        if (!isStillValid) {
            notify(STALE_CONFIRMATION_TEXT)
            return
        }
        startOperation(AppsOperationKind.UNINSTALL, pending.packageName, url = null)
    }

    private fun dismissConfirmation() {
        confirmation?.job?.cancel()
        confirmation = null
    }

    private fun launchConfirmationCountdown(pending: PendingConfirmation): Job =
        launchTracked {
            while (!isClosed) {
                val remaining = pending.deadlineMillis - clock.nowMillis()
                if (remaining <= 0) {
                    control.turn {
                        expireCloseLocked()
                        if (confirmation === pending && !isClosed) {
                            dismissConfirmation()
                            publish()
                            notify(EXPIRED_TEXT)
                        }
                    }
                    break
                }
                control.turn {
                    expireCloseLocked()
                    if (confirmation === pending && !isClosed) {
                        publish()
                    }
                }
                clock.sleep(minOf(CONFIRMATION_TICK_MS, remaining))
            }
        }

    // ------------------------------------------------------------------ inbound

    private fun onInbound(event: IdcInboundEvent) {
        requireTurn()
        if (isClosed) return
        when (event) {
            is IdcInboundEvent.SessionAccepted -> onSessionAccepted(event)
            is IdcInboundEvent.ModuleOnline -> onModuleOnline(event)
            is IdcInboundEvent.ModuleOffline -> onModuleOffline(event)
            is IdcInboundEvent.ModulePayload -> onModulePayload(event)
            is IdcInboundEvent.Command -> Unit
        }
    }

    private fun onSessionAccepted(event: IdcInboundEvent.SessionAccepted) {
        val isSelectionChanged = event.selectionId != trackedSelectionId
        val isIdentityChanged =
            isSelectionChanged || event.idcSessionId != trackedIdcSessionId
        trackedSelectionId = event.selectionId
        trackedIdcSessionId = event.idcSessionId
        isConnected = true
        if (isIdentityChanged) {
            resetForIdentityLoss(isSelectionChanged)
            if (isPageOpen) needsInitialList = true
            ensureFlow()
        }
        publish()
    }

    private fun onModuleOnline(event: IdcInboundEvent.ModuleOnline) {
        val moduleRef = event.module
        if (moduleRef.key != RpmCodec.MODULE_KEY) return
        val belongsToTrackedSession =
            moduleRef.selectionId == trackedSelectionId &&
                moduleRef.idcSessionId == trackedIdcSessionId &&
                isConnected
        if (!belongsToTrackedSession) return
        if (module == moduleRef) return
        val previousModule = module
        module = moduleRef
        if (readyModule != moduleRef) readyModule = null
        isUnsupported = false
        wakeDeadlineJob?.cancel()
        wakeDeadlineJob = null
        wakeHandle?.revoke()
        wakeHandle = null
        if (previousModule != null) {
            retireModuleInstance(previousModule)
        }
        val hasDemand = isPageOpen || needsInitialList
        if (hasDemand) ensureFlow()
        publish()
    }

    private fun onModuleOffline(event: IdcInboundEvent.ModuleOffline) {
        val moduleRef = event.module
        if (moduleRef.key != RpmCodec.MODULE_KEY) return
        val belongsToTrackedSession =
            moduleRef.selectionId == trackedSelectionId &&
                moduleRef.idcSessionId == trackedIdcSessionId
        if (!belongsToTrackedSession) return
        val wasCurrent =
            module == moduleRef ||
                readyModule == moduleRef ||
                pendingSystem?.module == moduleRef ||
                listState?.module == moduleRef ||
                pendingOps.values.any { operation -> operation.module == moduleRef }
        if (!wasCurrent) return
        retireModuleInstance(moduleRef)
        if (module == moduleRef) module = null
        if (readyModule == moduleRef) readyModule = null
        isUnsupported = false
        // The next flow for a replacement module starts with a fresh wake.
        hasSentWake = false
        if (isPageOpen) {
            needsInitialList = true
            ensureFlow()
        }
        publish()
    }

    /** Cancels every local wait bound to one module instance; the last complete list is kept. */
    private fun retireModuleInstance(moduleRef: IdcModuleRef) {
        if (pendingSystem?.module == moduleRef) cancelPendingSystem()
        if (listState?.module == moduleRef) cancelListLocal()
        finishOperationsForModule(moduleRef, AppsStage.UNCONFIRMED)
        if (confirmation?.module == moduleRef) dismissConfirmation()
    }

    private fun onModulePayload(event: IdcInboundEvent.ModulePayload) {
        val moduleRef = event.module
        if (moduleRef.key != RpmCodec.MODULE_KEY) return
        val belongsToTrackedSession =
            moduleRef.selectionId == trackedSelectionId &&
                moduleRef.idcSessionId == trackedIdcSessionId
        if (!belongsToTrackedSession) return
        if (module != moduleRef) return
        val message = RpmCodec.decode(event.payload) ?: return
        when (message.type) {
            RpmCodec.SYSTEM_RESPONSE -> onSystemResponse(moduleRef, message)

            RpmCodec.LIST_RESPONSE -> onListResponse(moduleRef, message)

            // Install status is an asynchronous push: request id 0 is what makes
            // it unattributable to any operation, so a nonzero id is not this signal.
            RpmCodec.INSTALL_STATUS -> if (message.requestId == 0) onInstallStatus(message)

            RpmCodec.OPEN_RESPONSE -> onOperationResponse(moduleRef, message, AppsOperationKind.OPEN)

            RpmCodec.INSTALL_RESPONSE -> onOperationResponse(moduleRef, message, AppsOperationKind.INSTALL)

            RpmCodec.UNINSTALL_RESPONSE -> onOperationResponse(moduleRef, message, AppsOperationKind.UNINSTALL)

            else -> Unit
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
        publish()
        val hasDemand = isPageOpen || needsInitialList
        if (hasDemand) {
            ensureFlow()
            publish()
        }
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
        pageApps.forEach { app -> state.accumulated[app.packageName] = app }
        if (state.accumulated.size > MAX_APPS) {
            finishListFailed(state, LIST_INVALID_TEXT)
            return
        }
        // Terminal flags are monotonic: a repeated or late page cannot unfinish a list.
        if (message.flag("isFinished")) state.hasFinished = true
        if (message.flag("isInterrupt")) state.hasInterrupted = true
        val isTerminal = state.hasFinished || state.hasInterrupted
        if (!isTerminal) {
            publish()
            return
        }
        if (state.hasInterrupted) {
            finishListFailed(state, LIST_INTERRUPTED_TEXT)
        } else {
            finishListSuccess(state)
        }
    }

    private fun onOperationResponse(
        moduleRef: IdcModuleRef,
        message: RpmCodec.Message,
        kind: AppsOperationKind,
    ) {
        val operation =
            pendingOps.values.firstOrNull { candidate ->
                candidate.module == moduleRef &&
                    candidate.wireRequestId == message.requestId &&
                    candidate.kind == kind
            } ?: return
        val resultCode = message.int("result") ?: return
        val responsePackage = message.string("packageName")
        if (responsePackage.isNotEmpty() && responsePackage != operation.packageName) return
        val stage = RpmCodec.operationStage(kind, resultCode)
        finishOperation(operation, stage)
        publish()
    }

    /**
     * An asynchronous install-status push carries no request id of its own, so it
     * is merged by package name: the newest push updates the status entry for
     * that package in the operations list, and an identical repeat push is
     * still applied rather than deduplicated by content.
     */
    private fun onInstallStatus(message: RpmCodec.Message) {
        val packageName = RpmCodec.installedPackage(message)
        if (packageName.isBlank() || packageName.length > MAX_PACKAGE_CHARS) return
        val statusCode = message.int("appStatus") ?: return
        val stage = RpmCodec.installationStage(statusCode)
        val pendingOperation =
            pendingOps.values.firstOrNull { operation ->
                operation.kind == AppsOperationKind.INSTALL && operation.packageName == packageName
            }
        if (pendingOperation != null) {
            pendingOperation.stage = stage
            publish()
            return
        }
        val finishedOperation =
            finishedOps.lastOrNull { operation ->
                operation.kind == AppsOperationKind.INSTALL && operation.packageName == packageName
            }
        if (finishedOperation != null) {
            finishedOperation.stage = stage
            finishedOps.remove(finishedOperation)
            finishedOps += finishedOperation
            publish()
            return
        }
        val currentModule = module ?: return
        val statusOperation =
            OperationState(
                id = ++nextOperationId,
                kind = AppsOperationKind.INSTALL,
                packageName = packageName,
                module = currentModule,
                wireRequestId = 0,
            )
        statusOperation.stage = stage
        statusOperation.isFinished = true
        statusOperation.isWriteSettled = true
        statusOperation.isSlotReleased = true
        finishedOps += statusOperation
        while (finishedOps.size > MAX_FINISHED_OPERATIONS) {
            finishedOps.removeAt(0)
        }
        publish()
    }

    // ------------------------------------------------------------------ cleanup helpers

    private fun resetForIdentityLoss(isSelectionChanged: Boolean) {
        cancelWakeFlow()
        cancelPendingSystem()
        cancelListLocal()
        pendingOps.values.toList().forEach { operation ->
            finishOperation(operation, AppsStage.UNCONFIRMED)
        }
        dismissConfirmation()
        installDialogOpen = false
        installError = null
        module = null
        readyModule = null
        isUnsupported = false
        needsInitialList = false
        appsList = emptyList()
        if (isSelectionChanged) {
            finishedOps.clear()
        }
    }

    private fun leavePageCleanup() {
        dismissConfirmation()
        installDialogOpen = false
        installError = null
        cancelWakeFlow()
        cancelPendingSystem()
        cancelListLocal()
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
        pending.handle?.revoke()
    }

    private fun cancelListLocal() {
        val state = listState ?: return
        listState = null
        state.deadlineJob?.cancel()
        state.handle?.revoke()
    }

    private fun rejectStaleSelection(selectionId: Long): Boolean {
        if (selectionId == trackedSelectionId) return false
        publish()
        notify(STALE_TEXT)
        return true
    }

    private fun nextWireRequestId(): Int? {
        if (nextWireId > Int.MAX_VALUE) return null
        return (nextWireId++).toInt()
    }

    /**
     * Awaits one write settlement off the turn, then applies its verdict in a
     * single turn. Revoking on cancellation keeps a queued frame off the wire
     * while the coroutine unwinds; releasing the handle is exactly-once by the
     * transport settlement, never by this watcher alone.
     */
    private suspend fun watchHandle(
        handle: IdcFrameWriterHandle,
        onSettled: (IdcTransport.WriteResult?) -> Unit,
    ) {
        var outcome: IdcTransport.WriteResult? = null
        var cancellation: CancellationException? = null
        try {
            outcome = handle.result.await()
        } catch (error: CancellationException) {
            cancellation = error
            handle.revoke()
        } finally {
            handle.release()
        }
        val settledOutcome = outcome
        control.turn {
            expireCloseLocked()
            onSettled(settledOutcome)
        }
        if (cancellation != null) throw cancellation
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

    private fun publish() {
        requireTurn()
        expireCloseLocked()
        val pendingConfirmation = confirmation
        val confirmationView =
            pendingConfirmation?.let { pending ->
                val remaining = (pending.deadlineMillis - clock.nowMillis()).coerceAtLeast(0L)
                UninstallConfirmation(id = pending.id, packageName = pending.packageName, remainingMillis = remaining)
            }
        val operations =
            finishedOps.takeLast(MAX_FINISHED_OPERATIONS).map { operation -> operation.public() } +
                pendingOps.values.map { operation -> operation.public() }
        view =
            AppsView(
                readiness = readiness(),
                apps = appsList,
                operations = operations,
                confirmation = confirmationView,
                installDialogOpen = installDialogOpen,
                installError = installError,
            )
        onStateChanged()
    }

    private fun isValidPackage(value: String): Boolean {
        if (value.isBlank() || value.length > MAX_PACKAGE_CHARS) return false
        if (value.toByteArray(Charsets.UTF_8).size > MAX_PACKAGE_CHARS) return false
        return value.none { character -> character.code < 0x20 || character.code == 0x7F }
    }

    private fun isValidInstallUrl(value: String): Boolean {
        if (value.length > MAX_URL_CHARS) return false
        if (value.toByteArray(Charsets.UTF_8).size > MAX_URL_CHARS) return false
        if (hasForbiddenUrlCharacter(value)) return false
        val scheme = schemeOf(value) ?: return false
        val isHttpScheme = scheme == "http" || scheme == "https"
        if (!isHttpScheme) return false
        val authority = authorityOf(value) ?: return false
        return isValidAuthority(authority)
    }

    private fun hasForbiddenUrlCharacter(value: String): Boolean =
        value.any { character ->
            character.isWhitespace() || character.code < 0x20 || character.code == 0x7F
        }

    private fun schemeOf(value: String): String? {
        val schemeSeparator = value.indexOf("://")
        if (schemeSeparator <= 0) return null
        return value.substring(0, schemeSeparator).lowercase()
    }

    private fun authorityOf(value: String): String? {
        val schemeSeparator = value.indexOf("://")
        if (schemeSeparator <= 0) return null
        val authority =
            value
                .substring(schemeSeparator + 3)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        return authority.ifEmpty { null }
    }

    private fun isValidAuthority(authority: String): Boolean {
        if ('@' in authority) return false
        if (authority.startsWith("[")) return isValidBracketedAuthority(authority)
        val host = authority.substringBefore(':')
        if (host.isEmpty()) return false
        val port = authority.substringAfter(':', missingDelimiterValue = "")
        return port.all { character -> character.isDigit() }
    }

    private fun isValidBracketedAuthority(authority: String): Boolean {
        val closingBracket = authority.indexOf(']')
        if (closingBracket <= 1) return false
        val portSuffix = authority.substring(closingBracket + 1)
        if (portSuffix.isEmpty()) return true
        if (!portSuffix.startsWith(":")) return false
        return portSuffix.substring(1).all { character -> character.isDigit() }
    }

    private companion object {
        const val OWNER = "Apps"
        const val MODULE_TIMEOUT_MS = 10_000L
        const val SYSTEM_TIMEOUT_MS = 10_000L
        const val LIST_TIMEOUT_MS = 10_000L
        const val OPERATION_TIMEOUT_MS = 10_000L
        const val CONFIRMATION_TIMEOUT_MS = 30_000L
        const val CONFIRMATION_TICK_MS = 200L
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
