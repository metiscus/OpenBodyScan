// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import org.openbodyscan.core.protocol.ScaleBleLink
import org.openbodyscan.core.protocol.ScaleCommands
import org.openbodyscan.core.wfap.WfapException
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class DisInfo(
    val model: String? = null,
    val serial: String? = null,
    val firmware: String? = null,
    val hardware: String? = null,
    val software: String? = null,
    val manufacturer: String? = null
)

/**
 * Serialized FIFO GATT BLE transport implementing [ScaleBleLink].
 * Requests MTU 247 before enabling CCCD Indications (0x02 0x00), and retries GATT status 133.
 */
@SuppressLint("MissingPermission")
class AndroidGattBleLink(
    private val context: Context,
    private val address: String,
    private val onDisconnected: (() -> Unit)? = null
) : ScaleBleLink, Closeable {

    private var gatt: BluetoothGatt? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private val rxQueue = LinkedBlockingQueue<ByteArray>()
    private val opQueue = ArrayBlockingQueue<() -> Unit>(64)
    private val opInFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var negotiatedMtu: Int = 23
        private set

    private var connectFuture: CompletableFuture<Boolean>? = null
    private var servicesFuture: CompletableFuture<Boolean>? = null
    private var mtuFuture: CompletableFuture<Int>? = null
    private var cccdFuture: CompletableFuture<Boolean>? = null
    private var pendingWriteFuture: CompletableFuture<Boolean>? = null
    private var pendingReadFuture: CompletableFuture<ByteArray?>? = null

    private fun enqueueOp(op: () -> Unit) {
        if (!opQueue.offer(op)) {
            throw WfapException("GATT operation queue full")
        }
        drainOpQueue()
    }

    private fun drainOpQueue() {
        if (!opInFlight.compareAndSet(false, true)) return
        val next = opQueue.poll()
        if (next == null) {
            opInFlight.set(false)
            return
        }
        try {
            next()
        } catch (exc: Exception) {
            BleDiagnosticLog.log("GATT op error: ${exc.message}")
            completeCurrentOp()
        }
    }

    private fun completeCurrentOp() {
        opInFlight.set(false)
        drainOpQueue()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            BleDiagnosticLog.log("GATT state status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                connectFuture?.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasConnected = isConnected
                isConnected = false
                connectFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                servicesFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                mtuFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                cccdFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                pendingWriteFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                pendingReadFuture?.completeExceptionally(WfapException("Disconnected (status=$status)"))
                opQueue.clear()
                opInFlight.set(false)
                if (wasConnected && !closed.get()) {
                    onDisconnected?.invoke()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            BleDiagnosticLog.log("GATT services discovered status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                servicesFuture?.complete(true)
            } else {
                servicesFuture?.completeExceptionally(WfapException("Service discovery failed: status=$status"))
            }
            completeCurrentOp()
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            BleDiagnosticLog.log("GATT MTU changed mtu=$mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
            }
            mtuFuture?.complete(negotiatedMtu)
            completeCurrentOp()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            BleDiagnosticLog.log("GATT CCCD write status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                cccdFuture?.complete(true)
            } else {
                cccdFuture?.completeExceptionally(WfapException("CCCD write failed: status=$status"))
            }
            completeCurrentOp()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pendingWriteFuture?.complete(true)
            } else {
                pendingWriteFuture?.completeExceptionally(WfapException("Characteristic write failed: status=$status"))
            }
            completeCurrentOp()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                @Suppress("DEPRECATION")
                pendingReadFuture?.complete(characteristic.value)
            } else {
                pendingReadFuture?.complete(null)
            }
            completeCurrentOp()
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            pendingReadFuture?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
            completeCurrentOp()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value?.clone() ?: return
            rxQueue.offer(bytes)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            rxQueue.offer(value.clone())
        }
    }

    fun connectAndPrepare(timeoutMs: Long = 12_000L) {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw WfapException("BluetoothManager unavailable")
        val device = manager.adapter?.getRemoteDevice(address)
            ?: throw WfapException("Bluetooth device not found")

        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                BleDiagnosticLog.log("Connecting (attempt $attempt/3)")
                connectFuture = CompletableFuture()
                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                connectFuture!!.get(timeoutMs, TimeUnit.MILLISECONDS)
                lastError = null
                break
            } catch (exc: Exception) {
                lastError = exc
                BleDiagnosticLog.log("Connect attempt $attempt failed: ${exc.message}")
                runCatching { gatt?.close() }
                gatt = null
                if (attempt < 3) {
                    Thread.sleep(400L * attempt)
                }
            }
        }
        if (lastError != null) throw WfapException("Failed to connect to scale: ${lastError.message}", lastError)

        val g = gatt ?: throw WfapException("GATT handle lost after connect")

        servicesFuture = CompletableFuture()
        enqueueOp {
            if (!g.discoverServices()) {
                servicesFuture?.completeExceptionally(WfapException("discoverServices() returned false"))
                completeCurrentOp()
            }
        }
        servicesFuture!!.get(timeoutMs, TimeUnit.MILLISECONDS)

        val service = g.getService(UUID.fromString(ScaleCommands.SERVICE_UUID))
            ?: throw WfapException("Scale service FD7B not found")
        val ch = service.getCharacteristic(UUID.fromString(ScaleCommands.DATA_CHAR_UUID))
            ?: throw WfapException("Scale data characteristic 0001 not found")
        dataChar = ch

        // Request MTU 247 BEFORE enabling CCCD indications (capped at 2s for Android 14+ auto-MTU)
        mtuFuture = CompletableFuture()
        enqueueOp {
            if (!g.requestMtu(ScaleCommands.REQUESTED_ATT_MTU)) {
                mtuFuture?.complete(negotiatedMtu)
                completeCurrentOp()
            }
        }
        runCatching {
            mtuFuture!!.get(2_000L, TimeUnit.MILLISECONDS)
        }.onFailure {
            BleDiagnosticLog.log("MTU request timed out; continuing with mtu=$negotiatedMtu")
        }

        // Enable Indications (0x02 0x00) on CCCD 2902
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID.fromString(ScaleCommands.CCCD_UUID))
            ?: throw WfapException("CCCD 2902 descriptor not found")
        cccdFuture = CompletableFuture()
        enqueueOp {
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started) {
                cccdFuture?.completeExceptionally(WfapException("Failed to start CCCD write"))
                completeCurrentOp()
            }
        }
        cccdFuture!!.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun readDisInfo(): DisInfo {
        val g = gatt ?: return DisInfo()
        val dis = g.getService(UUID.fromString(ScaleCommands.DIS_SERVICE_UUID)) ?: return DisInfo()
        fun readStr(uuidStr: String): String? {
            val c = dis.getCharacteristic(UUID.fromString(uuidStr)) ?: return null
            val fut = CompletableFuture<ByteArray?>()
            pendingReadFuture = fut
            enqueueOp {
                if (!g.readCharacteristic(c)) {
                    fut.complete(null)
                    completeCurrentOp()
                }
            }
            return runCatching {
                fut.get(2_000L, TimeUnit.MILLISECONDS)?.toString(Charsets.UTF_8)?.trim()
            }.getOrNull()
        }
        return DisInfo(
            model = readStr(ScaleCommands.DIS_MODEL_UUID),
            serial = readStr(ScaleCommands.DIS_SERIAL_UUID),
            firmware = readStr(ScaleCommands.DIS_FIRMWARE_UUID),
            hardware = readStr(ScaleCommands.DIS_HARDWARE_UUID),
            software = readStr(ScaleCommands.DIS_SOFTWARE_UUID),
            manufacturer = readStr(ScaleCommands.DIS_MANUFACTURER_UUID)
        )
    }

    override fun write(frames: List<ByteArray>) {
        val g = gatt ?: throw WfapException("Not connected")
        val ch = dataChar ?: throw WfapException("Data characteristic unavailable")
        for (frame in frames) {
            val fut = CompletableFuture<Boolean>()
            pendingWriteFuture = fut
            enqueueOp {
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(ch, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                        BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION")
                    ch.value = frame
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                }
                if (!started) {
                    fut.completeExceptionally(WfapException("Failed to initiate BLE write"))
                    completeCurrentOp()
                }
            }
            fut.get(5_000L, TimeUnit.MILLISECONDS)
        }
    }

    override fun read(timeoutMs: Long): ByteArray? =
        rxQueue.poll(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        isConnected = false
        opQueue.clear()
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        dataChar = null
        BleDiagnosticLog.log("Closed GATT connection")
    }
}
