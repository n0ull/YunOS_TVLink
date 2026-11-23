package app.tvlink.apps

import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.idc.CmdLaunchSth
import app.tvlink.proto.idc.IdcConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

sealed interface AppsInput {
    data class Action(
        val action: AppsAction,
    ) : AppsInput

    data object ContextChanged : AppsInput

    data object Closing : AppsInput
}

private data class ModuleEvent(
    val observation: ModuleObservation,
) : AppsInput

private enum class Step { WAKE, SYSTEM_INFO, LIST, OPERATION }

private data class Written(
    val id: Long,
    val step: Step,
    val request: Int,
    val result: IdcConnection.WriteResult,
) : AppsInput

private data class Deadline(
    val id: Long,
) : AppsInput

private data class ConfirmationExpired(
    val id: Long,
) : AppsInput

class AppsUpdate internal constructor(
    val view: AppsView,
    internal val owner: Apps,
    internal val turn: Long,
    internal val work: List<() -> Unit>,
) {
    internal var isCommitted = false
}

class Apps(
    private val control: ControlAccess,
    private val idc: IdcAccess,
    clock: MonotonicClock,
    private val emit: (AppsInput) -> Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class ListRequest(
        val id: Long,
        val slot: AppsResources.Slot,
        val deadline: Long,
        var module: ModuleRef?,
    ) {
        var step = Step.WAKE
        var request = 0
        var isWriting = false
        var hasSystemInfo = false
        var isFinished = false
        var isInterrupted = false
        val apps = linkedMapOf<String, TvApp>()
        var timer: Job? = null
    }

    private class Operation(
        val result: AppsOperation,
        val slot: AppsResources.Slot,
        val module: ModuleRef,
        val request: Int,
        val deadline: Long,
        var timer: Job? = null,
    )

    private class PendingConfirmation(
        val prompt: UninstallConfirmation,
        val module: ModuleRef,
        val deadline: Long,
        var timer: Job? = null,
    )

    val initialView = AppsView()
    private var view = initialView
    private var context = IdcContext()
    private var visit: Long? = null
    private var hasPageDemand = false
    private var hasPackageDemand = false
    private var counter = 0L
    private var nextRequestId = 1L
    private var list: ListRequest? = null
    private val operations = mutableMapOf<Long, Operation>()
    private val modules = linkedMapOf<ModuleRef, ModuleObservation.Online>()
    private var module: ModuleRef? = null
    private var readyModule: ModuleRef? = null
    private var confirmation: PendingConfirmation? = null
    private var previous: AppsUpdate? = null
    private val resources = AppsResources(idc, clock, dispatcher)

    @Volatile private var isClosed = false
    private val subscription =
        idc.observeModule(RpmCodec.key) {
            val input = ModuleEvent(it)
            if (!emit(input)) discard(input)
        }

    fun handle(
        context: IdcContext,
        input: AppsInput,
        time: Long,
        pageVisitId: Long?,
    ): AppsUpdate {
        val turn = control.requireTurn()
        check(previous?.isCommitted != false || input == AppsInput.Closing)
        val work = mutableListOf<() -> Unit>()
        if (isClosed && input != AppsInput.Closing) {
            discard(input)
            return AppsUpdate(view, this, turn, emptyList()).also { previous = it }
        }
        try {
            if (input != AppsInput.Closing) reconcile(context, pageVisitId)
            consume(input, time, work)
            val hasRefreshDemand = hasPageDemand || hasPackageDemand
            val hasFollowUpSlot = hasRefreshDemand && list == null
            val hasConnection = context.session != null
            if (!isClosed && hasFollowUpSlot && hasConnection) startRefresh(time, work)
            view = view.copy(readiness = readiness())
            return AppsUpdate(view, this, turn, work).also { previous = it }
        } finally {
            discard(input)
        }
    }

    private fun consume(
        input: AppsInput,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        when (input) {
            is AppsInput.Action -> action(input.action, time, work)
            AppsInput.ContextChanged -> Unit
            AppsInput.Closing -> closing()
            is ModuleEvent -> observe(input.observation, work)
            is Written -> written(input, work)
            is Deadline -> deadline(input.id, time, work)
            is ConfirmationExpired -> if (confirmation?.prompt?.id == input.id) dismissConfirmation()
        }
    }

    private fun reconcile(
        next: IdcContext,
        pageVisitId: Long?,
    ) {
        val isTargetChanged = context.target?.selectionId != next.target?.selectionId
        val isSessionChanged = context.session != next.session
        if (isTargetChanged || isSessionChanged) {
            val problem = if (isTargetChanged) AppsProblem.TARGET_CHANGED else AppsProblem.MODULE_LOST
            list?.let { finishList(problem) }
            operations.values.toList().forEach { finishOperation(it, AppsOperationStage.UNCONFIRMED, problem) }
            dismissConfirmation()
            modules.clear()
            module = null
            readyModule = null
            nextRequestId = 1
            hasPageDemand = pageVisitId != null
            hasPackageDemand = false
            view = view.copy(apps = emptyList(), installations = emptyList())
        }
        if (visit != pageVisitId) {
            hasPageDemand = pageVisitId != null
            hasPackageDemand = false
        }
        visit = pageVisitId
        context = next
        view = view.copy(source = next.target)
    }

    private fun action(
        action: AppsAction,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        if (!isCurrentTarget(action)) {
            reject(AppsProblem.STALE_TARGET)
            return
        }
        view = view.copy(lastRejection = null)
        when (action) {
            is AppsAction.Refresh -> {
                if (list == null) startRefresh(time, work)
            }

            is AppsAction.Open -> {
                startOperation(AppsOperationKind.OPEN, action.packageName, null, time, work)
            }

            is AppsAction.Install -> {
                startOperation(
                    AppsOperationKind.INSTALL,
                    action.packageName,
                    action.url,
                    time,
                    work,
                )
            }

            is AppsAction.AskUninstall -> {
                askUninstall(action.packageName, time, work)
            }

            is AppsAction.ConfirmUninstall -> {
                confirmUninstall(action.confirmationId, time, work)
            }

            is AppsAction.DismissConfirmation -> {
                if (confirmation?.prompt?.id ==
                    action.confirmationId
                ) {
                    dismissConfirmation()
                }
            }

            is AppsAction.Cancel -> {
                if (list?.id == action.operationId) {
                    hasPackageDemand = false
                    finishList(AppsProblem.CANCELLED)
                }
                operations[action.operationId]?.let {
                    finishOperation(
                        it,
                        AppsOperationStage.CANCELLED,
                        AppsProblem.CANCELLED,
                    )
                }
            }
        }
    }

    private fun isCurrentTarget(action: AppsAction): Boolean {
        val expected =
            when (action) {
                is AppsAction.Refresh -> action.expectedSelectionId
                is AppsAction.Open -> action.expectedSelectionId
                is AppsAction.Install -> action.expectedSelectionId
                is AppsAction.AskUninstall -> action.expectedSelectionId
                else -> null
            }
        return expected == null || expected == context.target?.selectionId
    }

    private fun confirmUninstall(
        id: Long,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val pending = confirmation
        if (pending == null || pending.prompt.id != id || pending.module != readyModule) {
            reject(AppsProblem.STALE_TARGET)
            return
        }
        dismissConfirmation()
        if (time >= pending.deadline) {
            reject(AppsProblem.STALE_TARGET)
            return
        }
        startOperation(AppsOperationKind.UNINSTALL, pending.prompt.app.packageName, null, time, work)
    }

    private fun startRefresh(
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val session =
            context.session ?: run {
                reject(AppsProblem.NO_CONNECTION)
                return
            }
        val slot = reserve(session, true) ?: return
        hasPageDemand = false
        hasPackageDemand = false
        val request = ListRequest(nextId(), slot, time + 10_000, module)
        list = request
        view = view.copy(refresh = AppsRefresh.Running(request.id, readyModule == null), lastRejection = null)
        if (request.module == null) {
            sendListStep(request, Step.WAKE, work)
        } else if (readyModule == request.module) {
            sendListStep(request, Step.LIST, work)
        } else {
            sendListStep(request, Step.SYSTEM_INFO, work)
        }
        if (list === request) work.add { request.timer = resources.at(request.deadline) { emit(Deadline(request.id)) } }
    }

    private fun sendListStep(
        request: ListRequest,
        step: Step,
        work: MutableList<() -> Unit>,
    ) {
        val wireId =
            if (step == Step.WAKE) {
                0
            } else {
                requestId() ?: run {
                    finishList(AppsProblem.LIMIT_REACHED)
                    return
                }
            }
        request.step = step
        request.request = wireId
        request.isWriting = true
        if (step == Step.LIST) view = view.copy(refresh = AppsRefresh.Running(request.id, false))
        val ref = request.module
        val payload =
            when (step) {
                Step.SYSTEM_INFO -> RpmCodec.encode(RpmCodec.SYSTEM_REQUEST, wireId)
                Step.LIST -> RpmCodec.list(wireId, 100)
                else -> null
            }
        work.add {
            val completed: (IdcConnection.WriteResult) -> Unit = { emit(Written(request.id, step, wireId, it)) }
            if (step == Step.WAKE) {
                resources.command(request.slot, CmdLaunchSth(launchType = 1, action = RpmCodec.WAKE_ACTION), completed)
            } else {
                resources.module(request.slot, checkNotNull(ref), checkNotNull(payload), completed)
            }
        }
    }

    private fun startOperation(
        kind: AppsOperationKind,
        packageName: String,
        url: String?,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val ref =
            readyModule ?: run {
                reject(AppsProblem.NOT_READY)
                return
            }
        val session =
            context.session ?: run {
                reject(AppsProblem.NO_CONNECTION)
                return
            }
        val slot = reserve(session, false) ?: return
        val request =
            requestId() ?: run {
                resources.retire(slot)
                reject(AppsProblem.LIMIT_REACHED)
                return
            }
        val result =
            AppsOperation(nextId(), checkNotNull(context.target), packageName, kind, AppsOperationStage.SENDING)
        val operation = Operation(result, slot, ref, request, time + 10_000)
        operations[result.operationId] = operation
        publishOperation(result)
        val payload = RpmCodec.operation(kind, request, packageName, url)
        work.add {
            operation.timer = resources.at(operation.deadline) { emit(Deadline(result.operationId)) }
            resources.module(slot, ref, payload) { emit(Written(result.operationId, Step.OPERATION, request, it)) }
        }
    }

    private fun askUninstall(
        packageName: String,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val ref = readyModule
        if (ref == null) {
            reject(AppsProblem.NOT_READY)
            return
        }
        dismissConfirmation()
        val id = nextId()
        val app = view.apps.find { it.packageName == packageName } ?: TvApp(packageName)
        val prompt = UninstallConfirmation(id, checkNotNull(context.target), app)
        val pending = PendingConfirmation(prompt, ref, time + 30_000)
        confirmation = pending
        view = view.copy(confirmation = prompt)
        work.add { pending.timer = resources.at(pending.deadline) { emit(ConfirmationExpired(id)) } }
    }

    private fun observe(
        observation: ModuleObservation,
        work: MutableList<() -> Unit>,
    ) {
        if (observation.ref.session != context.session) return
        when (observation) {
            is ModuleObservation.Online -> {
                modules[observation.ref] = observation
                if (module == null) module = observation.ref
                val request = list
                if (request != null && request.module == null) request.module = module
                advanceList(work)
            }

            is ModuleObservation.Offline -> {
                modules.remove(observation.ref)
                if (module != observation.ref) return
                readyModule = null
                dismissConfirmation()
                list?.let { finishList(AppsProblem.MODULE_LOST) }
                operations.values.filter { it.module == observation.ref }.toList().forEach {
                    finishOperation(it, AppsOperationStage.UNCONFIRMED, AppsProblem.MODULE_LOST)
                }
                module = modules.keys.firstOrNull()
                hasPageDemand = visit != null
                hasPackageDemand = false
            }

            is ModuleObservation.Payload -> {
                receive(observation, work)
            }
        }
    }

    private fun receive(
        observation: ModuleObservation.Payload,
        work: MutableList<() -> Unit>,
    ) {
        if (observation.ref != module) return
        val message = RpmCodec.decode(observation.copyBytes()) ?: return
        val request = list
        val isListMatch = request != null && request.module == observation.ref && request.request == message.requestId
        if (isListMatch) receiveList(checkNotNull(request), message, work)
        if (message.type == RpmCodec.INSTALL_STATUS) observeInstallation(message)
        receiveOperation(observation.ref, message)
    }

    private fun receiveList(
        request: ListRequest,
        message: RpmCodec.Message,
        work: MutableList<() -> Unit>,
    ) {
        when (request.step) {
            Step.SYSTEM_INFO -> if (message.type == RpmCodec.SYSTEM_RESPONSE) request.hasSystemInfo = true
            Step.LIST -> if (message.type == RpmCodec.LIST_RESPONSE) acceptPage(request, message)
            else -> Unit
        }
        advanceList(work)
    }

    private fun acceptPage(
        request: ListRequest,
        message: RpmCodec.Message,
    ) {
        val apps =
            RpmCodec.apps(message) ?: run {
                finishList(AppsProblem.INVALID_RESPONSE)
                return
            }
        apps.forEach { request.apps[it.packageName] = it }
        if (request.apps.size > 1024) {
            finishList(AppsProblem.LIMIT_REACHED)
            return
        }
        request.isFinished = request.isFinished || message.flag("isFinished")
        request.isInterrupted = request.isInterrupted || message.flag("isInterrupt")
    }

    private fun receiveOperation(
        ref: ModuleRef,
        message: RpmCodec.Message,
    ) {
        val operation = operations.values.find { it.module == ref && it.request == message.requestId } ?: return
        val expected =
            when (operation.result.kind) {
                AppsOperationKind.OPEN -> RpmCodec.OPEN_RESPONSE
                AppsOperationKind.INSTALL -> RpmCodec.INSTALL_RESPONSE
                AppsOperationKind.UNINSTALL -> RpmCodec.UNINSTALL_RESPONSE
            }
        if (message.type != expected) return
        val code = message.int("result") ?: return
        val packageName = message.string("packageName")
        if (packageName.isNotEmpty() && packageName != operation.result.packageName) return
        val stage = operationStage(operation.result.kind, code)
        finishOperation(operation, stage, code = code)
        if (stage == AppsOperationStage.CONFIRMED &&
            operation.result.kind == AppsOperationKind.UNINSTALL
        ) {
            hasPackageDemand = true
        }
    }

    private fun operationStage(
        kind: AppsOperationKind,
        code: Int,
    ): AppsOperationStage {
        if (kind !=
            AppsOperationKind.INSTALL
        ) {
            return if (code ==
                0
            ) {
                AppsOperationStage.CONFIRMED
            } else {
                AppsOperationStage.REJECTED
            }
        }
        return when (code) {
            2 -> AppsOperationStage.DOWNLOAD_STARTED
            0 -> AppsOperationStage.ACKNOWLEDGED
            else -> AppsOperationStage.REJECTED
        }
    }

    private fun observeInstallation(message: RpmCodec.Message) {
        val packageName = RpmCodec.installedPackage(message)
        val status = RpmCodec.installationStatus(message.int("appStatus") ?: return)
        if (packageName.isBlank() || packageName.length > 256) return
        val observation = InstallationObservation(packageName, status, message.int("errorCode"))
        view =
            view.copy(
                installations =
                    (view.installations.filterNot { it.packageName == packageName } + observation).takeLast(
                        32,
                    ),
            )
        if (status == InstallationStatus.INSTALLED || status == InstallationStatus.UNINSTALLED) hasPackageDemand = true
    }

    private fun written(
        input: Written,
        work: MutableList<() -> Unit>,
    ) {
        val request = list
        if (request?.id == input.id && request.step == input.step && request.request == input.request) {
            request.isWriting = false
            when (input.result) {
                is IdcConnection.WriteResult.NotWritten -> finishList(AppsProblem.NOT_WRITTEN)
                is IdcConnection.WriteResult.Failed -> finishList(AppsProblem.UNCONFIRMED)
                is IdcConnection.WriteResult.Written -> advanceList(work)
            }
        }
        val operation = operations[input.id] ?: return
        when (input.result) {
            is IdcConnection.WriteResult.Written -> {
                publishOperation(
                    operation.result.copy(stage = AppsOperationStage.SENT),
                )
            }

            is IdcConnection.WriteResult.NotWritten -> {
                finishOperation(
                    operation,
                    AppsOperationStage.NOT_WRITTEN,
                    AppsProblem.NOT_WRITTEN,
                )
            }

            is IdcConnection.WriteResult.Failed -> {
                finishOperation(
                    operation,
                    AppsOperationStage.UNCONFIRMED,
                    AppsProblem.UNCONFIRMED,
                )
            }
        }
    }

    private fun advanceList(work: MutableList<() -> Unit>) {
        val request = list ?: return
        if (request.isWriting) return
        when (request.step) {
            Step.WAKE -> {
                if (request.module != null) sendListStep(request, Step.SYSTEM_INFO, work)
            }

            Step.SYSTEM_INFO -> {
                if (request.hasSystemInfo) {
                    readyModule = request.module
                    sendListStep(request, Step.LIST, work)
                }
            }

            Step.LIST -> {
                if (request.isFinished || request.isInterrupted) {
                    finishList(if (request.isInterrupted) AppsProblem.INTERRUPTED else null)
                }
            }

            Step.OPERATION -> {
                error("An operation cannot occupy the list slot")
            }
        }
    }

    private fun deadline(
        id: Long,
        time: Long,
        work: MutableList<() -> Unit>,
    ) {
        val request = list?.takeIf { it.id == id && time >= it.deadline }
        val operation = operations[id]?.takeIf { time >= it.deadline }
        if (request == null && operation == null) return
        if (request != null) finishList(AppsProblem.TIMEOUT)
        if (operation != null) finishOperation(operation, AppsOperationStage.UNCONFIRMED, AppsProblem.TIMEOUT)
        context.session?.let { session -> work.add { idc.suspectUnresponsive(session) } }
    }

    private fun finishList(problem: AppsProblem?) {
        val request = list ?: return
        list = null
        resources.retire(request.slot)
        request.timer?.cancel()
        view =
            view.copy(
                refresh = AppsRefresh.Finished(request.id, problem),
                apps =
                    if (problem ==
                        null
                    ) {
                        request.apps.values.sortedBy { it.appName.ifEmpty { it.packageName } }
                    } else {
                        view.apps
                    },
            )
    }

    private fun finishOperation(
        operation: Operation,
        stage: AppsOperationStage,
        problem: AppsProblem? = null,
        code: Int? = null,
    ) {
        operations.remove(operation.result.operationId)
        resources.retire(operation.slot)
        operation.timer?.cancel()
        publishOperation(operation.result.copy(stage = stage, resultCode = code, problem = problem))
    }

    private fun publishOperation(operation: AppsOperation) {
        val results = view.operations.filterNot { it.operationId == operation.operationId } + operation
        val (active, finished) = results.partition { it.operationId in operations }
        view = view.copy(operations = finished.takeLast(8) + active)
    }

    private fun dismissConfirmation() {
        confirmation?.timer?.cancel()
        confirmation = null
        view = view.copy(confirmation = null)
    }

    private fun reserve(
        session: app.tvlink.connection.IdcSessionRef,
        isList: Boolean,
    ): AppsResources.Slot? =
        when (val result = resources.reserve(session, isList)) {
            is AppsResources.Admission.Created -> {
                result.slot
            }

            is AppsResources.Admission.Rejected -> {
                reject(result.problem)
                null
            }
        }

    private fun readiness() =
        when {
            context.session == null -> AppsReadiness.NO_CONNECTION
            module == null -> AppsReadiness.WAITING_FOR_MODULE
            readyModule == module -> AppsReadiness.READY
            else -> AppsReadiness.WAITING_FOR_SYSTEM_INFO
        }

    private fun requestId(): Int? = if (nextRequestId > Int.MAX_VALUE) null else (nextRequestId++).toInt()

    private fun nextId(): Long {
        check(counter < Long.MAX_VALUE)
        return ++counter
    }

    private fun reject(problem: AppsProblem) {
        view = view.copy(lastRejection = problem)
    }

    fun afterCommit(update: AppsUpdate) {
        check(control.requireTurn() == update.turn && update.owner === this && previous === update)
        if (update.isCommitted) return
        update.isCommitted = true
        update.work.forEach { it() }
    }

    fun discard(input: AppsInput) {
        if (input is ModuleEvent) (input.observation as? ModuleObservation.Payload)?.close()
    }

    private fun closing() {
        hasPageDemand = false
        hasPackageDemand = false
        list?.let { finishList(AppsProblem.CANCELLED) }
        operations.values.toList().forEach {
            finishOperation(
                it,
                AppsOperationStage.UNCONFIRMED,
                AppsProblem.CANCELLED,
            )
        }
        dismissConfirmation()
        modules.clear()
        module = null
        readyModule = null
        context = IdcContext()
        view = view.copy(source = null, apps = emptyList(), installations = emptyList())
        beginClose()
    }

    fun beginClose() {
        isClosed = true
        subscription.close()
        resources.beginClose()
    }

    suspend fun close(deadline: Long): app.tvlink.coordination.CloseReport {
        beginClose()
        return resources.close(deadline)
    }

    suspend fun awaitStopped() = resources.awaitStopped()
}
