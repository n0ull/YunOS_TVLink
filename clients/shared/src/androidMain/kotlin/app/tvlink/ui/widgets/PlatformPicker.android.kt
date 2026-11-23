package app.tvlink.ui.widgets

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import app.tvlink.cast.CastPicker
import app.tvlink.cast.PreparedCastMedia
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
internal actual fun CastMediaPicker(picker: CastPicker) {
    val context = LocalContext.current.applicationContext
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            val request = picker.beginResult() ?: return@rememberLauncherForActivityResult
            if (uri == null) {
                picker.complete(request, null)
            } else {
                picker.launchPreparation(request) {
                    prepareMedia(context, uri, picker, request)
                }
            }
        }
    val pickerState by picker.state.collectAsState()
    val request = pickerState.launchRequest
    LaunchedEffect(request) {
        if (request == null || !picker.claim(request)) return@LaunchedEffect
        try {
            launcher.launch("${request.kind.wireName}/*")
        } catch (_: Exception) {
            picker.beginResult()?.let { picker.complete(it, null, isFailure = true) }
        }
    }
}

@Suppress("InjectDispatcher") // Blocking provider streams stay off the Android main thread.
private suspend fun prepareMedia(
    context: Context,
    uri: Uri,
    picker: CastPicker,
    request: CastPicker.Request,
) {
    val pending = AtomicReference<PreparedCastMedia?>()
    val pendingCover = AtomicReference<PreparedCastMedia?>()
    var media: PreparedCastMedia? = null
    var isFailure = false
    try {
        media =
            withContext(Dispatchers.IO) {
                if (!picker.canPrepare(request)) return@withContext null
                val name = queryDisplayName(context, uri) ?: "媒体"
                val cache = context.cacheDir
                val jobContext = coroutineContext
                val cover =
                    if (request.kind == CastPicker.Kind.AUDIO) {
                        extractAlbumArt(context, uri, picker::recordCacheReleaseFailure).also { pendingCover.set(it) }
                    } else {
                        null
                    }
                jobContext.ensureActive()
                if (!picker.canPrepare(request)) return@withContext null
                context.contentResolver
                    .openInputStream(uri)
                    ?.let { input ->
                        PreparedCastMedia.copyToCache(
                            cache,
                            input,
                            name,
                            MAX_MEDIA_BYTES,
                            picker::recordCacheReleaseFailure,
                            checkActive = {
                                jobContext.ensureActive()
                                if (!picker.canPrepare(
                                        request,
                                    )
                                ) {
                                    throw CancellationException("Media preparation revoked")
                                }
                            },
                            cover = cover,
                        )
                    }.also {
                        if (it != null) pendingCover.set(null)
                        pending.set(it)
                    }
            }
        isFailure = media == null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Log.w("PlatformPicker", "copy picked media failed")
        isFailure = true
    } finally {
        val prepared = media.takeIf { currentCoroutineContext().isActive }
        withContext(NonCancellable + Dispatchers.IO) {
            pendingCover.getAndSet(null)?.close()
            val owned = pending.getAndSet(null)
            try {
                if (owned !== prepared) owned?.close()
            } finally {
                picker.complete(request, prepared, isFailure)
            }
        }
    }
}

private const val MAX_MEDIA_BYTES = 1024L * 1024L * 1024L
private const val MAX_COVER_BYTES = 16 * 1024 * 1024

private fun queryDisplayName(
    context: Context,
    uri: Uri,
): String? {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
        if (c.moveToFirst()) return c.getString(0)
    }
    return null
}

private fun extractAlbumArt(
    context: Context,
    uri: Uri,
    onReleaseFailure: () -> Unit,
): PreparedCastMedia? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, uri)
        val art = retriever.embeddedPicture ?: return null
        if (art.isEmpty() || art.size > MAX_COVER_BYTES) return null
        val title = if (isPng(art)) "cover.png" else "cover.jpg"
        PreparedCastMedia.copyToCache(
            context.cacheDir,
            ByteArrayInputStream(art),
            title,
            MAX_COVER_BYTES.toLong(),
            onReleaseFailure,
        )
    } catch (_: Exception) {
        Log.w("PlatformPicker", "album art extraction failed")
        null
    } finally {
        runCatching { retriever.release() }
    }
}

private fun isPng(bytes: ByteArray): Boolean =
    bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte()
