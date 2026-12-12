package dev.leaflogger

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * A text "serial port" over BLE, as used by ELM327 BLE clones such as the LELink:
 * one GATT characteristic (usually FFE1 in service FFE0) that we write commands to
 * and that notifies us with response bytes.
 *
 * The caller must already hold BLUETOOTH_CONNECT (Android 12+).
 */
@SuppressLint("MissingPermission")
class BleSerial(private val context: Context) {

    companion object {
        val SERVICE_FFE0: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val CHAR_FFE1: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CHUNK = 20 // default ATT MTU (23) minus 3
    }

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    private val lock = Any()
    private val rx = StringBuilder()
    private var pendingConnect: CompletableDeferred<Unit>? = null
    private var pendingOp: CompletableDeferred<Int>? = null       // discover / descriptor write / char write
    private var pendingResponse: CompletableDeferred<String>? = null

    @Volatile var isConnected = false
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                pendingConnect?.complete(Unit)
            } else {
                isConnected = false
                val err = IOException("BLE disconnected (status $status)")
                synchronized(lock) {
                    pendingConnect?.completeExceptionally(err)
                    pendingOp?.completeExceptionally(err)
                    pendingResponse?.completeExceptionally(err)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingOp?.complete(status)
        }

        // Android 13+ delivers the value directly.
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            onBytes(value)
        }

        // Android 12 and older.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                c.value?.let { onBytes(it) }
            }
        }
    }

    private fun onBytes(bytes: ByteArray) {
        synchronized(lock) {
            rx.append(String(bytes, Charsets.US_ASCII))
            val idx = rx.indexOf(">")
            if (idx >= 0) {
                val resp = rx.substring(0, idx)
                rx.delete(0, idx + 1)
                pendingResponse?.complete(resp)
            }
        }
    }

    suspend fun connect(address: String) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager.adapter ?: throw IOException("No Bluetooth adapter")
        if (!adapter.isEnabled) throw IOException("Bluetooth is off")
        val device = adapter.getRemoteDevice(address)

        val connected = CompletableDeferred<Unit>()
        pendingConnect = connected
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        withTimeoutOrNull(15_000) { connected.await() } ?: throw IOException("BLE connect timed out")
        pendingConnect = null
        val g = gatt!!

        val status = gattOp { g.discoverServices() }
        if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("Service discovery failed ($status)")

        // Prefer FFE0/FFE1; otherwise fall back to any characteristic that can notify and write.
        val chars = g.services.flatMap { it.characteristics }
        val notifyProps = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
        val writeProps = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        val ch = g.getService(SERVICE_FFE0)?.getCharacteristic(CHAR_FFE1)
            ?: chars.firstOrNull { (it.properties and notifyProps) != 0 && (it.properties and writeProps) != 0 }
            ?: throw IOException("No serial characteristic found; is this an ELM327 BLE adapter?")
        writeChar = ch

        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(CCCD) ?: throw IOException("Characteristic has no notification descriptor")
        val enable = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val dStatus = gattOp {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = enable
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
        if (dStatus != BluetoothGatt.GATT_SUCCESS) throw IOException("Enabling notifications failed ($dStatus)")
    }

    /** Runs one GATT operation and waits for its callback. */
    private suspend fun gattOp(start: () -> Boolean): Int {
        val op = CompletableDeferred<Int>()
        pendingOp = op
        if (!start()) throw IOException("GATT operation could not start")
        return withTimeoutOrNull(5_000) { op.await() } ?: throw IOException("GATT operation timed out")
    }

    /**
     * Sends one command line (CR appended) and returns everything the adapter
     * sent back before its '>' prompt, or throws IOException on timeout/disconnect.
     */
    suspend fun command(cmd: String, timeoutMs: Long = 2_000): String {
        val g = gatt ?: throw IOException("Not connected")
        val ch = writeChar ?: throw IOException("Not connected")
        val resp = CompletableDeferred<String>()
        synchronized(lock) {
            rx.setLength(0)
            pendingResponse = resp
        }
        try {
            val type = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            for (chunk in (cmd + "\r").toByteArray(Charsets.US_ASCII).asList().chunked(CHUNK)) {
                val bytes = chunk.toByteArray()
                val status = gattOp {
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeCharacteristic(ch, bytes, type) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.writeType = type
                        @Suppress("DEPRECATION")
                        ch.value = bytes
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(ch)
                    }
                }
                if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("Write failed ($status)")
            }
            return withTimeoutOrNull(timeoutMs) { resp.await() }
                ?: throw IOException("No reply to $cmd within ${timeoutMs}ms")
        } finally {
            synchronized(lock) { pendingResponse = null }
        }
    }

    fun close() {
        isConnected = false
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        writeChar = null
    }
}
