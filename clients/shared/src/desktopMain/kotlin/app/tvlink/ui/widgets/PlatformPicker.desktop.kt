package app.tvlink.ui.widgets

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import app.tvlink.cast.CastPicker
import app.tvlink.cast.PreparedCastMedia
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FilenameFilter

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
internal actual fun CastMediaPicker(picker: CastPicker) {
    val pickerState by picker.state.collectAsState()
    val request = pickerState.launchRequest
    LaunchedEffect(request) {
        if (request == null || !picker.claim(request)) return@LaunchedEffect
        val exts =
            when (request.kind) {
                CastPicker.Kind.IMAGE -> listOf("jpg", "jpeg", "png", "gif", "webp")
                CastPicker.Kind.VIDEO -> listOf("mp4", "mkv", "avi", "mov", "ts")
                CastPicker.Kind.AUDIO -> listOf("mp3", "flac", "wav", "m4a", "aac")
            }
        val dialog = FileDialog(null as Frame?, "选择媒体文件", FileDialog.LOAD)
        dialog.filenameFilter =
            FilenameFilter { _, name ->
                exts.any { name.lowercase().endsWith(".$it") }
            }
        try {
            dialog.isVisible = true
            val result = picker.beginResult() ?: return@LaunchedEffect
            val file = dialog.file
            val dir = dialog.directory
            val media = if (file != null && dir != null) PreparedCastMedia(File(dir, file)) else null
            picker.complete(result, media)
        } finally {
            dialog.dispose()
            picker.beginResult()?.let { picker.complete(it, null, isFailure = true) }
        }
    }
}
