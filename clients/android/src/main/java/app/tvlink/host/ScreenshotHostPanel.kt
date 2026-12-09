package app.tvlink.host

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.tvlink.app.CaptureAvailability
import app.tvlink.app.ScreenshotImageLease
import app.tvlink.app.ScreenshotPinLease
import app.tvlink.app.ScreenshotView
import app.tvlink.app.TvLinkApp
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The frame actually on screen: its bitmap and the image id it was decoded from,
 * swapped together so the preview and the save target can never disagree.
 */
private data class PresentedFrame(
    val imageId: Long,
    val bitmap: ImageBitmap,
)

/** Mirrors the screenshot service quota: two unfinished capture groups at most. */
private const val MAX_ACTIVE_CAPTURE_GROUPS = 2

/**
 * Screenshot page: single/burst capture with progress and end reason, plus a preview
 * that decodes the displayed frame off the main thread under a read lease.
 *
 * Preview submission contract: the previously presented frame stays on screen while
 * the next candidate decodes (no blank flash), then [PresentedFrame] is replaced
 * atomically. Save is enabled only for a presented frame and writes exactly its id.
 * On Android 6-9 the legacy write permission is requested first; while the system
 * popup is pending, a read lease pins the presented frame so a newer capture cannot
 * evict it, and on grant the save runs before that waiting lease is released.
 */
@Suppress(
    "FunctionNaming",
    "ktlint:standard:function-naming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "InjectDispatcher",
) // Compose 约定可组合函数为 PascalCase；租约/权限状态机集中在此面板。
// Blocking preview decode/save runs on the host-owned IO pool (ADR 0001); the
// dispatcher is a platform choice of the host, not an injected domain dependency.
@Composable
fun ScreenshotPanel(
    app: TvLinkApp,
    screenshot: ScreenshotView,
) {
    val context = LocalContext.current
    var presentedFrame by remember { mutableStateOf<PresentedFrame?>(null) }
    var permissionDenied by remember { mutableStateOf(false) }
    var saveExpired by remember { mutableStateOf(false) }
    var pendingSaveId by remember { mutableStateOf<Long?>(null) }
    var pendingSavePin by remember { mutableStateOf<ScreenshotPinLease?>(null) }
    var isSavePending by remember { mutableStateOf(false) }
    val activeDecodeLease = remember { AtomicReference<ScreenshotImageLease?>(null) }
    // Owns the presented pin across dispatcher hops: candidate pins are offered
    // into its AtomicReference inside NonCancellable, so dispose/finally below
    // can always close a pin acquired while travelling between dispatchers.
    val previewHandoff = remember { ScreenshotPreviewHandoff() }
    val currentPendingPin by rememberUpdatedState(pendingSavePin)
    DisposableEffect(Unit) {
        onDispose {
            // Belt and braces beside each effect's finally: nothing acquired while
            // travelling between dispatchers may outlive the panel.
            activeDecodeLease.getAndSet(null)?.close()
            currentPendingPin?.close()
            previewHandoff.dispose()
        }
    }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val imageId = pendingSaveId
            pendingSaveId = null
            val pin = pendingSavePin
            pendingSavePin = null
            isSavePending = false
            try {
                if (granted) {
                    // Save while the pin is still held: a pin occupies no read slot,
                    // so the save reader fits beside any in-flight decode, and the
                    // presented frame cannot have been evicted since the tap.
                    imageId?.let { app.saveScreenshot(it) }
                } else if (imageId != null) {
                    permissionDenied = true
                }
            } finally {
                pin?.close()
            }
        }
    val latestId = screenshot.latestId
    val presentedId = presentedFrame?.imageId
    LaunchedEffect(latestId, presentedId) {
        // Decode is driven by latestId, not displayedId: the presented frame's
        // pin holds displayedId back while that frame is on screen, so keying
        // this effect on displayedId would never decode the next frame.
        // nextCandidate stops here once the presented frame is the latest.
        val candidateId = previewHandoff.nextCandidate(latestId, presentedId) ?: return@LaunchedEffect
        val effectGeneration = previewHandoff.begin() ?: return@LaunchedEffect
        // The lease is written into an AtomicReference inside NonCancellable,
        // before any suspension back towards Main, so a cancel on the
        // dispatcher switch can never discard a just-acquired lease before
        // assignment: the finally below (and the panel DisposableEffect)
        // always observes and closes it. Capacity is therefore restored.
        val leaseRef = AtomicReference<ScreenshotImageLease?>(null)
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                val acquired = app.acquireScreenshot(candidateId)
                leaseRef.set(acquired)
                if (acquired != null) activeDecodeLease.set(acquired)
            }
            val acquired = leaseRef.get()
            if (acquired != null) {
                val decoded =
                    withContext(Dispatchers.IO) {
                        BitmapFactory.decodeByteArray(acquired.jpeg, 0, acquired.jpeg.size)
                    }
                if (decoded != null) {
                    // Pin before releasing the decode lease: the frame being
                    // presented can never be evicted between decode and the
                    // swap, and after the swap the pin (no read slot) keeps
                    // the visible frame saveable while the next frame decodes.
                    // The pin is offered into the handoff's outer AtomicReference
                    // inside this same NonCancellable block, before returning
                    // towards Main: if the panel disposed or a newer effect
                    // superseded this one meanwhile, offerPin closes the pin at
                    // once instead of leaving it for anyone to adopt or leak.
                    withContext(NonCancellable + Dispatchers.IO) {
                        val pin = app.pinScreenshot(candidateId)
                        if (pin != null) previewHandoff.offerPin(effectGeneration, pin)
                    }
                    // Generation/aliveness re-checked inside adopt; only a still
                    // current adoption swaps frame and presented pin together,
                    // and only then is the previous frame's pin closed.
                    val adoption = previewHandoff.adopt(effectGeneration)
                    if (adoption != null) {
                        presentedFrame = PresentedFrame(candidateId, decoded.asImageBitmap())
                        adoption.previousPin?.close()
                    }
                }
            }
        } finally {
            // An offered-but-unadopted candidate (cancel or dispose landed between
            // offer and adopt) is closed here; a no-op once adopted, disposed, or
            // superseded by a newer effect's begin().
            previewHandoff.releaseCandidate(effectGeneration)
            val lease = leaseRef.getAndSet(null)
            if (lease != null) activeDecodeLease.compareAndSet(lease, null)
            lease?.close()
        }
    }
    // The presented frame changed while a legacy permission wait was pending:
    // abandon that wait and release its pin instead of saving an unseen frame.
    // (The permission callback then finds no pending id and saves nothing.)
    LaunchedEffect(presentedFrame?.imageId) {
        val pendingId = pendingSaveId
        if (pendingId != null && pendingId != presentedFrame?.imageId) {
            pendingSaveId = null
            isSavePending = false
            val pin = pendingSavePin
            pendingSavePin = null
            pin?.close()
        }
    }

    fun onSave() {
        val presented = presentedFrame ?: return
        permissionDenied = false
        saveExpired = false
        val needsLegacyPermission =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
        if (needsLegacyPermission) {
            // Confirm the save pin first; without it no system popup is ever shown.
            val pin = app.pinScreenshot(presented.imageId)
            if (pin == null) {
                saveExpired = true
                return
            }
            pendingSavePin = pin
            pendingSaveId = presented.imageId
            isSavePending = true
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            app.saveScreenshot(presented.imageId)
        }
    }

    // The service allows two unfinished capture groups; only a full quota (or a
    // genuinely unavailable channel) disables new captures, not one running group.
    val canCapture =
        screenshot.activeGroups < MAX_ACTIVE_CAPTURE_GROUPS &&
            screenshot.availability in setOf(CaptureAvailability.AVAILABLE, CaptureAvailability.UNKNOWN)
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text("电视截屏")
        ScreenshotPreviewBox(bitmap = presentedFrame?.bitmap)
        ScreenshotAvailabilityText(availability = screenshot.availability)
        ScreenshotActionRow(
            app = app,
            canCapture = canCapture,
            presentedFrame = presentedFrame,
            isSavePending = isSavePending,
            onSave = { onSave() },
        )
        ScreenshotProgress(
            app = app,
            screenshot = screenshot,
            permissionDenied = permissionDenied,
            saveExpired = saveExpired,
        )
    }
}

/** Decoded preview surface; the bitmap arrives already decoded off the main thread. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ScreenshotPreviewBox(bitmap: ImageBitmap?) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .height(200.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap = bitmap, contentDescription = "电视截图", modifier = Modifier.fillMaxSize())
        } else {
            Text("还没有截图，点击截屏按钮获取电视画面")
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ScreenshotAvailabilityText(availability: CaptureAvailability) {
    when (availability) {
        CaptureAvailability.UNSUPPORTED -> {
            Text("电视版本不支持截屏", modifier = Modifier.padding(top = 8.dp))
        }

        CaptureAvailability.UNKNOWN -> {
            Text("能力未知，可尝试", modifier = Modifier.padding(top = 8.dp))
        }

        CaptureAvailability.NO_CONNECTION -> {
            Text("电视控制通道不可用", modifier = Modifier.padding(top = 8.dp))
        }

        CaptureAvailability.AVAILABLE -> {}
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ScreenshotActionRow(
    app: TvLinkApp,
    canCapture: Boolean,
    presentedFrame: PresentedFrame?,
    isSavePending: Boolean,
    onSave: () -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Button(onClick = { app.capture(burst = false) }, enabled = canCapture, modifier = Modifier.weight(1f)) {
            Text("截屏")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = { app.capture(burst = true) }, enabled = canCapture, modifier = Modifier.weight(1f)) {
            Text("连拍 ×5")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(
            onClick = onSave,
            enabled = presentedFrame != null && !isSavePending,
            modifier = Modifier.weight(1f),
        ) {
            Text("保存")
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ScreenshotProgress(
    app: TvLinkApp,
    screenshot: ScreenshotView,
    permissionDenied: Boolean,
    saveExpired: Boolean = false,
) {
    if (screenshot.planned > 0) {
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("已收到 ${screenshot.received}/${screenshot.planned}", modifier = Modifier.weight(1f))
            if (screenshot.running) {
                TextButton(onClick = { app.cancelCapture() }) {
                    Text("取消")
                }
            }
        }
    }
    screenshot.endReason?.let { reason ->
        Text(text = "结束原因：$reason", modifier = Modifier.padding(top = 8.dp))
    }
    if (permissionDenied) {
        Text(text = "未获得写外部存储权限，截图未保存", modifier = Modifier.padding(top = 8.dp))
    }
    if (saveExpired) {
        Text(text = "截图已过期，无法保存", modifier = Modifier.padding(top = 8.dp))
    }
}
