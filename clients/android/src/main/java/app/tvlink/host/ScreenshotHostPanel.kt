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
import app.tvlink.app.ScreenshotView
import app.tvlink.app.TvLinkApp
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
@Suppress("FunctionNaming", "ktlint:standard:function-naming", "LongMethod") // Compose 约定可组合函数为 PascalCase
@Composable
fun ScreenshotPanel(
    app: TvLinkApp,
    screenshot: ScreenshotView,
) {
    val context = LocalContext.current
    var presentedFrame by remember { mutableStateOf<PresentedFrame?>(null) }
    var permissionDenied by remember { mutableStateOf(false) }
    var pendingSaveId by remember { mutableStateOf<Long?>(null) }
    var pendingSaveLease by remember { mutableStateOf<ScreenshotImageLease?>(null) }
    var isSavePending by remember { mutableStateOf(false) }
    val currentPendingLease by rememberUpdatedState(pendingSaveLease)
    DisposableEffect(Unit) {
        onDispose { currentPendingLease?.close() }
    }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val imageId = pendingSaveId
            pendingSaveId = null
            val waitLease = pendingSaveLease
            pendingSaveLease = null
            isSavePending = false
            try {
                if (granted) {
                    // Save while the waiting lease is still held: waiting(1) + save(1)
                    // fits the two-reader cap, and the pinned frame cannot have been
                    // evicted between the grant and the save.
                    imageId?.let { app.saveScreenshot(it) }
                } else if (imageId != null) {
                    permissionDenied = true
                }
            } finally {
                waitLease?.close()
            }
        }
    val displayedId = screenshot.displayedId
    LaunchedEffect(displayedId) {
        if (displayedId != null) {
            // The lease is captured into a variable before any suspension point after
            // acquisition, and the acquire itself runs non-cancellably, so a frame switch
            // or leaving the page can never strand an acquired lease without its close.
            // Until the replacement decodes, the previous presented frame stays up.
            var lease: ScreenshotImageLease? = null
            try {
                lease =
                    withContext(NonCancellable + Dispatchers.IO) {
                        app.acquireScreenshot(displayedId)
                    }
                val acquired = lease
                if (acquired != null) {
                    val decoded =
                        withContext(Dispatchers.IO) {
                            BitmapFactory.decodeByteArray(acquired.jpeg, 0, acquired.jpeg.size)
                        }
                    if (decoded != null) {
                        presentedFrame = PresentedFrame(displayedId, decoded.asImageBitmap())
                    }
                }
            } finally {
                lease?.close()
            }
        }
    }

    fun onSave() {
        val presented = presentedFrame ?: return
        permissionDenied = false
        val needsLegacyPermission =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
        if (needsLegacyPermission) {
            // Pin the presented frame before the system popup can interleave a newer
            // capture; the lease is released by the permission callback (or on dispose).
            // The copy is bounded by the single-frame cap, so it is safe on this thread.
            pendingSaveLease = app.acquireScreenshot(presented.imageId)
            pendingSaveId = presented.imageId
            isSavePending = true
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            app.saveScreenshot(presented.imageId)
        }
    }

    val canCapture =
        !screenshot.running &&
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
        ScreenshotProgress(app = app, screenshot = screenshot, permissionDenied = permissionDenied)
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
}
