package app.tvlink.ui

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.tvlink.application.AppScreen
import app.tvlink.application.DispatchResult
import app.tvlink.application.MainTab
import app.tvlink.connection.ConnectionPorts
import app.tvlink.coordination.CloseReport
import app.tvlink.device.DeviceTarget
import app.tvlink.discovery.Discovery
import app.tvlink.history.HistoryStorage
import app.tvlink.history.NoHistoryStorage
import app.tvlink.history.StorageResult
import app.tvlink.history.StoredTargetResult
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SelectionFeedbackTest {
    @Test
    fun clearingTheHostViewModelStartsCleanupOutsideItsCancelledScope() =
        runBlocking<Unit> {
            val owner = ViewModelStore()
            val vm = owner.appViewModel { AppViewModel(NoHistoryStorage) }
            owner.clear()

            assertEquals(DispatchResult.CLOSED, vm.connectToIp("127.0.0.1"))
            assertNotNull(withTimeout(3_000) { vm.closing.first { it != null } })
            assertEquals(CloseReport.Closed, withTimeout(3_000) { vm.requestClose().await() })
            withTimeout(3_000) { vm.closing.first { it?.settlement == CloseReport.Closed } }
        }

    @Test
    fun immediateStartupFailureIsObservedAfterTheViewModelInstallsItsCollectors() =
        runBlocking<Unit> {
            val storage =
                object : HistoryStorage {
                    override suspend fun load(): StoredTargetResult = StoredTargetResult.Failed

                    override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
                }
            val owner = ViewModelStore()
            val vm = owner.appViewModel { AppViewModel(storage) }
            try {
                withTimeout(2_000) {
                    vm.notice.first { it?.message?.contains("无法读取设备历史") == true }
                }
                assertEquals(null, vm.appView.value.selection.target)
            } finally {
                owner.clear()
            }
        }

    @Test
    fun invalidManualAddressesAreRejectedWithVisibleFeedback() {
        val owner = ViewModelStore()
        val vm = owner.appViewModel { AppViewModel(NoHistoryStorage) }
        try {
            assertEquals(DispatchResult.INVALID_INPUT, vm.connectToIp("999.1.1.1"))
            val first = assertNotNull(vm.notice.value)
            assertTrue(first.message.contains("无效"))
            assertEquals(null, vm.appView.value.selection.target)
            assertEquals(DispatchResult.INVALID_INPUT, vm.connectToIp("hostname"))
            val second = assertNotNull(vm.notice.value)
            assertEquals(first.message, second.message)
            assertTrue(second.id > first.id)
            assertEquals(null, vm.appView.value.selection.target)
        } finally {
            owner.clear()
        }
    }

    @Test
    fun dismissingAnOlderNoticeDoesNotClearANewerNotice() {
        val owner = ViewModelStore()
        val vm = owner.appViewModel { AppViewModel(NoHistoryStorage) }
        try {
            vm.showNotice("first")
            val first = assertNotNull(vm.notice.value)
            vm.showNotice("second")
            val second = assertNotNull(vm.notice.value)
            assertTrue(second.id > first.id)
            vm.dismissNotice(first.id)
            assertEquals(second, vm.notice.value)
            vm.dismissNotice(second.id)
            assertEquals(null, vm.notice.value)
            vm.showNotice("")
            assertEquals(null, vm.notice.value)
        } finally {
            owner.clear()
        }
    }

    @Test
    fun wifiLossInTheBackgroundDisconnectsAndReturnsToDevicePicker() =
        runBlocking<Unit> {
            ServerSocket(0).use { idc ->
                ServerSocket(0).use { ib ->
                    val owner = ViewModelStore()
                    val ports = ConnectionPorts(idc.localPort, ib.localPort)
                    val vm = owner.appViewModel { AppViewModel(NoHistoryStorage, ports) }
                    try {
                        assertEquals(DispatchResult.ACCEPTED, vm.connectToIp("127.0.0.1"))
                        await { vm.appView.value.screen is AppScreen.Main }
                        vm.navTab(MainTab.CAST)
                        await { vm.appView.value.castVisit != null }
                        val before = vm.appView.value
                        vm.onPause()
                        vm.onWifiRouteInvalidated()
                        await { vm.appView.value.screen == AppScreen.DevicePicker }

                        val disconnected = vm.appView.value
                        assertEquals(null, disconnected.castVisit)
                        assertEquals(null, disconnected.selection.target)
                        assertEquals(1L, disconnected.routeDisconnectSequence)
                        withTimeout(2_000) {
                            vm.notice.first { it?.message?.contains("Wi-Fi") == true }
                        }

                        vm.onResume()
                        assertEquals(AppScreen.DevicePicker, vm.appView.value.screen)
                        assertEquals(null, vm.appView.value.selection.target)

                        assertEquals(DispatchResult.ACCEPTED, vm.connectToIp("127.0.0.1"))
                        await { vm.appView.value.screen is AppScreen.Main }
                        assertNotEquals(before.selection.selectionId, vm.appView.value.selection.selectionId)
                    } finally {
                        owner.clear()
                        vm.requestClose().await()
                    }
                }
            }
        }

    @Test
    fun staleDiscoveryCandidateIsRejectedWithNoticeAndDoesNotSelectTarget() {
        val discovery = Discovery()
        val owner = ViewModelStore()
        val vm = owner.appViewModel { AppViewModel(NoHistoryStorage, discovery = discovery) }
        try {
            assertTrue(vm.discoveryState === discovery.state)
            vm.connectTo(Discovery.FoundDevice(ip = "192.0.2.10", name = "OldTV"))
            val notice = assertNotNull(vm.notice.value)
            assertTrue(notice.message.contains("搜索结果已失效"))
            assertEquals(null, vm.appView.value.selection.target)
        } finally {
            owner.clear()
        }
    }

    private fun ViewModelStore.appViewModel(create: () -> AppViewModel): AppViewModel {
        val factory = viewModelFactory { initializer { create() } }
        return ViewModelProvider.create(this, factory)[AppViewModel::class]
    }

    private suspend fun await(predicate: () -> Boolean) =
        withTimeout(2_000) {
            while (!predicate()) delay(10)
        }
}
