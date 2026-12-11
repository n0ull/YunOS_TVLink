package app.tvlink.host

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tvlink.app.CastAction
import app.tvlink.app.CastServerInfo
import app.tvlink.app.CastView
import app.tvlink.app.MediaKind
import app.tvlink.app.TvLinkApp
import java.util.Locale

/**
 * Cast tab: SAF picking (image/video/audio), copy preparation progress with cancel,
 * playback controls (play/pause/stop, seek slider, integer rates 1/2/3, volume 0..30),
 * the serving media URL, and the TV cast server description. All mutations go through
 * [TvLinkApp]; the SAF launcher itself lives at the [TvLinkHost] root so leaving this
 * tab while the system picker is open cannot lose the result callback.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun CastHostPanel(
    app: TvLinkApp,
    cast: CastView,
    picker: AndroidMediaPicker,
    idcAvailable: Boolean,
) {
    val pendingPick by picker.pendingPick.collectAsState()

    // A live cast session (media already registered) stays controllable while the
    // IDC lane is down; only starting a fresh cast needs IDC, and the page then
    // says so inline instead of silently disabling a working control surface.
    val hasLiveCastSession = cast.title != null
    val controlsEnabled = idcAvailable || hasLiveCastSession
    // Picking fresh media needs a live route (pickMedia requires one), unlike the
    // transport controls of an already-registered session; without IDC only the
    // pick buttons are disabled, with an inline hint saying why.
    val pickEnabled = idcAvailable && pendingPick == null && !cast.canCancelPreparation

    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text("投屏")
        if (!idcAvailable) {
            val channelHint =
                if (hasLiveCastSession) {
                    "电视控制通道不可用，可继续控制当前投屏，无法选择新媒体"
                } else {
                    "电视控制通道不可用"
                }
            Text(channelHint, modifier = Modifier.padding(top = 8.dp))
        }
        CastPickRow(
            pickEnabled = pickEnabled,
            onPick = app::pickMedia,
        )
        CastPreparationRow(cast = cast, onCancel = app::cancelMediaPreparation)
        CastStatusLines(cast = cast)
        CastTransportRow(onAction = app::cast, enabled = controlsEnabled)
        CastSeekControl(cast = cast, onSeek = app::seekTo, enabled = controlsEnabled)
        CastRateRow(currentRate = cast.rate, onRate = app::setRate, enabled = controlsEnabled)
        CastVolumeControl(currentVolume = cast.volume, onVolume = app::setVolume, enabled = controlsEnabled)
        Spacer(modifier = Modifier.height(4.dp))
        CastServerInfoLines(serverInfo = cast.serverInfo)
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastPickRow(
    pickEnabled: Boolean,
    onPick: (MediaKind) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Button(onClick = { onPick(MediaKind.IMAGE) }, enabled = pickEnabled, modifier = Modifier.weight(1f)) {
            Text("选图片")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = { onPick(MediaKind.VIDEO) }, enabled = pickEnabled, modifier = Modifier.weight(1f)) {
            Text("选视频")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = { onPick(MediaKind.AUDIO) }, enabled = pickEnabled, modifier = Modifier.weight(1f)) {
            Text("选音频")
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastPreparationRow(
    cast: CastView,
    onCancel: () -> Unit,
) {
    if (cast.preparingBytes != null || cast.canCancelPreparation) {
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            val progressText =
                if (cast.preparingTotalBytes != null) {
                    "正在准备：${cast.preparingBytes ?: 0} / ${cast.preparingTotalBytes}"
                } else {
                    "正在准备：已复制 ${cast.preparingBytes ?: 0} 字节"
                }
            Text(text = progressText, modifier = Modifier.weight(1f))
            if (cast.canCancelPreparation) {
                TextButton(onClick = onCancel) {
                    Text("取消")
                }
            }
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastStatusLines(cast: CastView) {
    cast.title?.let { title ->
        Text(text = "正在投屏：$title", modifier = Modifier.padding(top = 8.dp))
    }
    cast.mediaServerUrl?.let { url ->
        Text(text = "媒体服务：$url", modifier = Modifier.padding(top = 4.dp))
    }
    cast.playState?.let { state ->
        Text(text = "播放状态：$state", modifier = Modifier.padding(top = 4.dp))
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastTransportRow(
    onAction: (CastAction) -> Unit,
    enabled: Boolean,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Button(onClick = { onAction(CastAction.PLAY) }, enabled = enabled, modifier = Modifier.weight(1f)) {
            Text("播放")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = { onAction(CastAction.PAUSE) }, enabled = enabled, modifier = Modifier.weight(1f)) {
            Text("暂停")
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = { onAction(CastAction.STOP) }, enabled = enabled, modifier = Modifier.weight(1f)) {
            Text("停止")
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastSeekControl(
    cast: CastView,
    onSeek: (Long) -> Unit,
    enabled: Boolean,
) {
    var dragPosition by remember(cast.title) { mutableStateOf<Float?>(null) }
    Slider(
        enabled = enabled,
        value = dragPosition ?: cast.positionMs.toFloat(),
        onValueChange = { dragPosition = it },
        onValueChangeFinished = {
            dragPosition?.let { onSeek(it.toLong()) }
            dragPosition = null
        },
        valueRange = 0f..maxOf(1f, cast.durationMs.toFloat()),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
    Text("进度：${formatCastTime(cast.positionMs)} / ${formatCastTime(cast.durationMs)}")
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastRateRow(
    currentRate: Int,
    onRate: (Int) -> Unit,
    enabled: Boolean,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text("倍速：")
        for (value in listOf(1, 2, 3)) {
            Button(
                onClick = { onRate(value) },
                enabled = enabled && currentRate != value,
                modifier = Modifier.weight(1f),
            ) {
                Text(value.toString())
            }
            Spacer(modifier = Modifier.width(4.dp))
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun CastVolumeControl(
    currentVolume: Int,
    onVolume: (Int) -> Unit,
    enabled: Boolean,
) {
    var dragValue by remember { mutableStateOf<Float?>(null) }
    Text(text = "音量：${(dragValue ?: currentVolume.toFloat()).toInt()}", modifier = Modifier.padding(top = 8.dp))
    Slider(
        enabled = enabled,
        value = dragValue ?: currentVolume.toFloat(),
        onValueChange = { dragValue = it },
        onValueChangeFinished = {
            dragValue?.let { onVolume(it.toInt()) }
            dragValue = null
        },
        valueRange = 0f..30f,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** About-page style cast server description, shared by the cast tab and settings. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
internal fun CastServerInfoLines(serverInfo: CastServerInfo?) {
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Text("投屏服务信息")
        if (serverInfo == null) {
            Text("不可用")
        } else {
            Text("服务器版本：${serverInfo.serverVers.ifBlank { "未知" }}")
            Text("协议版本：${serverInfo.protocolVers.ifBlank { "未知" }}")
            Text("显示名：${serverInfo.displayName.ifBlank { "未知" }}")
            Text("能力：${serverInfo.features.ifBlank { "未知" }}")
        }
    }
}

/** SAF MIME filter per kind; used by the root-host launcher in [TvLinkHost]. */
internal fun pickerMime(kind: MediaKind): String =
    when (kind) {
        MediaKind.IMAGE -> "image/*"
        MediaKind.VIDEO -> "video/*"
        MediaKind.AUDIO -> "audio/*"
    }

private fun formatCastTime(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0) / 1000).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(Locale.ROOT, minutes, seconds)
}
