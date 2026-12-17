package app.n0ull140.tvlink.host

import app.tvlink.app.DeviceTarget
import app.tvlink.app.HistoryRead
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AndroidHistoryStorageTest {
    @Test
    fun anInterruptedFirstWriteIsNotVisibleAndTheNextCommitReplacesIt() =
        runBlocking {
            val directory = Files.createTempDirectory("android-history").toFile()
            try {
                val base = File(directory, "history.properties")
                val staged = File(directory, "history.properties.new")
                staged.writeText("schema=2\nip=127.0.")
                val storage = AndroidHistoryStorage { base }

                assertEquals(HistoryRead.Empty, storage.load())
                assertFalse(base.exists())
                val target = DeviceTarget("127.0.0.1", name = "客厅电视")
                assertTrue(storage.replace(target))
                assertEquals(HistoryRead.Found(target), storage.load())
                assertFalse(staged.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun anOldAtomicBackupIsRecoveredAndAnInterruptedReplacementIsIgnored() =
        runBlocking {
            val directory = Files.createTempDirectory("android-history").toFile()
            try {
                val base = File(directory, "history.properties")
                val oldFile = "schema=1\nip=127.0.0.1\n"
                val backup = File(directory, "history.properties.bak")
                backup.writeText(oldFile)
                val storage = AndroidHistoryStorage { base }

                assertEquals(HistoryRead.Unsupported, storage.load())
                assertEquals(oldFile, base.readText())
                assertFalse(backup.exists())

                val staged = File(directory, "history.properties.new")
                staged.writeText("schema=2\nip=127.0.")
                assertEquals(HistoryRead.Unsupported, storage.load())
                assertEquals(oldFile, base.readText())
                assertFalse(staged.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun forgetCommitsASchemaOnlyFileAndCanReadItBack() =
        runBlocking {
            val directory = Files.createTempDirectory("android-history").toFile()
            try {
                val base = File(directory, "history.properties")
                val storage = AndroidHistoryStorage { base }
                assertTrue(storage.replace(null))

                val record = Properties().apply { base.inputStream().use { load(it) } }
                assertEquals(setOf("schema"), record.stringPropertyNames())
                assertEquals("2", record.getProperty("schema"))
                assertEquals(HistoryRead.Empty, storage.load())
                assertTrue(base.isFile)
            } finally {
                directory.deleteRecursively()
            }
        }
}
