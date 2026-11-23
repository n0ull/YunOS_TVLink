package app.tvlink.dongle

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import java.util.UUID

@SuppressLint("MissingPermission") // Pairing checks permissions before opening the link.
internal class AndroidProvisioningLink private constructor(
    private val handler: Handler,
    callbacks: Provisioning.Events,
    permitsWork: () -> Boolean,
) : Provisioning.Link {
    private var gatt: BluetoothGatt? = null
    private var events: Provisioning.Events? = callbacks
    private var permits: (() -> Boolean)? = permitsWork
    private val discover =
        Runnable {
            if (!withGatt { it.discoverServices() }) events?.servicesReady(false)
        }

    private val callback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                source: BluetoothGatt,
                status: Int,
                newState: Int,
            ) = post(source) { events ->
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothGatt.STATE_DISCONNECTED) {
                    events.disconnected()
                } else if (newState == BluetoothGatt.STATE_CONNECTED) {
                    events.connected()
                }
            }

            override fun onServicesDiscovered(
                source: BluetoothGatt,
                status: Int,
            ) = post(source) { events ->
                events.servicesReady(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onDescriptorWrite(
                source: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                if (descriptor.uuid != CCC_UUID || descriptor.characteristic.uuid != SECURITY_UUID) return
                post(source) { it.notificationsReady(status == BluetoothGatt.GATT_SUCCESS) }
            }

            override fun onCharacteristicWrite(
                source: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val field = FIELD_UUIDS.entries.firstOrNull { it.value == characteristic.uuid }?.key ?: return
                post(source) { it.written(field, status == BluetoothGatt.GATT_SUCCESS) }
            }

            @Deprecated("Legacy callback for API 21–32")
            override fun onCharacteristicChanged(
                source: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val value = characteristic.value ?: return
                notifyResult(source, characteristic.uuid, value)
            }

            override fun onCharacteristicChanged(
                source: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                notifyResult(source, characteristic.uuid, value)
            }
        }

    private fun connect(
        context: Context,
        device: BluetoothDevice,
    ): Boolean {
        if (permits?.invoke() != true) return false
        gatt =
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    @Suppress("DEPRECATION")
                    device.connectGatt(context, false, callback)
                }
            } catch (_: SecurityException) {
                null
            }
        return gatt != null
    }

    private fun post(
        source: BluetoothGatt,
        deliver: (Provisioning.Events) -> Unit,
    ) {
        handler.post { if (gatt === source) events?.let(deliver) }
    }

    private fun notifyResult(
        source: BluetoothGatt,
        characteristic: UUID,
        value: ByteArray,
    ) {
        if (characteristic != SECURITY_UUID) return
        val isSuccess = value.contentEquals(SUCCESS)
        post(source) { it.result(isSuccess) }
    }

    override fun discoverServices(): Boolean = handler.postDelayed(discover, 500)

    @Suppress("DEPRECATION")
    override fun enableResultNotifications(): Boolean =
        withGatt { connection ->
            val security =
                connection.getService(SERVICE_UUID)?.getCharacteristic(SECURITY_UUID) ?: return@withGatt false
            val descriptor = security.getDescriptor(CCC_UUID) ?: return@withGatt false
            if (!connection.setCharacteristicNotification(security, true)) return@withGatt false
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                connection.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                connection.writeDescriptor(descriptor)
            }
        }

    @Suppress("DEPRECATION")
    override fun write(
        field: Provisioning.Field,
        bytes: ByteArray,
    ): Boolean =
        withGatt { connection ->
            val characteristic =
                connection.getService(SERVICE_UUID)?.getCharacteristic(FIELD_UUIDS.getValue(field))
                    ?: return@withGatt false
            val writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                connection.writeCharacteristic(characteristic, bytes, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = writeType
                characteristic.value = bytes
                connection.writeCharacteristic(characteristic)
            }
        }

    private inline fun withGatt(operation: (BluetoothGatt) -> Boolean): Boolean {
        val current = gatt ?: return false
        if (permits?.invoke() != true) return false
        return try {
            operation(current)
        } catch (_: SecurityException) {
            false
        }
    }

    override fun close() {
        events = null
        permits = null
        handler.removeCallbacks(discover)
        gatt?.close()
        gatt = null
        if (activeClient === this) activeClient = null
    }

    companion object {
        // The main Handler serializes ownership across page instances, including a failed native close.
        private var activeClient: AndroidProvisioningLink? = null

        fun open(
            context: Context,
            handler: Handler,
            device: BluetoothDevice,
            events: Provisioning.Events,
            permitsWork: () -> Boolean,
        ): Provisioning.Link? {
            val previous = activeClient
            if (previous != null) {
                if (previous.events != null) return null
                if (runCatching { previous.close() }.isFailure) return null
            }
            val link = AndroidProvisioningLink(handler, events, permitsWork)
            if (!link.connect(context, device)) return null
            activeClient = link
            return link
        }

        private val SERVICE_UUID: UUID = UUID.fromString("00006287-3c17-d293-8e48-14fe2e4da212")
        private val SECURITY_UUID: UUID = UUID.fromString("f000aa23-0451-4000-b000-000000000000")
        private val CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val FIELD_UUIDS =
            mapOf(
                Provisioning.Field.PASSWORD to UUID.fromString("f000aa21-0451-4000-b000-000000000000"),
                Provisioning.Field.SSID to UUID.fromString("f000aa22-0451-4000-b000-000000000000"),
                Provisioning.Field.SECURITY to SECURITY_UUID,
            )
        private val SUCCESS = "success".toByteArray(Charsets.UTF_8)
    }
}
