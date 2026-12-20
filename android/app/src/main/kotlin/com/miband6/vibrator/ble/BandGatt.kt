package com.miband6.vibrator.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import com.miband6.vibrator.protocol.BandException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

object MiBandUuids {
    val CHAR_ALERT: UUID = UUID.fromString("00002a06-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val CHAR_CURRENT_TIME: UUID = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY_INFO: UUID = UUID.fromString("00000006-0000-3512-2118-0009af100700")
    val CHAR_CHUNKED_WRITE: UUID = UUID.fromString("00000016-0000-3512-2118-0009af100700")
    val CHAR_CHUNKED_READ: UUID = UUID.fromString("00000017-0000-3512-2118-0009af100700")
    val CHAR_DEVICE_EVENT: UUID = UUID.fromString("00000010-0000-3512-2118-0009af100700")
    val CHAR_NOTIFY_03: UUID = UUID.fromString("00000003-0000-3512-2118-0009af100700")
    val CHAR_NOTIFY_0F: UUID = UUID.fromString("0000000f-0000-3512-2118-0009af100700")
    val CHAR_NOTIFY_20: UUID = UUID.fromString("00000020-0000-3512-2118-0009af100700")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    val DEVICE_INFO: List<UUID> = listOf(
        UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb"), // Serial Number
        UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb"), // Hardware Revision
        UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb"), // Software Revision
        UUID.fromString("00002a50-0000-1000-8000-00805f9b34fb"), // PnP ID
    )
}

/**
 * Android BLE GATT 封装：连接、请求 MTU、发现服务、串行化的读写与通知订阅。
 * 所有 GATT 操作经 gattMutex 串行执行，避免 Android 蓝牙栈并发操作冲突。
 */
@SuppressLint("MissingPermission")
class BandGatt(context: Context) {
    private val appContext = context.applicationContext
    private val gattMutex = Mutex()

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var pendingConnect: CompletableDeferred<Unit>? = null

    @Volatile
    private var pendingMtu: CompletableDeferred<Int>? = null

    @Volatile
    private var pendingServices: CompletableDeferred<Unit>? = null

    @Volatile
    private var pendingWrite: CompletableDeferred<Unit>? = null

    @Volatile
    private var pendingWriteUuid: UUID? = null

    @Volatile
    private var pendingRead: CompletableDeferred<ByteArray>? = null

    @Volatile
    private var pendingDescriptor: CompletableDeferred<Unit>? = null

    /** 收到任意特征通知时回调（uuid, value），在 Binder 线程触发。 */
    @Volatile
    var onNotification: ((UUID, ByteArray) -> Unit)? = null

    /** 非主动关闭导致的连接断开回调，在 Binder 线程触发。 */
    @Volatile
    var onDisconnected: (() -> Unit)? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                takePendingConnect()?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                failPending(BandException("连接断开 (status=$status, state=$newState)"))
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    onDisconnected?.invoke()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.d(TAG, "onServicesDiscovered status=$status count=${g.services.size}")
            val d = pendingServices
            pendingServices = null
            if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(Unit)
            else d?.completeExceptionally(BandException("发现服务失败 (status=$status)"))
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "onMtuChanged mtu=$mtu status=$status")
            val d = pendingMtu
            pendingMtu = null
            if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(mtu)
            else d?.complete(23)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            Log.d(TAG, "onCharacteristicWrite status=$status uuid=${characteristic.uuid}")
            val d = synchronized(this@BandGatt) {
                if (pendingWriteUuid != null && pendingWriteUuid != characteristic.uuid) {
                    Log.w(TAG, "onCharacteristicWrite: 忽略过期回调 uuid=${characteristic.uuid}")
                    return
                }
                val cur = pendingWrite
                pendingWrite = null
                pendingWriteUuid = null
                cur
            }
            if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(Unit)
            else d?.completeExceptionally(BandException("写特征失败 (status=$status, uuid=${characteristic.uuid})"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.d(TAG, "onDescriptorWrite status=$status uuid=${descriptor.uuid}")
            val d = pendingDescriptor
            pendingDescriptor = null
            if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(Unit)
            else d?.completeExceptionally(BandException("写描述符失败 (status=$status)"))
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            handleRead(status, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            handleRead(status, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleChanged(characteristic.uuid, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleChanged(characteristic.uuid, value)
        }
    }

    private fun handleRead(status: Int, value: ByteArray) {
        Log.d(TAG, "onCharacteristicRead status=$status len=${value.size}")
        val d = pendingRead
        pendingRead = null
        if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(value)
        else d?.completeExceptionally(BandException("读特征失败 (status=$status)"))
    }

    private fun handleChanged(uuid: UUID, value: ByteArray) {
        onNotification?.invoke(uuid, value)
    }

    @Synchronized
    private fun takePendingConnect(): CompletableDeferred<Unit>? {
        val d = pendingConnect
        pendingConnect = null
        return d
    }

    private fun failPending(ex: BandException) {
        synchronized(this) {
            pendingConnect?.completeExceptionally(ex)
            pendingConnect = null
            pendingMtu?.completeExceptionally(ex)
            pendingMtu = null
            pendingServices?.completeExceptionally(ex)
            pendingServices = null
            pendingWrite?.completeExceptionally(ex)
            pendingWrite = null
            pendingWriteUuid = null
            pendingRead?.completeExceptionally(ex)
            pendingRead = null
            pendingDescriptor?.completeExceptionally(ex)
            pendingDescriptor = null
        }
    }

    private fun findCharacteristic(uuid: UUID): BluetoothGattCharacteristic? {
        val g = gatt ?: return null
        for (service in g.services) {
            service.getCharacteristic(uuid)?.let { return it }
        }
        return null
    }

    /** 连接设备、协商 MTU 并发现服务，返回协商后的 MTU（失败时 23）。 */
    suspend fun connect(device: BluetoothDevice, timeoutMs: Long = 25000): Int {
        Log.d(TAG, "connectGatt -> ${device.address} name=${device.name}")
        val connected = CompletableDeferred<Unit>()
        pendingConnect = connected
        val g = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw BandException("connectGatt 返回 null")
        gatt = g
        try {
            withTimeout(timeoutMs) { connected.await() }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "connect timeout after ${timeoutMs}ms")
            throw BandException("连接超时")
        }
        Log.d(TAG, "connected, requesting MTU")

        val mtuDeferred = CompletableDeferred<Int>()
        pendingMtu = mtuDeferred
        var mtu = 23
        if (g.requestMtu(247)) {
            mtu = withTimeoutOrNull(3000) { mtuDeferred.await() } ?: 23
        }

        val services = CompletableDeferred<Unit>()
        pendingServices = services
        if (!g.discoverServices()) throw BandException("discoverServices 启动失败")
        try {
            withTimeout(10000) { services.await() }
        } catch (e: TimeoutCancellationException) {
            throw BandException("发现服务超时")
        }
        return mtu
    }

    /** 写入特征值；noResponse=true 使用 WRITE_TYPE_NO_RESPONSE。启动失败（如 GATT 忙）时短暂重试。 */
    suspend fun writeChar(uuid: UUID, value: ByteArray, noResponse: Boolean = true, timeoutMs: Long = 6000) {
        gattMutex.withLock {
            val g = gatt ?: throw BandException("未连接")
            val ch = findCharacteristic(uuid) ?: throw BandException("找不到特征 $uuid")
            val writeType = if (noResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            for (attempt in 0 until 3) {
                val d = CompletableDeferred<Unit>()
                synchronized(this) {
                    pendingWrite = d
                    pendingWriteUuid = uuid
                }
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // BluetoothStatusCodes.SUCCESS == 0（用字面量避免旧系统校验新 API 常量）
                    g.writeCharacteristic(ch, value, writeType) == 0
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = writeType
                    @Suppress("DEPRECATION")
                    ch.value = value
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                }
                if (started) {
                    try {
                        withTimeout(timeoutMs) { d.await() }
                    } catch (e: TimeoutCancellationException) {
                        clearPendingWrite(d)
                        throw BandException("写入特征超时 $uuid")
                    } catch (e: CancellationException) {
                        clearPendingWrite(d)
                        throw e
                    }
                    return
                }
                clearPendingWrite(d)
                if (attempt < 2) delay(80)
            }
            throw BandException("写入特征失败 $uuid")
        }
    }

    private fun clearPendingWrite(d: CompletableDeferred<Unit>) {
        synchronized(this) {
            if (pendingWrite === d) {
                pendingWrite = null
                pendingWriteUuid = null
            }
        }
    }

    /** 读取特征值。 */
    suspend fun readChar(uuid: UUID, timeoutMs: Long = 6000): ByteArray {
        return gattMutex.withLock {
            val g = gatt ?: throw BandException("未连接")
            val ch = findCharacteristic(uuid) ?: throw BandException("找不到特征 $uuid")
            val d = CompletableDeferred<ByteArray>()
            pendingRead = d
            @Suppress("DEPRECATION")
            val started = g.readCharacteristic(ch)
            if (!started) {
                pendingRead = null
                throw BandException("读取特征失败 $uuid")
            }
            try {
                withTimeout(timeoutMs) { d.await() }
            } catch (e: TimeoutCancellationException) {
                throw BandException("读取特征超时 $uuid")
            }
        }
    }

    /** 开启特征通知（必要时写 CCCD 使能）。 */
    suspend fun enableNotify(uuid: UUID, timeoutMs: Long = 6000) {
        gattMutex.withLock {
            val g = gatt ?: throw BandException("未连接")
            val ch = findCharacteristic(uuid) ?: throw BandException("找不到特征 $uuid")
            if (!g.setCharacteristicNotification(ch, true)) throw BandException("开启通知失败 $uuid")
            val cccd = ch.getDescriptor(MiBandUuids.CCCD) ?: return
            val useIndicate = (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
            val value = if (useIndicate) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            val d = CompletableDeferred<Unit>()
            pendingDescriptor = d
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, value) == 0
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started) {
                pendingDescriptor = null
                throw BandException("写 CCCD 失败 $uuid")
            }
            try {
                withTimeout(timeoutMs) { d.await() }
            } catch (e: TimeoutCancellationException) {
                throw BandException("写 CCCD 超时 $uuid")
            }
        }
    }

    /** 断开并释放 GATT 资源（不触发 onDisconnected）。 */
    fun close() {
        val g = gatt
        gatt = null
        onNotification = null
        onDisconnected = null
        failPending(BandException("连接已关闭"))
        try {
            g?.disconnect()
        } catch (_: Exception) {
        }
        try {
            g?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "MiBand6"
    }
}
