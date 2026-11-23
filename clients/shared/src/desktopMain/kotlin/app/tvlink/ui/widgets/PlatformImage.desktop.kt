package app.tvlink.ui.widgets

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotImages
import java.io.File
import org.jetbrains.skia.Image as SkiaImage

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
                SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()
            } catch (e: Exception) {
                System.err.println("ByteArrayImage: decode failed: ${e.message}")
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

actual fun platformScreenshotImages(): ScreenshotImages = DesktopScreenshotImages

private object DesktopScreenshotImages : ScreenshotImages {
    override suspend fun save(image: ImageRead): ImageSaveResult {
        val dir = File(System.getProperty("user.home"), "Pictures/TVLink").apply { mkdirs() }
        val f = File(dir, "tv-shot-${System.currentTimeMillis()}.jpg")
        return try {
            f.outputStream().use { destination -> image.openStream().use { it.copyTo(destination) } }
            ImageSaveResult.Saved("已保存到 ${f.absolutePath}")
        } catch (e: Exception) {
            ImageSaveResult.Failed("保存失败: ${e.javaClass.simpleName}")
        }
    }

    override fun isDecodable(bytes: ByteArray): Boolean =
        runCatching { SkiaImage.makeFromEncoded(bytes).use { it.width > 0 && it.height > 0 } }.getOrDefault(false)
}
