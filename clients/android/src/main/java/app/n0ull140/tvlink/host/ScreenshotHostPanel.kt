@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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

@Suppress("InjectDispatcher")
@Composable
internal fun ScreenshotSheet(
    app: TvLinkApp,
    shot: ScreenshotView,
    previousShot: Long?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var frame by remember { mutableStateOf<PresentedFrame?>(null) }
    var failedPreview by remember { mutableStateOf<Long?>(null) }
    var enlarged by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    var pendingSaveId by rememberSaveable { mutableStateOf<Long?>(null) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val id = pendingSaveId
            pendingSaveId = null
            permissionDenied = !granted
            if (granted && id != null) app.saveScreenshot(id)
        }

    // Keep the displayed frame pinned while looking at it or waiting for Android's permission dialog.
    val latest = shot.latestId?.takeUnless { it == previousShot || enlarged || pendingSaveId != null }
    LaunchedEffect(latest) {
        if (latest == null || latest == frame?.imageId) return@LaunchedEffect
        val bitmap =
            withContext(Dispatchers.IO) {
                val bytes = app.screenshotBytes(latest) ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        if (bitmap == null) {
            failedPreview = latest
            return@LaunchedEffect
        }
        frame = PresentedFrame(latest, bitmap.asImageBitmap())
        app.displayScreenshot(latest)
    }

    val shown = frame
    RemoteSheet("电视截屏", onClose, status = shot.progressLabel(failedPreview)) {
        ScreenshotPreview(shown?.bitmap, shot.running) { enlarged = true }
        val problem = shot.problemText(permissionDenied)
        if (problem != null) {
            Text(problem, Modifier.padding(top = 8.dp), fontSize = 13.sp, color = RemoteColors.onSurfaceVariant)
        }
        Spacer(Modifier.height(24.dp))
        CaptureActions(app, shot, shown?.imageId, pendingSaveId != null) { id ->
            permissionDenied = false
            val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(context, write) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingSaveId = id
                permission.launch(write)
            } else {
                app.saveScreenshot(id)
            }
        }
    }
    if (enlarged && shown != null) {
        Dialog(
            onDismissRequest = { enlarged = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Image(
                shown.bitmap,
                "电视截图",
                Modifier.fillMaxSize().background(Color.Black).clickable(onClickLabel = "关闭大图") { enlarged = false },
            )
        }
    }
}

private fun ScreenshotView.problemText(permissionDenied: Boolean): String? =
    when {
        permissionDenied -> "未获得写外部存储权限，截图未保存"
        saveError != null -> saveError
        availability == CaptureAvailability.NO_CONNECTION -> "电视控制通道不可用"
        availability == CaptureAvailability.UNSUPPORTED -> "电视版本不支持截屏"
        availability == CaptureAvailability.UNKNOWN -> "能力未知，可尝试"
        else -> null
    }

internal fun ScreenshotView.progressLabel(failedPreviewId: Long? = null): String? {
    val count = "$received / $planned"
    return when {
        planned == 0 -> null
        running && planned == 1 -> "正在截取…"
        running -> "连拍 $count"
        failedPreviewId != null && failedPreviewId == latestId -> "画面无法读取，请重新截屏"
        received < planned -> "$count · ${endReason ?: "未收到画面"}"
        planned > 1 -> "连拍完成 $count"
        else -> null
    }
}

@Composable
private fun ScreenshotPreview(
    bitmap: ImageBitmap?,
    running: Boolean,
    onExpand: () -> Unit,
) {
    val preview =
        Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            .background(Seam)
    if (bitmap == null) {
        Box(preview, contentAlignment = Alignment.Center) {
            Icon(
                RemoteIcons.CenterFocusStrong,
                if (running) "等待电视画面" else "未收到画面",
                Modifier.size(36.dp),
                RemoteColors.onSurfaceVariant,
            )
        }
        return
    }
    Box(preview.clickable(role = Role.Button, onClickLabel = "放大", onClick = onExpand)) {
        Image(bitmap, "电视截图", Modifier.fillMaxSize())
        Icon(
            RemoteIcons.Fullscreen,
            null,
            Modifier
                .align(Alignment.BottomEnd)
                .padding(10.dp)
                .background(Color(0x80000000), CircleShape)
                .padding(4.dp),
            tint = Color.White,
        )
    }
}

@Composable
private fun CaptureActions(
    app: TvLinkApp,
    shot: ScreenshotView,
    imageId: Long?,
    awaitingPermission: Boolean,
    save: (Long) -> Unit,
) {
    val canCapture =
        shot.availability == CaptureAvailability.AVAILABLE || shot.availability == CaptureAvailability.UNKNOWN
    val single = shot.running && shot.planned == 1
    val burst = shot.running && shot.planned > 1
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (single) {
            MenuKey("取消", RemoteIcons.Stop, onClick = app::cancelCapture)
        } else {
            val label = if (imageId == null) "截屏" else "再截一张"
            MenuKey(label, RemoteIcons.CenterFocusStrong, enabled = canCapture && !burst) { app.capture() }
        }
        if (burst) {
            MenuKey("取消", RemoteIcons.Stop, onClick = app::cancelCapture)
        } else {
            MenuKey("连拍 5 张", RemoteIcons.BurstMode, enabled = canCapture && !single) { app.capture(burst = true) }
        }
        SaveKey(shot, imageId, awaitingPermission, save)
    }
}

@Composable
private fun RowScope.SaveKey(
    shot: ScreenshotView,
    imageId: Long?,
    awaitingPermission: Boolean,
    save: (Long) -> Unit,
) {
    val saved = imageId != null && imageId == shot.savedId
    val canSave = imageId != null && !saved && !shot.saving && !awaitingPermission
    MenuKey(
        if (saved) "已保存" else "保存",
        if (saved) RemoteIcons.Check else RemoteIcons.Download,
        enabled = canSave,
        primary = true,
    ) {
        if (imageId != null) save(imageId)
    }
}
