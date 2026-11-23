package app.tvlink.cast

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PreparedCastMediaTest {
    @Test
    fun providerCloseFailureReleasesTheTemporaryCopy() {
        val cache = createTempDirectory("cast-cache").toFile()
        try {
            val input =
                object : ByteArrayInputStream(byteArrayOf(1)) {
                    override fun close() = throw IOException("provider close failed")
                }
            assertFailsWith<IOException> {
                PreparedCastMedia.copyToCache(cache, input, "media", 16, onReleaseFailure = { error("Cache retained") })
            }
            assertTrue(File(cache, "cast").listFiles().orEmpty().isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun deletionFailureIsReportedAndDoesNotMarkMediaReleased() {
        val cache = createTempDirectory("cast-cache").toFile()
        try {
            var hasReleaseFailure = false
            val media =
                assertNotNull(
                    PreparedCastMedia.copyToCache(cache, ByteArrayInputStream(byteArrayOf(1)), "media", 16, {
                        hasReleaseFailure = true
                    }),
                )
            assertTrue(media.file.delete())
            assertTrue(media.file.mkdir())
            File(media.file, "held").writeText("prevents deleting the directory")

            media.close()

            assertTrue(hasReleaseFailure)
            assertFalse(media.isReleased)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun closingMediaWithCoverReleasesBothFiles() {
        val cache = createTempDirectory("cast-cache").toFile()
        try {
            val cover =
                assertNotNull(
                    PreparedCastMedia.copyToCache(
                        cache,
                        ByteArrayInputStream(byteArrayOf(1, 2)),
                        "cover.jpg",
                        16,
                        onReleaseFailure = { error("Cover release failed") },
                    ),
                )
            val audio =
                assertNotNull(
                    PreparedCastMedia.copyToCache(
                        cache,
                        ByteArrayInputStream(byteArrayOf(3, 4)),
                        "song.mp3",
                        16,
                        onReleaseFailure = { error("Audio release failed") },
                        cover = cover,
                    ),
                )
            assertTrue(audio.file.exists())
            assertTrue(cover.file.exists())

            audio.close()

            assertTrue(audio.isReleased)
            assertTrue(cover.isReleased)
            assertFalse(audio.file.exists())
            assertFalse(cover.file.exists())
        } finally {
            cache.deleteRecursively()
        }
    }
}
