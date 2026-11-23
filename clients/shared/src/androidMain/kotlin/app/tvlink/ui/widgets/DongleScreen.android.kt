package app.tvlink.ui.widgets

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.tvlink.application.ProvisioningPage
import app.tvlink.dongle.DongleBlePairer
import app.tvlink.dongle.currentSsid
import app.tvlink.ui.AppViewModel
import app.tvlink.ui.icons.AppIcons

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase；expect/actual 及各调用点均依赖此名
@OptIn(ExperimentalMaterial3Api::class)
@Composable
actual fun DongleScreen(vm: AppViewModel) {
    val appView by vm.appView.collectAsState()
    val visitId = appView.dongleVisit ?: return
    val context = LocalContext.current
    var page by remember { mutableStateOf<ProvisioningPage?>(null) }
    val pairer = remember { DongleBlePairer(context.applicationContext) { page?.isActive() == true } }
    var phase by remember { mutableStateOf(DongleBlePairer.Phase.IDLE) }
    var phaseMsg by remember { mutableStateOf("") }
    val devices = remember { mutableStateListOf<DongleBlePairer.Candidate>() }
    var ssid by remember { mutableStateOf(currentSsid(context)) }
    var password by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<DongleBlePairer.Candidate?>(null) }
    val isPairing = phase == DongleBlePairer.Phase.PAIRING
    val isPaired = phase == DongleBlePairer.Phase.SUCCESS
    val isEditable = !isPairing && !isPaired
    val hasSelection = selected != null && ssid.isNotBlank()

    val permissions = remember { pairer.requiredPermissions() }
    val permLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { grants ->
            if (grants.values.all { it }) pairer.startScan()
        }

    DisposableEffect(pairer) {
        val owner = vm.openProvisioningPage(visitId) ?: return@DisposableEffect onDispose {}
        page = owner
        pairer.onPhase = { p, m ->
            phase = p
            phaseMsg = m
            if (p == DongleBlePairer.Phase.SUCCESS) {
                vm.findProvisionedDevice(owner)
            }
        }
        pairer.onFound = { devices.add(it) }
        permLauncher.launch(permissions)
        onDispose {
            owner.close()
            pairer.close()
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("魔投配网") },
            navigationIcon = {
                IconButton(onClick = { vm.navBack() }) {
                    Icon(AppIcons.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                IconButton(
                    onClick = {
                        devices.clear()
                        selected = null
                        pairer.startScan()
                    },
                    enabled = isEditable,
                ) { Icon(AppIcons.Refresh, contentDescription = "扫描") }
            },
        )

        Column(Modifier.fillMaxSize().padding(20.dp)) {
            Text(
                phaseMsg,
                color =
                    when (phase) {
                        DongleBlePairer.Phase.FAILED -> MaterialTheme.colorScheme.error
                        DongleBlePairer.Phase.SUCCESS -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
            Spacer(Modifier.height(8.dp))

            DongleCandidates(devices, selected, isEditable, Modifier.weight(1f)) { selected = it }

            OutlinedTextField(
                value = ssid,
                onValueChange = { ssid = it },
                label = { Text("Wi-Fi 名称 (SSID)") },
                singleLine = true,
                enabled = isEditable,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Wi-Fi 密码") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                enabled = isEditable,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            DonglePairAction(phase, hasSelection, onFind = { page?.let(vm::findProvisionedDevice) }) {
                val device = selected
                if (device != null && pairer.pair(device, ssid.trim(), password)) password = ""
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
private fun DonglePairAction(
    phase: DongleBlePairer.Phase,
    hasSelection: Boolean,
    onFind: () -> Unit,
    onPair: () -> Unit,
) {
    val isPaired = phase == DongleBlePairer.Phase.SUCCESS
    val isPairing = phase == DongleBlePairer.Phase.PAIRING
    Button(
        onClick = if (isPaired) onFind else onPair,
        enabled = isPaired || (!isPairing && hasSelection),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            when {
                isPaired -> "查找设备"
                isPairing -> "配网中…"
                else -> "开始配网"
            },
        )
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
private fun DongleCandidates(
    devices: List<DongleBlePairer.Candidate>,
    selected: DongleBlePairer.Candidate?,
    isEditable: Boolean,
    modifier: Modifier,
    onSelect: (DongleBlePairer.Candidate) -> Unit,
) {
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(devices, key = { it.address }) { device ->
            ElevatedCard(Modifier.fillMaxWidth().clickable(enabled = isEditable) { onSelect(device) }) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selected === device, onClick = null)
                    Spacer(Modifier.padding(6.dp))
                    Column {
                        Text(device.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            device.address,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
