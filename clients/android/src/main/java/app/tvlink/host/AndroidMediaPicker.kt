package app.tvlink.host

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import app.tvlink.app.BytesMediaSource
import app.tvlink.app.MediaInput
import app.tvlink.app.MediaKind
import app.tvlink.app.MediaPicker
import app.tvlink.app.MediaSource
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * SAF-backed [MediaPicker]. The app calls [pick] on its IO dispatcher and suspends; the
 * cast panel observes [pendingKind] and launches the system picker on the main thread,
 * then hands the result back through [deliver]. Only one pick may be in flight: a second
 * caller is refused at once instead of hijacking the first picker's result.
 */
class AndroidMediaPicker(
    context: Context,
) : MediaPicker {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var pending: CompletableDeferred<MediaSource?>? = null

    private val pendingKindValue = MutableStateFlow<MediaKind?>(null)

    /** The kind the app is currently waiting on, or null when no pick is in flight. */
    val pendingKind: StateFlow<MediaKind?> = pendingKindValue

    override suspend fun pick(kind: MediaKind): MediaSource? {
        val deferred = CompletableDeferred<MediaSource?>()
        val admitted =
            synchronized(lock) {
                if (pending != null) {
                    false
                } else {
                    pending = deferred
                    pendingKindValue.value = kind
                    true
                }
            }
        if (!admitted) return null
        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (pending === deferred) {
                    pending = null
                    pendingKindValue.value = null
                }
            }
        }
    }

    /** Completes the in-flight pick (null source = user cancelled). Panel-only. */
    fun deliver(source: MediaSource?) {
        val deferred =
            synchronized(lock) {
                val current = pending
                pending = null
                if (current != null) pendingKindValue.value = null
                current
            }
        deferred?.complete(source)
    }

    /** Wraps a picked [uri] as a lazily-described streaming [MediaSource]. Panel-only entry. */
    fun sourceFor(
        uri: Uri,
        kind: MediaKind,
    ): MediaSource = UriMediaSource(appContext, uri, kind)
}

/**
 * A SAF [Uri] as a [MediaSource]. Metadata (display name, system MIME, size) is queried
 * lazily on the caller's IO thread; [open] streams via the content resolver. Audio picks
 * carry their embedded cover art (extracted lazily, bounded by the 16 MiB cover budget
 * the app enforces while copying).
 */
private class UriMediaSource(
    private val context: Context,
    private val uri: Uri,
    private val kind: MediaKind,
) : MediaSource {
    override val displayName: String by lazy { queryDisplayName() ?: uri.lastPathSegment ?: "媒体" }

    override val mimeType: String? by lazy { runCatching { context.contentResolver.getType(uri) }.getOrNull() }

    override val totalBytes: Long? by lazy { querySize() }

    override val cover: MediaSource? by lazy { if (kind == MediaKind.AUDIO) extractCover() else null }

    override fun open(): MediaInput {
        val stream =
            context.contentResolver.openInputStream(uri)
                ?: throw IOException("cannot open picked media")
        return StreamMediaInput(stream)
    }

    private fun queryDisplayName(): String? {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
        return runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && cursor.getString(0) != null) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun querySize(): Long? {
        val projection = arrayOf(OpenableColumns.SIZE)
        val size =
            runCatching {
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
                } ?: -1L
            }.getOrDefault(-1L)
        return size.takeIf { it >= 0 }
    }

    private fun extractCover(): MediaSource? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val art = retriever.embeddedPicture ?: return null
            if (art.isEmpty() || art.size > MAX_COVER_BYTES) return null
            if (isPng(art)) {
                BytesMediaSource("cover.png", "image/png", art)
            } else {
                BytesMediaSource("cover.jpg", "image/jpeg", art)
            }
        } catch (_: Exception) {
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

    private companion object {
        const val MAX_COVER_BYTES = 16 * 1024 * 1024
    }
}

/** [MediaInput] over a blocking stream; [read] runs on the app's IO dispatcher. */
private class StreamMediaInput(
    private val stream: InputStream,
) : MediaInput {
    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "invalid read window" }
        if (length == 0) return 0
        return stream.read(buffer, offset, length)
    }

    override fun close() {
        runCatching { stream.close() }
    }
}
