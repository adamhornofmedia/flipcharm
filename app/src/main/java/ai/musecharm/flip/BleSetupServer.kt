package ai.musecharm.flip

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The Muse gadget BLE setup service (same UUIDs and framing as the SDK's
 * linux/src/musegadget/ble_server.py). Bytes go straight to Python's
 * SetupController, which runs the encrypted pairing protocol.
 */
@SuppressLint("MissingPermission")
class BleSetupServer(private val ctx: Context, private val bleName: String) {

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter = manager.adapter
    private val main = Handler(Looper.getMainLooper())
    private val pyThread = Executors.newSingleThreadExecutor()
    private var server: BluetoothGattServer? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private var device: BluetoothDevice? = null
    private var originalName: String? = null
    private val sent = Semaphore(0)
    private val prepared = ByteArrayOutputStream()

    @Volatile var mtu = ASSUMED_MTU
        private set

    fun start() {
        check(adapter.isEnabled) { "Bluetooth je vypnutý" }
        originalName = adapter.name
        // The Muse app looks for MuseGadgetXXXXXX; Android advertises the adapter's name.
        adapter.name = bleName

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        tx = BluetoothGattCharacteristic(
            TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        tx.addDescriptor(BluetoothGattDescriptor(CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)

        server = manager.openGattServer(ctx, callback)
        server!!.addService(service)
        // Advertising starts once the service is added (onServiceAdded).
    }

    fun stop() {
        runCatching { adapter.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        device?.let { d -> runCatching { server?.cancelConnection(d) } }
        runCatching { server?.close() }
        server = null
        originalName?.let { runCatching { adapter.name = it } }
        pyThread.shutdown()
    }

    /** Python: notify each packet in order; blocks until they are handed to the stack. */
    fun send(packets: Array<ByteArray>) {
        val d = device ?: return
        val s = server ?: return
        sent.drainPermits()
        for (p in packets) {
            val status = s.notifyCharacteristicChanged(d, tx, false, p)
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "notify status $status")
            sent.tryAcquire(1, TimeUnit.SECONDS)
            if (packets.size > 1) Thread.sleep(CHUNK_STAGGER_MS)
        }
    }

    fun disconnect(delayMs: Long) {
        main.postDelayed({ device?.let { d -> runCatching { server?.cancelConnection(d) } } }, delayMs)
    }

    private fun toPython(bytes: ByteArray) = pyThread.execute {
        runCatching { CharmApp.bridge().callAttr("ble_write", bytes) }
            .onFailure { Log.e(TAG, "ble_write", it) }
    }

    private fun advertise() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        adapter.bluetoothLeAdvertiser.startAdvertising(settings, data, scan, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) { Log.i(TAG, "advertising as $bleName") }
        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "advertising failed: $errorCode")
            CharmBus.update { it.copy(status = "Bluetooth reklama selhala ($errorCode)") }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            if (status == BluetoothGatt.GATT_SUCCESS) main.post { advertise() }
        }

        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                device = d
                mtu = ASSUMED_MTU
                Log.i(TAG, "setup client connected")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && d == device) {
                device = null
                pyThread.execute { runCatching { CharmApp.bridge().callAttr("ble_disconnected") } }
            }
        }

        override fun onMtuChanged(d: BluetoothDevice, newMtu: Int) { mtu = newMtu }

        override fun onNotificationSent(d: BluetoothDevice, status: Int) { sent.release() }

        override fun onCharacteristicReadRequest(d: BluetoothDevice, requestId: Int, offset: Int,
                                                 c: BluetoothGattCharacteristic) {
            server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }

        override fun onCharacteristicWriteRequest(d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
                                                  preparedWrite: Boolean, responseNeeded: Boolean,
                                                  offset: Int, value: ByteArray) {
            if (c.uuid == RX_UUID) {
                if (preparedWrite) prepared.write(value) else toPython(value)
            }
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onExecuteWrite(d: BluetoothDevice, requestId: Int, execute: Boolean) {
            if (execute && prepared.size() > 0) toPython(prepared.toByteArray())
            prepared.reset()
            server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onDescriptorReadRequest(d: BluetoothDevice, requestId: Int, offset: Int,
                                             descriptor: BluetoothGattDescriptor) {
            server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0,
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }

        override fun onDescriptorWriteRequest(d: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean,
                                              offset: Int, value: ByteArray) {
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }
    }

    companion object {
        private const val TAG = "MuseCharmBle"
        val SERVICE_UUID: UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
        val RX_UUID: UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
        val TX_UUID: UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val ASSUMED_MTU = 23       // ATT default until the phone negotiates a larger MTU
        private const val CHUNK_STAGGER_MS = 50L
    }
}
