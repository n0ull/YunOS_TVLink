package app.tvlink.apps

import app.tvlink.connection.SelectedTarget
import java.net.URI

data class TvApp(
    val packageName: String,
    val appName: String = "",
    val versionName: String = "",
    val versionCode: Long = 0,
)

sealed interface AppsAction {
    data class Refresh(
        val expectedSelectionId: Long,
    ) : AppsAction

    data class Open(
        val expectedSelectionId: Long,
        val packageName: String,
    ) : AppsAction

    data class Install(
        val expectedSelectionId: Long,
        val packageName: String,
        val url: String,
    ) : AppsAction

    data class AskUninstall(
        val expectedSelectionId: Long,
        val packageName: String,
    ) : AppsAction

    data class ConfirmUninstall(
        val confirmationId: Long,
    ) : AppsAction

    data class DismissConfirmation(
        val confirmationId: Long,
    ) : AppsAction

    data class Cancel(
        val operationId: Long,
    ) : AppsAction
}

enum class AppsReadiness { NO_CONNECTION, WAITING_FOR_MODULE, WAITING_FOR_SYSTEM_INFO, READY }

enum class AppsProblem {
    NO_CONNECTION,
    NOT_READY,
    BUSY,
    STALE_TARGET,
    MODULE_LOST,
    TIMEOUT,
    INTERRUPTED,
    LIMIT_REACHED,
    NOT_WRITTEN,
    UNCONFIRMED,
    CANCELLED,
    TARGET_CHANGED,
    INVALID_RESPONSE,
}

sealed interface AppsRefresh {
    data object Idle : AppsRefresh

    data class Running(
        val operationId: Long,
        val isPreparing: Boolean,
    ) : AppsRefresh

    data class Finished(
        val operationId: Long,
        val problem: AppsProblem? = null,
    ) : AppsRefresh
}

enum class AppsOperationKind { OPEN, INSTALL, UNINSTALL }

enum class AppsOperationStage {
    SENDING,
    SENT,
    ACKNOWLEDGED,
    DOWNLOAD_STARTED,
    CONFIRMED,
    REJECTED,
    NOT_WRITTEN,
    UNCONFIRMED,
    CANCELLED,
}

data class AppsOperation(
    val operationId: Long,
    val source: SelectedTarget,
    val packageName: String,
    val kind: AppsOperationKind,
    val stage: AppsOperationStage,
    val resultCode: Int? = null,
    val problem: AppsProblem? = null,
)

data class UninstallConfirmation(
    val id: Long,
    val source: SelectedTarget,
    val app: TvApp,
)

enum class InstallationStatus { INSTALLING, DOWNLOADING, INSTALLED, FAILED, UNINSTALLED, OTHER }

data class InstallationObservation(
    val packageName: String,
    val status: InstallationStatus,
    val errorCode: Int?,
)

data class AppsView(
    val source: SelectedTarget? = null,
    val readiness: AppsReadiness = AppsReadiness.NO_CONNECTION,
    val apps: List<TvApp> = emptyList(),
    val refresh: AppsRefresh = AppsRefresh.Idle,
    val confirmation: UninstallConfirmation? = null,
    val operations: List<AppsOperation> = emptyList(),
    val installations: List<InstallationObservation> = emptyList(),
    val lastRejection: AppsProblem? = null,
)

fun isValidAppsAction(action: AppsAction): Boolean =
    when (action) {
        is AppsAction.Open -> validPackage(action.packageName)
        is AppsAction.AskUninstall -> validPackage(action.packageName)
        is AppsAction.Install -> validPackage(action.packageName) && validInstallUrl(action.url)
        else -> true
    }

private fun validPackage(value: String): Boolean =
    value.isNotBlank() &&
        value.length <= 256 &&
        value.toByteArray(Charsets.UTF_8).size <= 256 &&
        value.none { it.isISOControl() }

private fun validInstallUrl(value: String): Boolean {
    if (value.length > 8192 || value.toByteArray(Charsets.UTF_8).size > 8192) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    val isHttp = uri.scheme?.lowercase() in setOf("http", "https")
    return isHttp && !uri.host.isNullOrEmpty() && uri.userInfo == null
}
