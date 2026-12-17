package app.n0ull140.tvlink.host

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.MonotonicClock
import app.tvlink.app.RemoteMode
import app.tvlink.app.Screen
import app.tvlink.app.Severity
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp

private val LightColors =
    lightColorScheme(
        primary = Color(0xFF954609),
        background = Color(0xFFE9EAEE),
        surface = Color(0xFFF9F9FA),
        surfaceContainerHigh = Color(0xFFF9F9FA),
        surfaceContainerHighest = Color(0xFFF9F9FA),
        surfaceVariant = Color(0xFFDDDEE3),
        onSurface = Color(0xFF25262B),
        onSurfaceVariant = Color(0xFF595A62),
        onBackground = Color(0xFF25262B),
    )

/**
 * Host entry mounted by MainActivity. The ViewModel is the stable owner of the app,
 * platform services, media picker and multicast lock; this composition only renders
 * the current snapshot, launches SAF picks and presents notices. One [SnackbarHostState] follows the user across screens (S15).
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun TvLinkHost(viewModel: TvLinkHostViewModel) {
    val app = viewModel.app
    val services = viewModel.services
    // The SAF launcher lives at the host root (not inside the cast tab): switching
    // pages while the system picker is open must not lose the result callback.
    MediaPickerLauncher(picker = services.androidMediaPicker)
    val snapshot by app.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val headNotice = snapshot.notices.firstOrNull()
    val currentHeadNotice by rememberUpdatedState(headNotice)
    LaunchedEffect(headNotice?.id) {
        val notice = currentHeadNotice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = notice.text,
            duration = if (notice.severity == Severity.ERROR) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        app.acknowledgeNotice(notice.id)
    }
    val mainScreen = snapshot.screen as? Screen.Main
    val canGoBack = mainScreen != null && mainScreen.tab != Tab.REMOTE
    BackHandler(enabled = canGoBack) { app.back() }
    val remote = mainScreen?.tab == Tab.REMOTE
    val dark = remote || isSystemInDarkTheme()
    val colors = if (dark) RemoteColors else LightColors
    val gamepad = remote && snapshot.remote.mode == RemoteMode.JOYSTICK
    MaterialTheme(colorScheme = colors) {
        Scaffold(
            snackbarHost = { if (!remote) SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (mainScreen != null && !gamepad) MainTabRow(mainScreen.tab, app::openTab)
            },
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                if (mainScreen != null) {
                    ConnectedScreen(
                        snapshot = snapshot,
                        app = app,
                        clock = services.clock,
                    )
                } else {
                    DevicePickerScreen(snapshot, app, services.clock)
                }
                // The scaffold's bottom snackbar intercepts Back, Home and Menu on the remote.
                if (remote) SnackbarHost(snackbarHostState, Modifier.align(Alignment.TopCenter))
            }
        }
    }
}

/**
 * Launches the system picker for the app's in-flight request at the host root and
 * delivers the result tagged with the request that actually owns the launch, so a
 * stale result (picker opened for a cancelled/superseded pick) is dropped instead
 * of completing a later pick.
 *
 * Launch ownership lives in the stable [AndroidMediaPicker]: this composition only
 * claims a launch the owner has not granted yet. An Activity rebuild re-runs this
 * effect but the claim fails for the already-launched request, so the same
 * unfinished request is never launched twice; a logically cancelled request keeps
 * the native occupancy until its late callback arrives, and only then may the
 * queued next request claim the launch. The occupied-request effect key makes
 * that freeing re-run this effect for the queued request.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun MediaPickerLauncher(picker: AndroidMediaPicker) {
    val pendingPick by picker.pendingPick.collectAsState()
    val nativeOccupiedPick by picker.nativeOccupiedPick.collectAsState()
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            picker.deliverNativeResult(uri)
        }
    LaunchedEffect(pendingPick, nativeOccupiedPick) {
        val pick = pendingPick ?: return@LaunchedEffect
        if (!picker.tryClaimLaunch(pick.requestId)) return@LaunchedEffect
        try {
            launcher.launch(pickerMime(pick.kind))
        } catch (_: Exception) {
            picker.deliver(pick.requestId, null)
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ConnectedScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    val mainScreen = snapshot.screen as Screen.Main
    var leftHand by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("remote", Context.MODE_PRIVATE) }
    var order by remember(preferences) {
        mutableStateOf(savedBackPosition(preferences.getString(BACK_POSITION, null)))
    }
    val page = Modifier.fillMaxSize().background(pageBackdrop()).padding(horizontal = 16.dp, vertical = 8.dp)
    when (mainScreen.tab) {
        Tab.REMOTE -> {
            RemoteScreen(snapshot, app, clock, leftHand, order, onSwap = { leftHand = !leftHand })
        }

        Tab.CAST -> {
            Column(page) {
                var showDevice by remember { mutableStateOf(false) }
                DeviceButton(snapshot, Modifier.fillMaxWidth()) { showDevice = true }
                if (showDevice) DeviceSheet(snapshot, app, clock) { showDevice = false }
                CastHostPanel(
                    app = app,
                    cast = snapshot.cast,
                    canPick = snapshot.idc.phase == ChannelPhase.CONNECTED,
                )
            }
        }

        Tab.SETTINGS -> {
            SettingsScreen(snapshot, app, clock, leftHand, order) {
                order = it
                preferences.edit { putString(BACK_POSITION, it.name) }
            }
        }
    }
}

private const val BACK_POSITION = "back_position"

internal fun savedBackPosition(value: String?): BackPosition =
    BackPosition.entries.firstOrNull { it.name == value } ?: BackPosition.FOLLOW
