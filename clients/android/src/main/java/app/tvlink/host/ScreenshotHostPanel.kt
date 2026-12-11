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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.tvlink.app.CaptureAvailability
import app.tvlink.app.ScreenshotView
import app.tvlink.app.TvLinkApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class PresentedFrame(
    val imageId: Long,
    val bitmap: ImageBitmap,
)

private const val MAX_ACTIVE_CAPTURE_GROUPS = 2

/**
 * Screenshot page (S11): single/burst capture with progress and end reason, off-main-thread
 * preview decode, and save of the exact presented frame.
 */
@Suppress(
    "FunctionNaming",
    "ktlint:standard:function-naming",
    "InjectDispatcher",
    "CyclomaticComplexMethod",
)
@Composable
fun ScreenshotPanel(
    app: TvLinkApp,
    screenshot: ScreenshotView,
) {
    val context = LocalContext.current
    var presentedFrame by remember { mutableStateOf<PresentedFrame?>(null) }
    var permissionDenied by remember { mutableStateOf(false) }
    var pendingSaveId by remember { mutableStateOf<Long?>(null) }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val imageId = pendingSaveId
            pendingSaveId = null
            if (granted) {
                imageId?.let { app.saveScreenshot(it) }
            } else if (imageId != null) {
                permissionDenied = true
            }
        }

    val latestId = screenshot.latestId
    LaunchedEffect(latestId) {
        val candidateId = latestId ?: return@LaunchedEffect
        if (presentedFrame?.imageId == candidateId) return@LaunchedEffect
        val decoded =
            withContext(Dispatchers.IO) {
                val bytes = app.screenshotBytes(candidateId) ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        if (decoded != null) {
            presentedFrame = PresentedFrame(candidateId, decoded.asImageBitmap())
            app.displayScreenshot(candidateId)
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
            pendingSaveId = presented.imageId
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            app.saveScreenshot(presented.imageId)
        }
    }

    val canCapture =
        screenshot.activeGroups < MAX_ACTIVE_CAPTURE_GROUPS &&
            screenshot.availability in setOf(CaptureAvailability.AVAILABLE, CaptureAvailability.UNKNOWN)
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text("电视截屏")
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .height(200.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = presentedFrame?.bitmap
            if (bitmap != null) {
                Image(bitmap = bitmap, contentDescription = "电视截图", modifier = Modifier.fillMaxSize())
            } else {
                Text("还没有截图，点击截屏按钮获取电视画面")
            }
        }
        when (screenshot.availability) {
            CaptureAvailability.UNSUPPORTED -> Text("电视版本不支持截屏", modifier = Modifier.padding(top = 8.dp))
            CaptureAvailability.UNKNOWN -> Text("能力未知，可尝试", modifier = Modifier.padding(top = 8.dp))
            CaptureAvailability.NO_CONNECTION -> Text("电视控制通道不可用", modifier = Modifier.padding(top = 8.dp))
            CaptureAvailability.AVAILABLE -> Unit
        }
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
                onClick = ::onSave,
                enabled = presentedFrame != null && pendingSaveId == null,
                modifier = Modifier.weight(1f),
            ) {
                Text("保存")
            }
        }
        if (screenshot.planned > 0) {
            Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text("已收到 ${screenshot.received}/${screenshot.planned}", modifier = Modifier.weight(1f))
                if (screenshot.running) {
                    TextButton(onClick = { app.cancelCapture() }) { Text("取消") }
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
}
