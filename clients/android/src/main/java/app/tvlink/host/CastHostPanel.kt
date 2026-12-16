@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.CastAction
import app.tvlink.app.CastServerInfo
import app.tvlink.app.CastView
import app.tvlink.app.MAX_CAST_VOLUME
import app.tvlink.app.MediaKind
import app.tvlink.app.TvLinkApp
import java.util.Locale
import kotlin.math.roundToInt

private enum class CastSheet { FILES, RATE, VOLUME }

internal enum class CastPanel(
    val canStop: Boolean,
) {
    PICK(false),
    PREPARING(false),
    UNCONFIRMED(true),
    IMAGE(true),
    PLAYBACK(true),
}

internal fun castPanel(cast: CastView): CastPanel =
    when {
        cast.preparing -> CastPanel.PREPARING
        cast.mediaUnconfirmed -> CastPanel.UNCONFIRMED
        cast.kind == null -> CastPanel.PICK
        cast.kind == MediaKind.IMAGE -> CastPanel.IMAGE
        else -> CastPanel.PLAYBACK
    }

@Composable
fun CastHostPanel(
    app: TvLinkApp,
    cast: CastView,
    canPick: Boolean,
) {
    val panel = castPanel(cast)
    var sheet by remember(panel, cast.title) { mutableStateOf<CastSheet?>(null) }
    Column(Modifier.fillMaxSize().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier
                .widthIn(max = 460.dp)
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!canPick) {
                Hint(if (cast.kind == null) "请点上方设备名重连电视控制通道" else "重连电视控制通道后可换文件")
            }
            Spacer(Modifier.weight(1f))
            when (panel) {
                CastPanel.PICK -> {
                    Icon(RemoteIcons.Cast, null, Modifier.size(112.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(
                        "投屏到电视",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                    Hint(if (cast.playState == "completed") "播放完成，可以继续选择文件。" else "选择手机里的文件，在电视上播放。")
                    Spacer(Modifier.height(44.dp))
                    SourceKeys(canPick, app::pickMedia)
                }

                CastPanel.PREPARING -> {
                    Hint(if (cast.canCancelPreparation) "正在打开文件…" else "正在发送到电视…")
                    if (cast.canCancelPreparation) TextButton(onClick = app::cancelMediaPreparation) { Text("取消") }
                }

                CastPanel.UNCONFIRMED -> {
                    Text("投屏结果未确认", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Hint("请查看电视画面。结束本次投屏后，可以重新选择文件。")
                }

                CastPanel.IMAGE -> {
                    Icon(RemoteIcons.Image, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
                    Hint("图片投屏")
                    MediaTitle(cast.title)
                    Spacer(Modifier.height(32.dp))
                    ChangeFile(Modifier.fillMaxWidth(), canPick, primary = true) { sheet = CastSheet.FILES }
                }

                CastPanel.PLAYBACK -> {
                    PlaybackDisplay(cast, app::seekTo)
                    Spacer(Modifier.weight(1f))
                    PlaybackKeys(cast, app, canPick) { sheet = it }
                }
            }
            Spacer(Modifier.weight(1f))
        }
        if (panel == CastPanel.PLAYBACK) VolumeFeedback(cast)
        if (panel.canStop) {
            StopKey(cast.mediaUnconfirmed) { app.cast(CastAction.STOP) }
        }
    }
    CastOptions(sheet, cast, app, canPick) { sheet = null }
}

@Composable
private fun CastOptions(
    sheet: CastSheet?,
    cast: CastView,
    app: TvLinkApp,
    canPick: Boolean,
    close: () -> Unit,
) {
    when (sheet) {
        CastSheet.FILES -> {
            RemoteSheet("换文件", close) {
                SourceKeys(canPick) {
                    close()
                    app.pickMedia(it)
                }
                Hint(if (canPick) "选择新文件后，将替换当前投屏。" else "重连电视控制通道后可换文件")
            }
        }

        CastSheet.VOLUME -> {
            RemoteSheet("投屏音量", close) { VolumeSlider(cast, app::setVolume) }
        }

        CastSheet.RATE -> {
            RemoteSheet("播放速度", close) {
                RateOptions(cast.rate) {
                    close()
                    app.setRate(it)
                }
            }
        }

        null -> {}
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        Modifier.padding(vertical = 6.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun MediaTitle(title: String?) {
    Text(
        title.orEmpty(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
    )
}

@Composable
private fun Modifier.castKey(
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(if (primary) 30.dp else 20.dp)
    val face =
        when {
            primary -> Modifier.keyCap(shape, !pressed, Amber)
            isSystemInDarkTheme() -> Modifier.keyCap(shape, !pressed)
            else -> Modifier.keyCap(shape, !pressed, LightCap)
        }
    return alpha(if (enabled) 1f else 0.45f)
        .then(face)
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
}

@Composable
private fun SourceKeys(
    enabled: Boolean,
    onPick: (MediaKind) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (kind in MediaKind.entries) {
            val (label, icon) =
                when (kind) {
                    MediaKind.IMAGE -> "图片" to RemoteIcons.Image
                    MediaKind.VIDEO -> "视频" to RemoteIcons.SmartDisplay
                    MediaKind.AUDIO -> "音频" to RemoteIcons.MusicNote
                }
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 100.dp)
                    .castKey(enabled) { onPick(kind) }
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                Icon(icon, null, Modifier.size(29.dp))
                Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ChangeFile(
    modifier: Modifier,
    enabled: Boolean,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val ink = if (primary) RemoteColors.onPrimary else MaterialTheme.colorScheme.onSurface
    Row(
        modifier.heightIn(min = 56.dp).castKey(enabled, primary, onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        Icon(RemoteIcons.SwapHoriz, null, Modifier.size(18.dp), tint = ink)
        Text("换文件", color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StopKey(
    unconfirmed: Boolean,
    onClick: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .castKey(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(RemoteIcons.Stop, null, Modifier.size(20.dp), tint = ink)
        Text(if (unconfirmed) "结束投屏" else "停止投屏", fontSize = 14.sp, color = ink)
    }
}

@Composable
private fun PlaybackDisplay(
    cast: CastView,
    seek: (Long) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val status =
        when (cast.playState) {
            "playing" -> "正在播放"
            "paused" -> "已暂停"
            "stopped" -> "已停止"
            "error" -> "播放出错"
            else -> "等待电视确认播放状态"
        }
    var dragging by remember(cast.title) { mutableStateOf<Float?>(null) }
    val position = dragging?.toLong() ?: cast.positionMs
    val hasDuration = cast.durationMs > 0
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.background, RoundedCornerShape(20.dp))
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        Text(status, color = colors.onSurfaceVariant, fontSize = 13.sp)
        Spacer(Modifier.height(4.dp))
        MediaTitle(cast.title)
        CastSlider(
            "播放进度",
            position.toFloat(),
            cast.durationMs.toFloat(),
            hasDuration,
            onDrag = { dragging = it },
            onFinish = {
                dragging?.let { seek(it.toLong()) }
                dragging = null
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatCastTime(position), fontSize = 14.sp)
            Text(
                if (hasDuration) formatCastTime(cast.durationMs) else "–:––",
                color = colors.onSurfaceVariant,
                fontSize = 14.sp,
            )
        }
    }
}

@Composable
private fun PlaybackKeys(
    cast: CastView,
    app: TvLinkApp,
    canPick: Boolean,
    open: (CastSheet) -> Unit,
) {
    val playing = cast.playState == "playing"
    val action = if (playing) CastAction.PAUSE else CastAction.PLAY
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(
                Modifier.fillMaxWidth().heightIn(min = 106.dp).castKey(primary = true) { app.cast(action) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val ink = RemoteColors.onPrimary
                Icon(if (playing) RemoteIcons.Pause else RemoteIcons.PlayArrow, null, Modifier.size(46.dp), tint = ink)
                Text(if (playing) "暂停" else "播放", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = ink)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp)
                        .semantics { contentDescription = "播放速度 ${cast.rate} 倍" }
                        .castKey { open(CastSheet.RATE) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${cast.rate}×", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                ChangeFile(Modifier.weight(1f), canPick) { open(CastSheet.FILES) }
            }
        }
        VolumeRocker(cast.volume, onStep = { delta ->
            val latest = app.state.value.cast.volume
            if (latest != null) app.setVolume((latest + delta).coerceIn(0, MAX_CAST_VOLUME))
        }) { open(CastSheet.VOLUME) }
    }
}

@Composable
private fun VolumeRocker(
    value: Int?,
    onStep: (Int) -> Unit,
    onExpand: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(38.dp)
    val face = if (isSystemInDarkTheme()) Modifier.keyCap(shape) else Modifier.keyCap(shape, brush = LightCap)
    Column(Modifier.width(76.dp).then(face), horizontalAlignment = Alignment.CenterHorizontally) {
        VolumeStep(RemoteIcons.Add, "增大音量", value != null && value < MAX_CAST_VOLUME) { onStep(1) }
        HorizontalDivider(color = colors.onSurface.copy(alpha = 0.12f))
        Column(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).clickable(role = Role.Button, onClick = onExpand),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(RemoteIcons.VolumeUp, "展开投屏音量", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value?.toString() ?: "—", fontSize = 15.sp)
                Icon(
                    RemoteIcons.KeyboardArrowRight,
                    null,
                    Modifier.size(13.dp).rotate(90f),
                    tint = colors.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(color = colors.onSurface.copy(alpha = 0.12f))
        VolumeStep(RemoteIcons.Remove, "减小音量", value != null && value > 0) { onStep(-1) }
    }
}

@Composable
private fun VolumeStep(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().height(58.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(25.dp).alpha(if (enabled) 1f else 0.38f))
    }
}

@Composable
private fun VolumeFeedback(cast: CastView) {
    Box(Modifier.fillMaxWidth().heightIn(min = 22.dp), contentAlignment = Alignment.Center) {
        cast.volumeHint?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }
    }
}

@Composable
private fun VolumeSlider(
    cast: CastView,
    onVolume: (Int) -> Unit,
) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val value = drag?.roundToInt() ?: cast.volume
    Row(
        Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.background,
                RoundedCornerShape(20.dp),
            ).padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(RemoteIcons.VolumeUp, null, Modifier.size(20.dp))
        Box(Modifier.weight(1f)) {
            CastSlider(
                "投屏音量",
                drag ?: cast.volume?.toFloat() ?: 0f,
                MAX_CAST_VOLUME.toFloat(),
                cast.volume != null,
                onDrag = { drag = it },
                onFinish = {
                    drag?.let { onVolume(it.roundToInt()) }
                    drag = null
                },
            )
        }
        Text(value?.toString() ?: "—", Modifier.widthIn(min = 32.dp), textAlign = TextAlign.End)
    }
    if (value == null) Hint("电视尚未回报音量") else VolumeFeedback(cast)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CastSlider(
    label: String,
    value: Float,
    maximum: Float,
    enabled: Boolean,
    onDrag: (Float) -> Unit,
    onFinish: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val end = maximum.coerceAtLeast(1f)
    val fraction = (value / end).coerceIn(0f, 1f)
    Slider(
        value = value.coerceIn(0f, end),
        onValueChange = onDrag,
        onValueChangeFinished = onFinish,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        valueRange = 0f..end,
        interactionSource = remember { MutableInteractionSource() },
        thumb = {
            val tint = if (enabled) colors.primary else colors.onSurfaceVariant
            Box(Modifier.size(18.dp).background(tint, CircleShape))
        },
        track = {
            Box(Modifier.fillMaxWidth().height(4.dp).background(colors.onSurface.copy(alpha = 0.22f))) {
                if (enabled) Box(Modifier.fillMaxWidth(fraction).height(4.dp).background(colors.primary))
            }
        },
    )
}

@Composable
private fun RateOptions(
    rate: Int,
    onRate: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (speed in 1..3) {
            val selected = speed == rate
            val shape = RoundedCornerShape(18.dp)
            val face = if (selected) Modifier.background(colors.background, shape) else Modifier.deviceKey(shape)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .then(face)
                    .selectable(selected, role = Role.RadioButton) { onRate(speed) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (speed == 1) "1×　正常速度" else "$speed×", Modifier.weight(1f))
                if (selected) Icon(RemoteIcons.Check, null, Modifier.size(20.dp), tint = colors.primary)
            }
        }
    }
}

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
