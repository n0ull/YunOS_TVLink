package app.tvlink.platform

import app.tvlink.device.DeviceTarget
import app.tvlink.history.StorageResult
import app.tvlink.history.StoredTargetResult
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DesktopHistoryStorageTest {
    @Test
    fun replacesOneCompleteRecordAndRetainsAnExplicitForgetAcrossReopening() =
        runBlocking<Unit> {
            val directory = Files.createTempDirectory("tvlink-history-test").toFile()
            try {
                val file = directory.resolve("history.properties")
                val storage = DesktopHistoryStorage(file)
                val a = DeviceTarget("127.0.0.1", "A")
                val b = DeviceTarget("127.0.0.2", "B")
                assertEquals(StorageResult.SAVED, storage.replace(a))
                assertEquals(a, assertIs<StoredTargetResult.Found>(storage.load()).target)
                assertEquals(StorageResult.SAVED, storage.replace(b))
                assertEquals(b, assertIs<StoredTargetResult.Found>(DesktopHistoryStorage(file).load()).target)
                assertEquals(StorageResult.SAVED, storage.replace(null))
                assertEquals(StoredTargetResult.Empty, DesktopHistoryStorage(file).load())
                assertEquals(listOf("history.properties"), directory.listFiles()?.map { it.name })
            } finally {
                directory.resolve("history.properties/keep").delete()
                directory.resolve("history.properties").delete()
                directory.listFiles()?.forEach { it.delete() }
                directory.delete()
            }
        }

    @Test
    fun failedCommitDoesNotClaimSavedOrLeaveATemporaryRecord() =
        runBlocking<Unit> {
            val directory = Files.createTempDirectory("tvlink-history-failure-test").toFile()
            try {
                val destination = directory.resolve("history.properties").apply { mkdir() }
                destination.resolve("keep").writeText("existing directory")
                val storage = DesktopHistoryStorage(destination)
                assertTrue(storage.replace(DeviceTarget("127.0.0.1")) != StorageResult.SAVED)
                assertEquals("existing directory", destination.resolve("keep").readText())
                assertEquals(listOf("history.properties"), directory.listFiles()?.map { it.name })
            } finally {
                directory.resolve("history.properties/keep").delete()
                directory.resolve("history.properties").delete()
                directory.listFiles()?.forEach { it.delete() }
                directory.delete()
            }
        }
}
