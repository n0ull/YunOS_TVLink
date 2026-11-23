// Compose 约定可组合函数为 PascalCase，本文件含多个可组合函数，统一文件级抑制
@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.tvlink.apps.AppsAction
import app.tvlink.apps.AppsOperation
import app.tvlink.apps.AppsOperationStage
import app.tvlink.apps.AppsProblem
import app.tvlink.apps.AppsReadiness
import app.tvlink.apps.AppsRefresh
import app.tvlink.apps.AppsView
import app.tvlink.apps.InstallationStatus
import app.tvlink.apps.UninstallConfirmation
import app.tvlink.ui.AppViewModel
import app.tvlink.ui.icons.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(vm: AppViewModel) {
    val appView by vm.appView.collectAsState()
    val view = appView.apps
    val selectionId = view.source?.selectionId ?: appView.selection.selectionId
    var installUrl by remember(selectionId) { mutableStateOf("") }
    var installPkg by remember(selectionId) { mutableStateOf("") }
    var showInstall by remember(selectionId) { mutableStateOf(false) }
    val tvApps = view.apps

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("应用管理") },
            navigationIcon = {
                IconButton(onClick = { vm.navBack() }) {
                    Icon(AppIcons.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                IconButton(onClick = { vm.appsAction(AppsAction.Refresh(selectionId)) }) {
                    Icon(AppIcons.Refresh, contentDescription = "刷新")
                }
                IconButton(onClick = { showInstall = true }) {
                    Icon(AppIcons.Add, contentDescription = "按 URL 安装")
                }
            },
        )

        Text(
            "共 ${tvApps.size} 个应用",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )

        AppsStatus(view) { vm.appsAction(AppsAction.Cancel(it)) }

        LazyColumn(
            Modifier.padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tvApps, key = { it.packageName }) { app ->
                ElevatedCard(Modifier.fillMaxWidth()) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Text(app.appName.ifEmpty { app.packageName })
                        },
                        supportingContent = {
                            Text("${app.packageName}  ${app.versionName}")
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { vm.appsAction(AppsAction.Open(selectionId, app.packageName)) }) {
                                    Icon(AppIcons.OpenInNew, contentDescription = "打开")
                                }
                                IconButton(
                                    onClick = { vm.appsAction(AppsAction.AskUninstall(selectionId, app.packageName)) },
                                ) {
                                    Icon(
                                        AppIcons.Delete,
                                        contentDescription = "卸载",
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    if (showInstall) {
        InstallDialog(
            pkg = installPkg,
            url = installUrl,
            onPkgChange = { installPkg = it },
            onUrlChange = { installUrl = it },
            onInstall = {
                if (installPkg.isNotBlank() && installUrl.isNotBlank()) {
                    vm.appsAction(AppsAction.Install(selectionId, installPkg.trim(), installUrl.trim()))
                }
                showInstall = false
            },
            onDismiss = { showInstall = false },
        )
    }

    view.confirmation?.let { confirmation ->
        UninstallDialog(
            confirmation = confirmation,
            onConfirm = { vm.appsAction(AppsAction.ConfirmUninstall(confirmation.id)) },
            onDismiss = { vm.appsAction(AppsAction.DismissConfirmation(confirmation.id)) },
        )
    }
}

@Composable
private fun InstallDialog(
    pkg: String,
    url: String,
    onPkgChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("按 URL 安装应用") },
        text = {
            Column {
                OutlinedTextField(
                    value = pkg,
                    onValueChange = onPkgChange,
                    label = { Text("包名") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    label = { Text("APK 下载地址 (http/https)") },
                    singleLine = true,
                )
                Text(
                    "电视将自行下载并安装该 APK",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onInstall) { Text("安装") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun UninstallDialog(
    confirmation: UninstallConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("卸载应用") },
        text = {
            Text(
                "从 ${confirmation.source.description.name.ifEmpty {
                    confirmation.source.description.ip
                }} 卸载 ${confirmation.app.appName.ifEmpty { confirmation.app.packageName }}？",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("卸载", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun appsProblemText(problem: AppsProblem): String =
    when (problem) {
        AppsProblem.NO_CONNECTION -> "IDC 尚未连接"
        AppsProblem.NOT_READY -> "应用管理尚未就绪"
        AppsProblem.BUSY -> "上一项操作仍在结算，请稍后重试"
        AppsProblem.STALE_TARGET -> "操作已失效，请重新操作"
        AppsProblem.TARGET_CHANGED -> "设备已变化，请重新操作"
        AppsProblem.MODULE_LOST -> "电视应用管理通道已结束"
        AppsProblem.TIMEOUT -> "等待电视应答超时，结果未确认"
        AppsProblem.INTERRUPTED -> "电视中断列表返回，保留上次完整列表"
        AppsProblem.LIMIT_REACHED -> "返回列表超出本机接纳上限"
        AppsProblem.NOT_WRITTEN -> "请求未写出"
        AppsProblem.UNCONFIRMED -> "执行结果未确认"
        AppsProblem.CANCELLED -> "本地等待已取消"
        AppsProblem.INVALID_RESPONSE -> "电视返回的列表无法读取"
    }

@Composable
private fun AppsStatus(
    view: AppsView,
    onCancel: (Long) -> Unit,
) {
    val refresh = view.refresh
    val refreshProblem = (refresh as? AppsRefresh.Finished)?.problem
    val status =
        when {
            view.readiness == AppsReadiness.NO_CONNECTION -> "IDC 尚未连接"
            refresh is AppsRefresh.Running && refresh.isPreparing -> "正在准备电视应用管理"
            refresh is AppsRefresh.Running -> "正在读取应用列表"
            refreshProblem != null -> "列表读取未完成：${appsProblemText(refreshProblem)}"
            refresh is AppsRefresh.Finished && view.apps.isEmpty() -> "电视返回空列表"
            else -> null
        }
    status?.let {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(it, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            if (refresh is AppsRefresh.Running) {
                TextButton(onClick = { onCancel(refresh.operationId) }) { Text("停止等待") }
            }
        }
    }
    view.lastRejection?.let {
        Text("操作未接纳：${appsProblemText(it)}", modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    }
    view.operations.lastOrNull()?.let { operation ->
        val result = operationResult(operation)
        Text(
            "${operation.source.description.name.ifEmpty {
                operation.source.description.ip
            }} · ${operation.packageName}：$result",
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
    }

    view.installations.lastOrNull()?.let { observation ->
        val status = installationStatusText(observation.status)
        Text("${observation.packageName}：$status", modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    }
}

private fun operationResult(operation: AppsOperation): String =
    when (operation.stage) {
        AppsOperationStage.SENDING -> "正在发送"
        AppsOperationStage.SENT -> "请求已写出，电视结果待确认"
        AppsOperationStage.ACKNOWLEDGED -> "电视已应答，安装结果待观察"
        AppsOperationStage.DOWNLOAD_STARTED -> "电视已开始下载，安装结果待观察"
        AppsOperationStage.CONFIRMED -> "电视已确认请求"
        AppsOperationStage.REJECTED -> "电视拒绝请求 (${operation.resultCode})"
        AppsOperationStage.NOT_WRITTEN -> "请求未写出"
        AppsOperationStage.UNCONFIRMED -> "电视执行结果未确认"
        AppsOperationStage.CANCELLED -> "本地等待已取消，电视操作可能继续"
    }

private fun installationStatusText(status: InstallationStatus): String =
    when (status) {
        InstallationStatus.INSTALLED -> "观察到已安装"
        InstallationStatus.UNINSTALLED -> "观察到已卸载"
        InstallationStatus.FAILED -> "观察到安装失败"
        InstallationStatus.INSTALLING -> "正在安装"
        InstallationStatus.DOWNLOADING -> "正在下载"
        InstallationStatus.OTHER -> "收到安装状态更新"
    }
