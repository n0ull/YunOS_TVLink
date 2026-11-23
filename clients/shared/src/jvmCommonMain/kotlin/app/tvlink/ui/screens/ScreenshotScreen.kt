// Compose 约定可组合函数为 PascalCase，本文件含多个可组合函数，统一文件级抑制
@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tvlink.screenshot.CaptureAvailability
import app.tvlink.screenshot.CaptureEndReason
import app.tvlink.screenshot.CaptureProgress
import app.tvlink.screenshot.CaptureRejection
import app.tvlink.screenshot.ImageReadAdmission
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.SaveProgress
import app.tvlink.screenshot.ScreenshotImage
import app.tvlink.ui.AppViewModel
import app.tvlink.ui.icons.AppIcons
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenshotScreen(vm: AppViewModel) {
    val appView by vm.appView.collectAsState()
    val state = appView.screenshot
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("电视截屏") },
            navigationIcon = {
                IconButton(onClick = { vm.navBack() }) {
                    Icon(AppIcons.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Column(
            Modifier.fillMaxSize().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ElevatedCard(Modifier.weight(1f).fillMaxWidth()) {
                ScreenshotPreview(vm, state.latest, appView.selection.selectionId)
            }

            Spacer(Modifier.height(16.dp))
            val busy = state.capture is CaptureProgress.Running
            val canCapture =
                !busy && state.availability in setOf(CaptureAvailability.AVAILABLE, CaptureAvailability.UNKNOWN)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = { vm.capture() }, enabled = canCapture) {
                    Text(if (busy) "截取中…" else "截屏")
                }
                FilledTonalButton(onClick = { vm.capture(burst = true) }, enabled = canCapture) {
                    Text("连拍 ×5")
                }
                state.latest?.let { image ->
                    Button(
                        onClick = {
                            vm.saveScreenshot(image.ref)
                        },
                        enabled = state.save !is SaveProgress.Running,
                    ) {
                        Text("保存")
                    }
                }
            }
            when (state.availability) {
                CaptureAvailability.UNSUPPORTED -> Text("电视版本不支持截屏，请更新电视服务")
                CaptureAvailability.UNKNOWN -> Text("电视截屏能力未知，可尝试截取")
                else -> Unit
            }
            (state.capture as? CaptureProgress.Running)?.let { progress ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("已收到 ${progress.received}/${progress.planned}")
                    TextButton(onClick = { vm.cancelScreenshot(progress.operationId) }) { Text("取消") }
                }
            }
            (state.capture as? CaptureProgress.Finished)?.let { result ->
                val summary = result.summary
                Text(
                    "收到 ${summary.received}/${summary.planned}；未写出 ${summary.notWritten}，" +
                        "图片不可用 ${summary.imageUnavailable}，结果未确认 ${summary.unconfirmed}；${result.reason.message()}",
                )
            }
            state.lastRejection?.let { Text(it.message()) }
            ((state.save as? SaveProgress.Finished)?.result)?.let { result ->
                Text(
                    when (result) {
                        is ImageSaveResult.Saved -> result.message
                        is ImageSaveResult.Failed -> result.reason
                        ImageSaveResult.Unconfirmed -> "保存结果未确认"
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ScreenshotPreview(
    vm: AppViewModel,
    image: ScreenshotImage?,
    currentSelectionId: Long,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val loaded by produceState<LoadedScreenshot?>(null, image?.ref) {
        value =
            withContext(ioDispatcher) {
                val ref = image?.ref ?: return@withContext null
                val admission = vm.acquireScreenshot(ref)
                if (admission !is ImageReadAdmission.Acquired) return@withContext null
                val bytes =
                    try {
                        admission.read.use { read -> read.openStream().use { it.readBytes() } }
                    } catch (_: IOException) {
                        return@withContext null
                    }
                LoadedScreenshot(checkNotNull(image), bytes)
            }
    }
    val displayed = loaded?.takeIf { it.image.ref === image?.ref }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (displayed == null) {
            Text("还没有截图，点击下方按钮截取电视画面", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                app.tvlink.ui.widgets.ByteArrayImage(
                    bytes = displayed.bytes,
                    contentDescription = "电视截图",
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                val source = displayed.image.source
                val device = source.description
                val name = device.name.ifBlank { device.ip }
                val previous = if (source.selectionId != currentSelectionId) "（先前连接）" else ""
                Text("截图来源：$name$previous", Modifier.padding(8.dp))
            }
        }
    }
}

private data class LoadedScreenshot(
    val image: ScreenshotImage,
    val bytes: ByteArray,
)

private fun CaptureEndReason.message(): String =
    when (this) {
        CaptureEndReason.ALL_FRAMES_SETTLED -> "已结束"
        CaptureEndReason.DEADLINE_EXCEEDED -> "等待超时"
        CaptureEndReason.CANCELLED -> "已取消"
        CaptureEndReason.TARGET_CHANGED -> "已切换电视"
        CaptureEndReason.CONNECTION_ENDED -> "电视连接已断开"
        CaptureEndReason.CLOSED -> "截取已停止"
    }

private fun CaptureRejection.message(): String =
    when (this) {
        CaptureRejection.CLOSED -> "连接流程已停止"
        CaptureRejection.BUSY, CaptureRejection.RETIRING -> "上一操作仍在结束，请稍后重试"
        CaptureRejection.UNAVAILABLE -> "电视连接尚未就绪"
        CaptureRejection.UNSUPPORTED -> "电视版本不支持截屏"
        CaptureRejection.TARGET_CHANGED -> "设备已切换，请重新截取"
        CaptureRejection.IMAGE_BUDGET_EXCEEDED -> "图片资源暂不可用，请稍后重试"
        CaptureRejection.REQUEST_IDS_EXHAUSTED -> "本次连接的截图请求已用尽，请重新选择设备"
        CaptureRejection.SAVE_BUSY -> "上一保存仍未结束"
        CaptureRejection.IMAGE_EXPIRED_OR_BUSY -> "图片已失效或正在使用"
    }
