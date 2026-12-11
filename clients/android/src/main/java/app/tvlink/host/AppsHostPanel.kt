package app.tvlink.host

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tvlink.app.AppsAction
import app.tvlink.app.AppsOperation
import app.tvlink.app.AppsOperationKind
import app.tvlink.app.AppsReadiness
import app.tvlink.app.AppsStage
import app.tvlink.app.AppsView
import app.tvlink.app.TvLinkApp

/**
 * Application-management page: the readiness reason gates every action, the
 * uninstall confirmation shows its source device and live countdown, and the
 * install dialog stays open with an inline error until the input is valid.
 * Operation rows are the in-flight operations followed by the recently
 * finished ones; cancelling stops the local wait only.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming", "LongMethod") // Compose 约定可组合函数为 PascalCase
@Composable
fun AppsPanel(
    app: TvLinkApp,
    apps: AppsView,
    deviceName: String,
    selectionId: Long,
) {
    val isReady = apps.readiness == AppsReadiness.READY
    var installPackage by remember(apps.installDialogOpen) { mutableStateOf("") }
    var installUrl by remember(apps.installDialogOpen) { mutableStateOf("") }
    // The selection the install dialog was opened under; a switch while it is up
    // makes the eventual submit stale instead of silently retargeting it.
    val installSelectionId = remember(apps.installDialogOpen) { selectionId }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .verticalScroll(rememberScrollState()),
    ) {
        Text("应用管理")
        AppsReadinessText(readiness = apps.readiness)
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Button(
                onClick = { app.apps(AppsAction.Refresh(selectionId)) },
                // A failed system-info read stays recoverable: Refresh remains
                // enabled to retry it instead of stranding the page on waiting.
                enabled = isReady || apps.canRetrySystemInfo,
                modifier = Modifier.weight(1f),
            ) {
                Text("刷新")
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = { app.openInstallDialog() },
                enabled = isReady,
                modifier = Modifier.weight(1f),
            ) {
                Text("安装")
            }
        }

        if (apps.apps.isEmpty()) {
            Text("暂无应用", modifier = Modifier.padding(top = 12.dp))
        }
        apps.apps.forEach { tvApp ->
            val displayName = tvApp.name.ifBlank { tvApp.packageName }
            Card(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(displayName)
                    Text(tvApp.packageName)
                    if (tvApp.versionName.isNotBlank()) {
                        Text("版本：${tvApp.versionName}")
                    }
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Button(
                            onClick = { app.apps(AppsAction.Open(tvApp.packageName, selectionId)) },
                            enabled = isReady,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("打开")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { app.apps(AppsAction.AskUninstall(tvApp.packageName, selectionId)) },
                            enabled = isReady,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("卸载")
                        }
                    }
                }
            }
        }

        Text("操作状态", modifier = Modifier.padding(top = 16.dp))
        if (apps.operations.isEmpty()) {
            Text("暂无操作", modifier = Modifier.padding(top = 8.dp))
        }
        // Cancel is global (it stops every local wait), so one clear button serves
        // all rows instead of a repeated per-row control with the same effect.
        val hasInFlightOperation =
            apps.operations.any { operation ->
                operation.stage == AppsStage.SENDING || operation.stage == AppsStage.SENT
            }
        if (hasInFlightOperation) {
            Button(
                onClick = { app.apps(AppsAction.Cancel) },
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Text("取消全部等待")
            }
        }
        apps.operations.forEach { operation ->
            AppsOperationRow(operation = operation)
        }
        Spacer(modifier = Modifier.height(16.dp))
    }

    val confirmation = apps.confirmation
    if (confirmation != null) {
        val confirmedApp =
            apps.apps.firstOrNull { candidate -> candidate.packageName == confirmation.packageName }
        val confirmedName = confirmedApp?.name?.ifBlank { confirmedApp.packageName } ?: confirmation.packageName
        val remainingSeconds = (confirmation.remainingMillis + 999) / 1000
        AlertDialog(
            onDismissRequest = { app.apps(AppsAction.DismissUninstall(confirmation.id)) },
            title = { Text("卸载应用") },
            text = {
                Column {
                    Text("$confirmedName（${confirmation.packageName}）")
                    Text("来源设备：${deviceName.ifBlank { "当前电视" }}")
                    Text("卸载后将无法恢复此应用。")
                    Text("$remainingSeconds 秒后过期")
                }
            },
            confirmButton = {
                Button(onClick = { app.apps(AppsAction.ConfirmUninstall(confirmation.id)) }) {
                    Text("卸载")
                }
            },
            dismissButton = {
                TextButton(onClick = { app.apps(AppsAction.DismissUninstall(confirmation.id)) }) {
                    Text("取消")
                }
            },
        )
    }

    if (apps.installDialogOpen) {
        AlertDialog(
            onDismissRequest = { app.dismissInstallDialog() },
            title = { Text("安装应用") },
            text = {
                Column {
                    OutlinedTextField(
                        value = installPackage,
                        onValueChange = { installPackage = it },
                        label = { Text("包名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = installUrl,
                        onValueChange = { installUrl = it },
                        label = { Text("APK 地址（http/https）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    apps.installError?.let { errorText ->
                        Text(
                            text = errorText,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { app.submitInstall(installPackage, installUrl, installSelectionId) }) {
                    Text("提交")
                }
            },
            dismissButton = {
                TextButton(onClick = { app.dismissInstallDialog() }) {
                    Text("取消")
                }
            },
        )
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun AppsReadinessText(readiness: AppsReadiness) {
    val text =
        when (readiness) {
            AppsReadiness.NO_CONNECTION -> "电视控制通道不可用"
            AppsReadiness.WAITING_FOR_MODULE -> "等待电视应用模块，可能需要先唤醒电视端应用服务"
            AppsReadiness.WAITING_FOR_SYSTEM_INFO -> "等待系统信息"
            AppsReadiness.LOADING -> "正在读取应用列表"
            AppsReadiness.UNSUPPORTED -> "电视不支持应用管理"
            AppsReadiness.READY -> null
        }
    if (text != null) {
        Text(text = text, modifier = Modifier.padding(top = 8.dp))
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun AppsOperationRow(operation: AppsOperation) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(
            text = "${operation.kind.label()} ${operation.packageName}：${operation.stage.label()}",
            modifier = Modifier.weight(1f),
        )
    }
}

private fun AppsOperationKind.label(): String =
    when (this) {
        AppsOperationKind.OPEN -> "打开"
        AppsOperationKind.INSTALL -> "安装"
        AppsOperationKind.UNINSTALL -> "卸载"
    }

private fun AppsStage.label(): String =
    when (this) {
        AppsStage.SENDING -> "发送中"
        AppsStage.SENT -> "已发送，等待电视响应"
        AppsStage.ACKNOWLEDGED -> "电视已确认"
        AppsStage.DOWNLOAD_STARTED -> "下载已开始"
        AppsStage.CONFIRMED -> "已完成"
        AppsStage.REJECTED -> "已被电视拒绝"
        AppsStage.NOT_WRITTEN -> "未发送"
        AppsStage.UNCONFIRMED -> "结果未确认"
        AppsStage.CANCELLED -> "已取消本地等待，电视端操作可能继续"
        AppsStage.UNINSTALLED -> "已卸载"
    }
