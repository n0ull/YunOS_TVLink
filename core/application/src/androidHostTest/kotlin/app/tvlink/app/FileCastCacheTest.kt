package app.tvlink.app

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class FileCastCacheTest {
    @Test
    fun clearOnStartupRemovesLeftoversAndRoundTripsRandomAccess() =
        runTest {
            val dir = Files.createTempDirectory("cast-cache-test").toFile()
            try {
                File(dir, "stale.cache").writeText("old")
                val cache = FileCastCache(dir)
                assertTrue(cache.clearOnStartup())
                assertTrue(dir.listFiles().isNullOrEmpty())

                val writer = cache.begin()
                writer.write(byteArrayOf(9, 9, 1, 2, 3, 4, 9), 2, 4)
                // A second writer that is discarded must leave no servable copy behind.
                val discarded = cache.begin()
                discarded.write(byteArrayOf(7), 0, 1)
                discarded.discard()

                val stored = assertNotNull(writer.commit())
                assertEquals(4, stored.size)
                val reader = assertNotNull(cache.open(stored.id))
                val buffer = ByteArray(2)
                assertEquals(2, reader.readAt(1, buffer, 0, 2))
                assertEquals(listOf(2.toByte(), 3.toByte()), buffer.toList())
                assertEquals(-1, reader.readAt(4, buffer, 0, 2))
                reader.close()
                reader.close()

                assertTrue(cache.delete(stored.id))
                assertNull(cache.open(stored.id))
                // Foreign ids can never escape the cache directory.
                assertNull(cache.open("../history.properties"))
                assertTrue(!cache.delete("../history.properties"))
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun clearOnStartupReportsFailureWhenTheDirectoryIsUnusable() =
        runTest {
            val parent = Files.createTempDirectory("cast-cache-test").toFile()
            try {
                // A regular file where the cache directory belongs: nothing can be cleared.
                val blocked = File(parent, "cast").apply { writeText("not a directory") }
                assertFalse(FileCastCache(blocked).clearOnStartup())
            } finally {
                parent.deleteRecursively()
            }
        }

    @Test
    fun aFailedCommitRemovesTheTemporaryCopy() =
        runTest {
            val dir = Files.createTempDirectory("cast-cache-test").toFile()
            try {
                val cache = FileCastCache(dir)
                val writer = cache.begin()
                writer.write(byteArrayOf(1, 2, 3), 0, 3)
                val temp = assertNotNull(dir.listFiles()?.singleOrNull { it.name.endsWith(".tmp") })
                // The rename target exists as a directory, so renameTo must fail.
                File(dir, temp.name.removeSuffix(".tmp") + ".cache").mkdirs()

                assertNull(writer.commit())
                assertFalse(temp.exists())
                assertTrue(dir.listFiles().orEmpty().none { it.isFile })
                // A failed commit settles the writer: nothing is servable afterwards and
                // no .tmp copy is left behind for the next startup to trip over.
                assertNull(writer.commit())
                assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
            } finally {
                dir.deleteRecursively()
            }
        }
}
