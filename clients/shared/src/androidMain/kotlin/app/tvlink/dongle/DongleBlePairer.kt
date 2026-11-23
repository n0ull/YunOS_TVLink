package app.tvlink.dongle

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

@SuppressLint("MissingPermission")
internal class DongleBlePairer(
    private val context: Context,
    private val permitsWork: () -> Boolean,
) : AutoCloseable {
    enum class Phase { IDLE, SCANNING, PAIRING, SUCCESS, FAILED }

    class Candidate(
        val address: String,
        val name: String,
        internal val device: BluetoothDevice,
    )

    var onPhase: ((Phase, String) -> Unit)? = null
    var onFound: ((Candidate) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val provisioning = Provisioning(::schedule, ::showPairingStatus, permitsWork)
    private val candidates = mutableMapOf<String, Candidate>()
    private var scan: Scan? = null
    private var isClosed = false
    private var isPaired = false

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermissions(): Boolean {
        val missing =
            requiredPermissions().filter {
                ContextCompat.checkSelfPermission(context, it) !=
                    PackageManager.PERMISSION_GRANTED
            }
        if (missing.isEmpty()) return true
        val permissions = missing.joinToString(", ") { it.substringAfterLast('.') }
        onPhase?.invoke(Phase.FAILED, "缺少权限: $permissions")
        return false
    }

    fun startScan() {
        val isAvailable = !isClosed && !isPaired && !provisioning.isBusy
        if (!isAvailable || !permitsWork() || !hasPermissions()) return
        stopScan()
        candidates.clear()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = manager.adapter?.bluetoothLeScanner
        if (scanner == null) {
            onPhase?.invoke(Phase.FAILED, "蓝牙不可用")
            return
        }
        val current = Scan(scanner)
        scan = current
        try {
            scanner.startScan(current)
            handler.postDelayed(current.expire, SCAN_TIMEOUT)
            onPhase?.invoke(Phase.SCANNING, "正在扫描 MagicCast 设备…")
        } catch (_: SecurityException) {
            stopScan()
            onPhase?.invoke(Phase.FAILED, "无法启动蓝牙扫描")
        }
    }

    private inner class Scan(
        val scanner: BluetoothLeScanner,
    ) : ScanCallback() {
        val expire =
            Runnable {
                if (scan === this) {
                    stopScan()
                    onPhase?.invoke(Phase.IDLE, "扫描结束")
                }
            }

        override fun onScanResult(
            callbackType: Int,
            result: ScanResult,
        ) {
            handler.post { if (scan === this) recordCandidate(result) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                if (scan !== this) return@post
                stopScan()
                onPhase?.invoke(Phase.FAILED, "扫描失败 ($errorCode)")
            }
        }
    }

    private fun recordCandidate(result: ScanResult) {
        if (!permitsWork()) return
        val device = result.device ?: return
        val record = result.scanRecord
        val name =
            try {
                device.name ?: record?.deviceName.orEmpty()
            } catch (_: SecurityException) {
                return
            }
        val isNameMatch = name.startsWith("MagicCast")
        val isUuidMatch = record?.serviceUuids?.any { it.uuid == ADVERTISEMENT_UUID } == true
        if (!isNameMatch && !isUuidMatch) return
        val address = device.address
        if (address in candidates || candidates.size >= MAX_CANDIDATES) return
        val candidate = Candidate(address, name.ifBlank { "未知设备" }, device)
        candidates[address] = candidate
        onFound?.invoke(candidate)
    }

    private fun stopScan() {
        val previous = scan ?: return
        scan = null
        handler.removeCallbacks(previous.expire)
        try {
            previous.scanner.stopScan(previous)
        } catch (_: SecurityException) {
            Log.w("DongleBlePairer", "Unable to stop BLE scan after permission loss")
        }
    }

    fun pair(
        candidate: Candidate,
        ssid: String,
        password: String,
    ): Boolean {
        if (isClosed || isPaired || !hasPermissions()) return false
        if (!permitsWork()) return false
        if (candidates[candidate.address] !== candidate) {
            onPhase?.invoke(Phase.FAILED, "配件已失效，请重新扫描")
            return false
        }
        val result =
            provisioning.pair(ssid, password) { events ->
                stopScan()
                AndroidProvisioningLink.open(context, handler, candidate.device, events, permitsWork)
            }
        if (result == Provisioning.Admission.INVALID_INPUT) {
            onPhase?.invoke(Phase.FAILED, "Wi-Fi 名称或凭据长度无效")
        }
        return result == Provisioning.Admission.ACCEPTED
    }

    private fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable {
        val task = Runnable { action() }
        handler.postDelayed(task, delayMillis)
        return AutoCloseable { handler.removeCallbacks(task) }
    }

    private fun showPairingStatus(status: Provisioning.Status) {
        if (status == Provisioning.Status.CLEANUP_FAILED) Log.w("DongleBlePairer", "Unable to close the GATT client")
        if (isClosed || !permitsWork()) return
        if (status == Provisioning.Status.SUCCEEDED) isPaired = true
        val (phase, message) =
            when (status) {
                Provisioning.Status.CONNECTING -> Phase.PAIRING to "正在连接配件…"
                Provisioning.Status.WRITING -> Phase.PAIRING to "正在写入配网信息…"
                Provisioning.Status.WAITING_FOR_DEVICE -> Phase.PAIRING to "等待配件确认…"
                Provisioning.Status.SUCCEEDED -> Phase.SUCCESS to "配网成功"
                Provisioning.Status.FAILED -> Phase.FAILED to "无法发起配网，请检查配件状态"
                Provisioning.Status.REJECTED -> Phase.FAILED to "配件拒绝配网"
                Provisioning.Status.UNCONFIRMED -> Phase.FAILED to "配网结果未确认，请检查配件状态"
                Provisioning.Status.CLEANUP_FAILED -> Phase.FAILED to "蓝牙资源未能释放，请退出配网页"
            }
        onPhase?.invoke(phase, message)
    }

    override fun close() {
        isClosed = true
        stopScan()
        provisioning.close()
        candidates.clear()
        onPhase = null
        onFound = null
    }

    private companion object {
        val ADVERTISEMENT_UUID: UUID = UUID.fromString("0000b81d-0000-1000-8000-00805f9b34fb")
        const val SCAN_TIMEOUT = 40_000L
        const val MAX_CANDIDATES = 32
    }
}

@SuppressLint("MissingPermission")
internal fun currentSsid(context: Context): String =
    try {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.connectionInfo
            ?.ssid
            ?.removePrefix("\"")
            ?.removeSuffix("\"")
            ?.takeIf { s -> s.isNotEmpty() && s != "<unknown ssid>" && !s.equals("unknown ssid", true) && s != "0x" }
            .orEmpty()
    } catch (e: Exception) {
        Log.w("DongleBlePairer", "currentSsid failed", e)
        ""
    }
