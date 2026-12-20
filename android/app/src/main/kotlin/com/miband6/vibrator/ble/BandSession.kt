package com.miband6.vibrator.ble

import android.util.Log
import com.miband6.vibrator.protocol.BandException
import com.miband6.vibrator.protocol.Chunked2021Decoder
import com.miband6.vibrator.protocol.Chunked2021Encoder
import com.miband6.vibrator.protocol.EcdhB163
import com.miband6.vibrator.protocol.MAX_PATTERN_PAIRS
import com.miband6.vibrator.protocol.aesEncrypt
import com.miband6.vibrator.protocol.putShortLE
import com.miband6.vibrator.protocol.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.time.ZonedDateTime

/**
 * 一条已连接并完成认证的手环会话（移植自 miband6.py 的 Band 类）。
 * 负责 2021 认证、认证后初始化、震动指令下发、停止震动与电量读取。
 */
class BandSession(
    private val gatt: BandGatt,
    private val authKey: ByteArray,
    mtu: Int,
) {
    private val encoder = Chunked2021Encoder(mtu)
    private val decoder = Chunked2021Decoder()
    private val payloads = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decoderLock = Any()
    private val opMutex = Mutex()
    private val random = SecureRandom()

    /** 开始会话：订阅分块通知 → 认证 → 认证后初始化。 */
    suspend fun start() {
        Log.d(TAG, "start: enable chunked notify")
        gatt.onNotification = { uuid, data ->
            if (uuid == MiBandUuids.CHAR_CHUNKED_READ) handleNotify(data)
        }
        gatt.enableNotify(MiBandUuids.CHAR_CHUNKED_READ)
        enableOptionalNotify(NOTIFY_PRE_AUTH)
        authenticate()
        postAuthInit()
        Log.d(TAG, "start: done")
    }

    // ---------- 底层收发 ----------

    private fun handleNotify(data: ByteArray) {
        if (data.size < 2 || data[0] != 0x03.toByte()) return
        var needsAck = false
        var handle = 0
        var count = 0
        var items: List<Pair<Int, ByteArray>> = emptyList()
        synchronized(decoderLock) {
            val result = decoder.decode(data)
            needsAck = result.needsAck
            items = result.payloads
            handle = decoder.lastHandle
            count = decoder.lastCount
        }
        if (needsAck) {
            val ack = byteArrayOf(0x04, 0x00, handle.toByte(), 0x01, count.toByte())
            scope.launch {
                try {
                    gatt.writeChar(MiBandUuids.CHAR_CHUNKED_READ, ack, noResponse = true)
                } catch (_: Exception) {
                }
            }
        }
        for (item in items) payloads.trySend(item)
    }

    private suspend fun waitPayload(endpoint: Int, desc: String, timeoutMs: Long = 8000): ByteArray {
        try {
            return withTimeout(timeoutMs) {
                while (true) {
                    val item = payloads.receive()
                    if (item.first == endpoint) return@withTimeout item.second
                }
                @Suppress("UNREACHABLE_CODE")
                throw IllegalStateException()
            }
        } catch (e: TimeoutCancellationException) {
            throw BandException("等待手环响应超时（$desc）")
        }
    }

    private suspend fun writeChunked(endpoint: Int, data: ByteArray, encrypt: Boolean = true) {
        opMutex.withLock {
            currentCoroutineContext().ensureActive()
            val chunks = encoder.encode(endpoint, data, extendedFlags = true, encrypt = encrypt)
            // 一条 2021 消息的分块必须完整发完：中途被取消会导致手环侧 seq 错位，后续指令失效
            withContext(NonCancellable) {
                for (chunk in chunks) {
                    gatt.writeChar(MiBandUuids.CHAR_CHUNKED_WRITE, chunk, noResponse = true)
                }
            }
        }
    }

    private suspend fun enableOptionalNotify(uuids: List<java.util.UUID>) {
        for (uuid in uuids) {
            try {
                gatt.enableNotify(uuid)
            } catch (_: Exception) {
            }
        }
    }

    // ---------- 认证与初始化 ----------

    private suspend fun authenticate() {
        var privateEc: ByteArray
        var publicEc: ByteArray
        while (true) {
            privateEc = ByteArray(EcdhB163.ECC_PRV_KEY_SIZE)
            random.nextBytes(privateEc)
            val pub = EcdhB163.generatePublic(privateEc)
            if (pub != null) {
                publicEc = pub
                break
            }
        }

        // 步骤 1：发送公钥
        Log.d(TAG, "auth step1: sending public key")
        writeChunked(ENDPOINT_AUTH, byteArrayOf(0x04, 0x02, 0x00, 0x02) + publicEc, encrypt = false)
        val payload = waitPayload(ENDPOINT_AUTH, "远端随机数与公钥")
        Log.d(TAG, "auth step1: got ${payload.size} bytes")
        if (payload.size < 67 || payload[0] != RESPONSE || payload[1] != 0x04.toByte() || payload[2] != SUCCESS) {
            throw BandException("认证失败（公钥交换响应异常: ${payload.toHex()}）")
        }

        val remoteRandom = payload.copyOfRange(3, 19)
        val remotePublic = payload.copyOfRange(19, 67)
        val shared = EcdhB163.generateShared(privateEc, remotePublic)
            ?: throw BandException("ECDH 协商失败（手环公钥无效）")
        val encSeq = (shared[0].toInt() and 0xFF) or
            ((shared[1].toInt() and 0xFF) shl 8) or
            ((shared[2].toInt() and 0xFF) shl 16) or
            ((shared[3].toInt() and 0xFF) shl 24)
        val sessionKey = ByteArray(16) { i -> (shared[i + 8].toInt() xor authKey[i].toInt()).toByte() }
        encoder.setEncryption(encSeq, sessionKey)
        decoder.setSessionKey(sessionKey)

        // 步骤 2：发送双重加密的随机数（auth key 与会话密钥各加密一次）
        Log.d(TAG, "auth step2: sending encrypted random")
        val step2 = byteArrayOf(0x05) + aesEncrypt(remoteRandom, authKey) + aesEncrypt(remoteRandom, sessionKey)
        writeChunked(ENDPOINT_AUTH, step2, encrypt = false)
        val result = waitPayload(ENDPOINT_AUTH, "认证结果")
        Log.d(TAG, "auth step2: got ${result.toHex()}")
        if (result.size < 3 || !(result[0] == RESPONSE && result[1] == 0x05.toByte() && result[2] == SUCCESS)) {
            throw BandException("认证失败（auth key 不正确？响应 ${result.toHex()}）")
        }
    }

    private suspend fun postAuthInit() {
        enableOptionalNotify(NOTIFY_POST_AUTH)
        gatt.writeChar(MiBandUuids.CHAR_CURRENT_TIME, timeBytes(), noResponse = false)
        for (uuid in MiBandUuids.DEVICE_INFO) {
            try {
                gatt.readChar(uuid)
            } catch (_: Exception) {
            }
        }
        try {
            gatt.readChar(MiBandUuids.CHAR_BATTERY_INFO)
        } catch (_: Exception) {
        }
    }

    private fun timeBytes(now: ZonedDateTime = ZonedDateTime.now()): ByteArray {
        val year = now.year
        val tzQuarters = now.offset.totalSeconds / (15 * 60)
        return byteArrayOf(
            (year and 0xFF).toByte(),
            ((year shr 8) and 0xFF).toByte(),
            now.monthValue.toByte(),
            now.dayOfMonth.toByte(),
            now.hour.toByte(),
            now.minute.toByte(),
            now.second.toByte(),
            now.dayOfWeek.value.toByte(),
            0,
            0,
            (tzQuarters and 0xFF).toByte(),
        )
    }

    // ---------- 业务功能 ----------

    /** 发送单条振动模式指令（test 位=1：只震动不保存为配置）。pairs 最多 63 对、总时长不超过 10 秒。 */
    suspend fun sendPatternPairs(pairs: List<Pair<Int, Int>>, notifType: Int = NOTIFY_TYPE_FIND_BAND) {
        if (pairs.isEmpty()) throw BandException("震动节奏为空")
        if (pairs.size > MAX_PATTERN_PAIRS) throw BandException("单条振动模式最多 $MAX_PATTERN_PAIRS 对节奏，请先分段")
        val onOff = ByteArray(pairs.size * 4)
        var p = 0
        for ((onMs, offMs) in pairs) {
            if (onMs !in 1..65535 || offMs !in 0..65535) {
                throw BandException("节奏参数超出范围: 震动 ${onMs}ms / 停顿 ${offMs}ms")
            }
            putShortLE(onOff, p, onMs)
            p += 2
            putShortLE(onOff, p, offMs)
            p += 2
        }
        val flag = (pairs.size and 0xFF) or 0x40 or 0x80
        val data = byteArrayOf(0x20, notifType.toByte(), flag.toByte()) + onOff
        // 旧分块命令包装 [0x00, 0x00, 0xC0|type=2, 0x00] 后经 2021 COMPAT 端点加密发送
        val command = byteArrayOf(0x00, 0x00, (0xC0 or 0x02).toByte(), 0x00) + data
        Log.d(TAG, "sendPatternPairs: ${pairs.size} pairs")
        writeChunked(ENDPOINT_COMPAT, command, encrypt = true)
    }

    /**
     * 停止震动：下发一条极短的测试模式指令抢占当前震动（单次连续长脉冲下写 2a06 无效，实测无效），
     * 再向 Alert 特征(2a06)写入 0 作为兼容。
     */
    suspend fun stopVibration() {
        Log.d(TAG, "stopVibration: sending stop pattern")
        sendPatternPairs(listOf(1 to 0))
        try {
            gatt.writeChar(MiBandUuids.CHAR_ALERT, byteArrayOf(0), noResponse = true)
        } catch (e: Exception) {
            Log.w(TAG, "stopVibration: alert write failed: ${e.message}")
        }
    }

    /** 读取电量百分比。 */
    suspend fun readBattery(): Int {
        return opMutex.withLock {
            val raw = gatt.readChar(MiBandUuids.CHAR_BATTERY)
            raw[0].toInt() and 0xFF
        }
    }

    fun close() {
        gatt.onNotification = null
        payloads.close()
        scope.cancel()
    }

    companion object {
        private const val ENDPOINT_AUTH = 0x0082
        private const val ENDPOINT_COMPAT = 0x0090
        private const val RESPONSE = 0x10.toByte()
        private const val SUCCESS = 0x01.toByte()
        private const val NOTIFY_TYPE_FIND_BAND = 0x09

        private val NOTIFY_PRE_AUTH = listOf(MiBandUuids.CHAR_DEVICE_EVENT)
        private val NOTIFY_POST_AUTH = listOf(
            MiBandUuids.CHAR_NOTIFY_03,
            MiBandUuids.CHAR_BATTERY_INFO,
            MiBandUuids.CHAR_NOTIFY_0F,
            MiBandUuids.CHAR_NOTIFY_20,
        )

        private const val TAG = "MiBand6"
    }
}
