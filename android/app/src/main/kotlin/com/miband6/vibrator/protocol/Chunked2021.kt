package com.miband6.vibrator.protocol

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

fun aesEncrypt(data: ByteArray, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    return cipher.doFinal(data)
}

fun aesDecrypt(data: ByteArray, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
    return cipher.doFinal(data)
}

internal fun putIntLE(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}

internal fun putShortLE(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}

internal fun getIntLE(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or
        ((buf[offset + 1].toInt() and 0xFF) shl 8) or
        ((buf[offset + 2].toInt() and 0xFF) shl 16) or
        ((buf[offset + 3].toInt() and 0xFF) shl 24)

internal fun getShortLE(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

/** Huami 2021 分块协议编码器（移植自 miband6.py Chunked2021Encoder）。 */
class Chunked2021Encoder(mtu: Int) {
    val maxChunk: Int = maxOf(20, mtu - 3)

    var writeHandle: Int = 0
        private set
    var seq: Int = 0
        private set
    var sessionKey: ByteArray? = null
        private set

    fun setEncryption(seq: Int, sessionKey: ByteArray) {
        this.seq = seq
        this.sessionKey = sessionKey
    }

    fun encode(
        type: Int,
        data: ByteArray,
        extendedFlags: Boolean = true,
        encrypt: Boolean = false,
    ): List<ByteArray> {
        val key = sessionKey
        if (encrypt && key == null) throw BandException("缺少会话密钥，无法加密")
        writeHandle = (writeHandle + 1) and 0xFF
        val length = data.size
        var headerSize = if (extendedFlags) 11 else 10

        val dataToSend: ByteArray
        if (extendedFlags && encrypt) {
            val messageKey = ByteArray(16) { (key!![it].toInt() xor writeHandle).toByte() }
            var encLen = length + 8
            if (encLen % 16 != 0) encLen += 16 - encLen % 16
            val buf = ByteArray(encLen)
            System.arraycopy(data, 0, buf, 0, length)
            putIntLE(buf, length, seq)
            seq += 1
            val crc = CRC32().apply { update(buf, 0, length + 4) }.value.toInt()
            putIntLE(buf, length + 4, crc)
            dataToSend = aesEncrypt(buf, messageKey)
        } else {
            dataToSend = data
        }

        val chunks = ArrayList<ByteArray>()
        var remaining = dataToSend.size
        var count = 0
        while (remaining > 0) {
            val maxChunkLen = maxChunk - headerSize
            val copyBytes = minOf(remaining, maxChunkLen)
            val chunk = ByteArray(copyBytes + headerSize)
            var flags = 0
            if (encrypt) flags = flags or 0x08
            if (count == 0) {
                flags = flags or 0x01
                val i = if (extendedFlags) 5 else 4
                putIntLE(chunk, i, length)
                putShortLE(chunk, i + 4, type)
            }
            if (remaining <= maxChunkLen) flags = flags or 0x02 or 0x04
            chunk[0] = 0x03
            chunk[1] = flags.toByte()
            if (extendedFlags) {
                chunk[2] = 0
                chunk[3] = writeHandle.toByte()
                chunk[4] = count.toByte()
            } else {
                chunk[2] = writeHandle.toByte()
                chunk[3] = count.toByte()
            }
            val start = dataToSend.size - remaining
            System.arraycopy(dataToSend, start, chunk, headerSize, copyBytes)
            chunks.add(chunk)
            remaining -= copyBytes
            headerSize = if (extendedFlags) 5 else 4
            count += 1
        }
        return chunks
    }
}

data class DecodedChunk(val needsAck: Boolean, val payloads: List<Pair<Int, ByteArray>>)

/** Huami 2021 分块协议解码器（移植自 miband6.py Chunked2021Decoder）。 */
class Chunked2021Decoder {
    var currentHandle: Int? = null
        private set
    var currentType: Int = 0
        private set
    var currentLength: Int = 0
        private set
    var lastHandle: Int = 0
        private set
    var lastCount: Int = 0
        private set
    var sessionKey: ByteArray? = null
        private set

    private val buf = ByteArrayOutputStream()

    fun setSessionKey(sessionKey: ByteArray) {
        this.sessionKey = sessionKey
    }

    fun decode(data: ByteArray): DecodedChunk {
        var i = 0
        if (data.isEmpty() || data[0] != 0x03.toByte()) return DecodedChunk(false, emptyList())
        i += 1
        val flags = data[i].toInt() and 0xFF
        i += 1
        i += 1 // 跳过扩展头保留字节（本固件响应带扩展头）
        val encrypted = flags and 0x08 != 0
        val first = flags and 0x01 != 0
        val last = flags and 0x02 != 0
        val needsAck = flags and 0x04 != 0
        val handle = data[i].toInt() and 0xFF
        i += 1
        val current = currentHandle
        if (current != null && current != handle) return DecodedChunk(false, emptyList())
        lastHandle = handle
        lastCount = data[i].toInt() and 0xFF
        i += 1
        if (first) {
            var fullLength = getIntLE(data, i)
            i += 4
            currentLength = fullLength
            if (encrypted) {
                var encLen = fullLength + 8
                if (encLen % 16 != 0) encLen += 16 - encLen % 16
                fullLength = encLen
            }
            buf.reset()
            currentType = getShortLE(data, i)
            i += 2
            currentHandle = handle
        }
        buf.write(data, i, data.size - i)
        val payloads = ArrayList<Pair<Int, ByteArray>>()
        if (last) {
            var payload = buf.toByteArray()
            if (encrypted) {
                val key = sessionKey
                if (key == null) {
                    reset()
                    return DecodedChunk(needsAck, emptyList())
                }
                val messageKey = ByteArray(16) { (key[it].toInt() xor handle).toByte() }
                payload = aesDecrypt(payload, messageKey).copyOf(currentLength)
            }
            payloads.add(currentType to payload)
            reset()
        }
        return DecodedChunk(needsAck, payloads)
    }

    fun reset() {
        currentHandle = null
        currentType = 0
        buf.reset()
    }
}
