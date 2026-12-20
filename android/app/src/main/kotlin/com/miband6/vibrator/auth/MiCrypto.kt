package com.miband6.vibrator.auth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.TreeMap

/**
 * 小米云 API 的加密/签名实现（移植自 huami_token/mi_crypto.py）。
 * 加密方案：RC4-drop[1024]，密钥 = SHA256(base64Decode(ssecurity) || base64Decode(nonce))。
 */
object MiCrypto {
    private val random = SecureRandom()

    fun b64e(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun b64d(text: String): ByteArray =
        Base64.getDecoder().decode(text.filterNot { it.isWhitespace() })

    fun md5Hex(input: String): String = hex(MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8)))

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    fun generateDeviceId(seed: String): String = "an_" + md5Hex(seed)

    /** nonce = base64(random(8) || int32_be(nowMs / 60000)) */
    fun generateNonce(): String {
        val rand = ByteArray(8)
        random.nextBytes(rand)
        val minutes = System.currentTimeMillis() / 60_000L
        val timePart = ByteBuffer.allocate(4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(minutes.toInt())
            .array()
        return b64e(rand + timePart)
    }

    /** clientSign = base64(SHA1("nonce=" + nonce + "&" + ssecurity)) */
    fun clientSign(nonce: Long, ssecurity: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("nonce=$nonce&$ssecurity".toByteArray(Charsets.UTF_8))
        return b64e(digest)
    }

    fun deriveRc4Key(ssecurityB64: String, nonceB64: String): String {
        val combined = b64d(ssecurityB64) + b64d(nonceB64)
        return b64e(MessageDigest.getInstance("SHA-256").digest(combined))
    }

    /** 加密请求参数，返回可直接 form-urlencoded 发送的字段表。 */
    fun encryptParams(
        method: String,
        signingPath: String,
        params: Map<String, String>,
        nonceB64: String,
        ssecurityB64: String,
    ): LinkedHashMap<String, String> {
        val rc4Key = deriveRc4Key(ssecurityB64, nonceB64)
        val plain = TreeMap<String, String>()
        plain.putAll(params)
        plain["rc4_hash__"] = signSha1(method, signingPath, plain, rc4Key)

        val rc4 = newRc4(rc4Key)
        val encrypted = TreeMap<String, String>()
        for ((k, v) in plain) {
            encrypted[k] = b64e(rc4.crypt(v.toByteArray(Charsets.UTF_8)))
        }
        val signature = signSha1(method, signingPath, encrypted, rc4Key)
        val out = LinkedHashMap<String, String>()
        out.putAll(encrypted)
        out["signature"] = signature
        out["_nonce"] = nonceB64
        return out
    }

    /** 解密响应体（base64 的 RC4 密文）。 */
    fun decryptResponse(bodyB64: String, nonceB64: String, ssecurityB64: String): String {
        val rc4Key = deriveRc4Key(ssecurityB64, nonceB64)
        val rc4 = newRc4(rc4Key)
        return String(rc4.crypt(b64d(bodyB64)), Charsets.UTF_8)
    }

    private fun signSha1(method: String, path: String, params: Map<String, String>, rc4Key: String): String {
        val parts = ArrayList<String>()
        if (method.isNotEmpty()) parts.add(method.uppercase())
        if (path.isNotEmpty()) parts.add(path)
        if (params.isNotEmpty()) {
            for ((k, v) in TreeMap(params)) parts.add("$k=$v")
        }
        parts.add(rc4Key)
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(parts.joinToString("&").toByteArray(Charsets.UTF_8))
        return b64e(digest)
    }

    private fun newRc4(keyB64: String): Rc4 {
        val rc4 = Rc4(b64d(keyB64))
        rc4.crypt(ByteArray(1024))
        return rc4
    }

    private class Rc4(key: ByteArray) {
        private val s = IntArray(256) { it }
        private var i = 0
        private var j = 0

        init {
            var jj = 0
            for (idx in 0 until 256) {
                jj = (jj + s[idx] + (key[idx % key.size].toInt() and 0xFF)) and 0xFF
                val tmp = s[idx]
                s[idx] = s[jj]
                s[jj] = tmp
            }
        }

        fun crypt(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            for (idx in data.indices) {
                i = (i + 1) and 0xFF
                j = (j + s[i]) and 0xFF
                val tmp = s[i]
                s[i] = s[j]
                s[j] = tmp
                out[idx] = (data[idx].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
            }
            return out
        }
    }
}
