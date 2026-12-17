package app.n0ull140.tvlink.host

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import app.tvlink.app.ScreenshotImages
import app.tvlink.app.ScreenshotSaveResult
import java.io.File
import java.io.IOException

/**
 * Android image boundary for screenshots: bounds-only decodability within the legacy
 * 4,194,304-pixel budget, and saving into `Pictures/TVLink/tv-shot-<epochMillis>.jpg`.
 * Android 10+ goes through MediaStore; Android 6-9 writes the public pictures directory
 * only when the legacy write permission was already granted by the host UI flow.
 */
class AndroidScreenshotImages(
    context: Context,
) : ScreenshotImages {
    private val appContext = context.applicationContext

    override fun isDecodable(jpeg: ByteArray): Boolean {
        val bounds =
            BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        return pixels <= MAX_PIXELS
    }

    override suspend fun save(jpeg: ByteArray): ScreenshotSaveResult =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveToMediaStore(jpeg) else saveToLegacyPictures(jpeg)

    private fun saveToMediaStore(jpeg: ByteArray): ScreenshotSaveResult {
        val resolver = appContext.contentResolver
        val values =
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName(System.currentTimeMillis()))
                put(MediaStore.Images.Media.MIME_TYPE, JPEG_MIME_TYPE)
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        val uri =
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return ScreenshotSaveResult.Failed("MediaStoreInsertFailed")
        return try {
            val stream =
                resolver.openOutputStream(uri) ?: throw IOException("MediaStore stream unavailable")
            stream.use { output -> output.write(jpeg) }
            val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            val updatedRows = resolver.update(uri, published, null, null)
            if (updatedRows > 0) {
                ScreenshotSaveResult.Saved
            } else {
                runCatching { resolver.delete(uri, null, null) }
                ScreenshotSaveResult.Failed("MediaStorePublishFailed")
            }
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            ScreenshotSaveResult.Failed(error.javaClass.simpleName)
        }
    }

    private fun saveToLegacyPictures(jpeg: ByteArray): ScreenshotSaveResult {
        val granted =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return ScreenshotSaveResult.PermissionDenied
        var target: File? = null
        return try {
            @Suppress("DEPRECATION") // Public pictures directory is the API 23-28 path.
            val directory =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    DIRECTORY_NAME,
                )
            directory.mkdirs()
            var millis = System.currentTimeMillis()
            var chosen = File(directory, fileName(millis))
            while (chosen.exists()) {
                millis++
                chosen = File(directory, fileName(millis))
            }
            target = chosen
            chosen.outputStream().use { output -> output.write(jpeg) }
            ScreenshotSaveResult.Saved
        } catch (error: Exception) {
            runCatching { target?.delete() }
            ScreenshotSaveResult.Failed(error.javaClass.simpleName)
        }
    }

    private fun fileName(epochMillis: Long): String = "tv-shot-$epochMillis.jpg"

    private companion object {
        const val MAX_PIXELS = 4_194_304L
        const val JPEG_MIME_TYPE = "image/jpeg"
        const val RELATIVE_PATH = "Pictures/TVLink"
        const val DIRECTORY_NAME = "TVLink"
    }
}
