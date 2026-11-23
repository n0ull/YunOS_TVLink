package app.tvlink.ui.widgets

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.tvlink.platform.AndroidPlatform
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotImages

// Compose 约定可组合函数为 PascalCase；expect/actual 及各调用点均依赖此名
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
actual fun ByteArrayImage(
    bytes: ByteArray,
    contentDescription: String?,
    modifier: Modifier,
) {
    val bitmap =
        remember(bytes) {
            try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            } catch (e: Exception) {
                Log.w("ByteArrayImage", "decodeByteArray failed", e)
                null
            }
        }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Fit,
        )
    }
}

actual fun platformScreenshotImages(): ScreenshotImages = AndroidScreenshotImages

private object AndroidScreenshotImages : ScreenshotImages {
    override suspend fun save(image: ImageRead): ImageSaveResult {
        return try {
            val resolver = AndroidPlatform.appContext.contentResolver
            val values =
                android.content.ContentValues().apply {
                    put(
                        android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                        "tv-shot-${System.currentTimeMillis()}.jpg",
                    )
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TVLink")
                }
            val uri =
                resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return ImageSaveResult.Failed("无法创建图片")
            val output = resolver.openOutputStream(uri) ?: return ImageSaveResult.Failed("无法打开图片")
            output.use { destination -> image.openStream().use { it.copyTo(destination) } }
            ImageSaveResult.Saved("已保存到相册 Pictures/TVLink")
        } catch (e: Exception) {
            ImageSaveResult.Failed("保存失败: ${e.javaClass.simpleName}")
        }
    }

    override fun isDecodable(bytes: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > 4_194_304) return false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        bitmap.recycle()
        return true
    }
}
