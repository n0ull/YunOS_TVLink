package app.tvlink.host

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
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
 * The single in-flight SAF pick and its identity. Every [awaitPick] takes the next
 * monotonic request id; [deliver] only completes the pick carrying that exact id, so a
 * result from a picker the user already cancelled (or that belonged to a previous
 * selection) can never be delivered to the next pick — it is dropped as stale.
 * Pure Kotlin (no Android types) so the identity rules are unit-testable on the JVM.
 */
class PendingMediaPicks {
    data class PendingPick(
        val requestId: Long,
        val kind: MediaKind,
    )

    private class Pending(
        val pick: PendingPick,
        val deferred: CompletableDeferred<MediaSource?>,
    )

    private val lock = Any()
    private var nextRequestId = 0L
    private var pending: Pending? = null

    private val pendingPickValue = MutableStateFlow<PendingPick?>(null)

    /** The pick currently waiting on the system picker, or null when none is in flight. */
    val pendingPick: StateFlow<PendingPick?> = pendingPickValue

    suspend fun awaitPick(kind: MediaKind): MediaSource? {
        val entry =
            synchronized(lock) {
                if (pending != null) {
                    null
                } else {
                    val created = Pending(PendingPick(++nextRequestId, kind), CompletableDeferred())
                    pending = created
                    pendingPickValue.value = created.pick
                    created
                }
            } ?: return null
        return try {
            entry.deferred.await()
        } finally {
            synchronized(lock) {
                if (pending === entry) {
                    pending = null
                    pendingPickValue.value = null
                }
            }
        }
    }

    /** Completes the pick carrying [requestId]; stale ids are dropped (returns false). */
    fun deliver(
        requestId: Long,
        source: MediaSource?,
    ): Boolean {
        val entry =
            synchronized(lock) {
                val current = pending
                if (current == null || current.pick.requestId != requestId) {
                    null
                } else {
                    pending = null
                    pendingPickValue.value = null
                    current
                }
            } ?: return false
        entry.deferred.complete(source)
        return true
    }

    /** Drops the in-flight pick (its suspended caller returns null); no-op when idle. */
    fun cancelPick() {
        val entry =
            synchronized(lock) {
                val current = pending
                pending = null
                pendingPickValue.value = null
                current
            }
        entry?.deferred?.complete(null)
    }
}

/**
 * SAF-backed [MediaPicker]. The app calls [pick] on its IO dispatcher and suspends; the
 * host root observes [PendingMediaPicks.pendingPick] and launches the system picker on
 * the main thread, then hands the result back through [deliver] tagged with the pick's
 * request id. Only one pick may be in flight: a second caller is refused at once instead
 * of hijacking the first picker's result.
 */
class AndroidMediaPicker(
    context: Context,
) : MediaPicker {
    private val appContext = context.applicationContext
    private val picks = PendingMediaPicks()

    /** The request currently waiting on the system picker, or null when none is in flight. */
    val pendingPick: StateFlow<PendingMediaPicks.PendingPick?> = picks.pendingPick

    override suspend fun pick(kind: MediaKind): MediaSource? = picks.awaitPick(kind)

    /** Cancels the in-flight system pick; a late result for its request id is dropped. */
    override fun cancelPick() = picks.cancelPick()

    /** Completes the pick carrying [requestId] (null source = user cancelled). Host-only. */
    fun deliver(
        requestId: Long,
        source: MediaSource?,
    ): Boolean = picks.deliver(requestId, source)

    /** Wraps a picked [uri] as a lazily-described streaming [MediaSource]. Host-only entry. */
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
            // Only emptiness is filtered here: the 16 MiB cover limit is Cast's decision
            // (it copies under a budget and reports the rejection), so an oversized cover
            // must reach it instead of being silently dropped here.
            if (art.isEmpty()) return null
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
}

/** In-memory [MediaSource] for extracted covers; each [open] starts over. Host-local copy. */
internal class BytesMediaSource(
    override val displayName: String,
    override val mimeType: String?,
    private val bytes: ByteArray,
    override val cover: MediaSource? = null,
) : MediaSource {
    override val totalBytes: Long = bytes.size.toLong()

    override fun open(): MediaInput =
        object : MediaInput {
            private var position = 0

            @Synchronized
            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "invalid read window" }
                if (length == 0) return 0
                if (position >= bytes.size) return -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, destinationOffset = offset, startIndex = position, endIndex = position + count)
                position += count
                return count
            }

            override fun close() = Unit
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
