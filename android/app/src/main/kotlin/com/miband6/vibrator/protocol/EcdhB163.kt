package com.miband6.vibrator.protocol

import java.util.Arrays

/**
 * ECDH B-163 实现（逐行移植自项目内 ecdh_b163.py / Gadgetbridge ECDH_B163.java）。
 *
 * 用于 Mi Band 6 新认证协议（2021 chunked auth）的密钥协商。
 * 位向量以 6 个 32 位 Int（小端）表示，与 Java 实现保持一致的字节布局。
 */
object EcdhB163 {
    const val CURVE_DEGREE = 163
    const val ECC_PRV_KEY_SIZE = 24
    const val ECC_PUB_KEY_SIZE = 48

    private const val BITVEC_MARGIN = 3
    private const val BITVEC_NBITS = CURVE_DEGREE + BITVEC_MARGIN
    private const val BITVEC_NWORDS = (BITVEC_NBITS + 31) / 32
    private const val BITVEC_NBYTES = 4 * BITVEC_NWORDS

    private val POLYNOMIAL = intArrayOf(0x000000C9, 0, 0, 0, 0, 0x00000008)
    private val COEFF_B = intArrayOf(0x4A3205FD, 0x512F7874, 0x1481EB10, 0xB8C953CA.toInt(), 0x0A601907, 0x00000002)
    private val BASE_X = intArrayOf(
        0xE8343E36.toInt(), 0xD4994637.toInt(), 0xA0991168.toInt(),
        0x86A2D57E.toInt(), 0xF0EBA162.toInt(), 0x00000003,
    )
    private val BASE_Y = intArrayOf(
        0x797324F1, 0xB11C5C0C.toInt(), 0xA2CDD545.toInt(),
        0x71A0094F, 0xD51FBC6C.toInt(), 0x00000000,
    )
    private val BASE_ORDER = intArrayOf(0xA4234C33.toInt(), 0x77E70C12, 0x000292FE, 0, 0, 0x00000004)

    private fun zeros() = IntArray(BITVEC_NWORDS)

    private fun getBit(x: IntArray, idx: Int): Int = (x[idx / 32] ushr (idx and 31)) and 1

    private fun clrBit(x: IntArray, idx: Int) {
        x[idx / 32] = x[idx / 32] and (1 shl (idx and 31)).inv()
    }

    private fun isZero(x: IntArray): Boolean = x.all { it == 0 }

    private fun degree(x: IntArray): Int {
        var i = BITVEC_NWORDS * 32
        var y = BITVEC_NWORDS
        while (i > 0) {
            y -= 1
            if (x[y] != 0) break
            i -= 32
        }
        if (i != 0) {
            var mask = 1 shl 31
            while ((x[y] and mask) == 0) {
                mask = mask ushr 1
                i -= 1
            }
        }
        return i
    }

    private fun lshift(x: IntArray, y: IntArray, nbitsIn: Int) {
        val src = y.copyOf() // 防止 x 与 y 为同一对象时被覆盖
        var nbits = nbitsIn
        val nwords = nbits / 32
        for (i in 0 until nwords) x[i] = 0
        var j = 0
        var i = nwords
        while (i < BITVEC_NWORDS) {
            x[i] = src[j]
            i += 1
            j += 1
        }
        nbits = nbits and 31
        if (nbits != 0) {
            for (k in BITVEC_NWORDS - 1 downTo 1) {
                x[k] = (x[k] shl nbits) or (x[k - 1] ushr (32 - nbits))
            }
            x[0] = x[0] shl nbits
        }
    }

    private fun setOne(x: IntArray) {
        x[0] = 1
        for (i in 1 until BITVEC_NWORDS) x[i] = 0
    }

    private fun isOne(x: IntArray): Boolean = x[0] == 1 && (1 until BITVEC_NWORDS).all { x[it] == 0 }

    private fun add(z: IntArray, x: IntArray, y: IntArray) {
        for (i in 0 until BITVEC_NWORDS) z[i] = x[i] xor y[i]
    }

    private fun inc(x: IntArray) {
        x[0] = x[0] xor 1
    }

    private fun mul(z: IntArray, x: IntArray, y: IntArray) {
        val tmp = x.copyOf()
        if (getBit(y, 0) != 0) x.copyInto(z) else Arrays.fill(z, 0)
        for (i in 1 until CURVE_DEGREE) {
            lshift(tmp, tmp, 1)
            if (getBit(tmp, CURVE_DEGREE) != 0) add(tmp, tmp, POLYNOMIAL)
            if (getBit(y, i) != 0) add(z, z, tmp)
        }
    }

    private fun invInto(zOut: IntArray, x: IntArray) {
        var u = x.copyOf()
        var v = POLYNOMIAL.copyOf()
        var g = zeros()
        var z = zeros()
        setOne(z)
        while (!isOne(u)) {
            var i = degree(u) - degree(v)
            if (i < 0) {
                val tu = u; u = v; v = tu
                val tg = g; g = z; z = tg
                i = -i
            }
            val h = zeros()
            lshift(h, v, i)
            add(u, u, h)
            val h2 = zeros()
            lshift(h2, g, i)
            add(z, z, h2)
        }
        z.copyInto(zOut)
    }

    private fun pointSetZero(x: IntArray, y: IntArray) {
        Arrays.fill(x, 0)
        Arrays.fill(y, 0)
    }

    private fun pointIsZero(x: IntArray, y: IntArray): Boolean = isZero(x) && isZero(y)

    private fun pointDouble(x: IntArray, y: IntArray) {
        if (isZero(x)) {
            Arrays.fill(y, 0)
        } else {
            val l = zeros()
            invInto(l, x)
            mul(l, l, y)
            add(l, l, x)
            mul(y, x, x)
            mul(x, l, l)
            inc(l)
            add(x, x, l)
            mul(l, l, x)
            add(y, y, l)
        }
    }

    private fun pointAdd(x1: IntArray, y1: IntArray, x2: IntArray, y2: IntArray) {
        if (!pointIsZero(x2, y2)) {
            if (pointIsZero(x1, y1)) {
                x2.copyInto(x1)
                y2.copyInto(y1)
            } else if (x1.contentEquals(x2)) {
                if (y1.contentEquals(y2)) pointDouble(x1, y1)
                else pointSetZero(x1, y1)
            } else {
                val a = zeros()
                val b = zeros()
                val c = zeros()
                val d = zeros()
                add(a, y1, y2)
                add(b, x1, x2)
                invInto(c, b)
                mul(c, c, a)
                mul(d, c, c)
                add(d, d, c)
                add(d, d, b)
                inc(d)
                add(x1, x1, d)
                mul(a, x1, c)
                add(a, a, d)
                add(y1, y1, a)
                d.copyInto(x1)
            }
        }
    }

    private fun pointMul(x: IntArray, y: IntArray, exp: IntArray) {
        val tmpx = zeros()
        val tmpy = zeros()
        val nbits = degree(exp)
        pointSetZero(tmpx, tmpy)
        for (i in nbits - 1 downTo 0) {
            pointDouble(tmpx, tmpy)
            if (getBit(exp, i) != 0) pointAdd(tmpx, tmpy, x, y)
        }
        tmpx.copyInto(x)
        tmpy.copyInto(y)
    }

    private fun pointOnCurve(x: IntArray, y: IntArray): Boolean {
        if (pointIsZero(x, y)) return false
        val a = zeros()
        val b = zeros()
        mul(a, x, x)
        mul(b, a, x)
        add(a, a, b)
        add(a, a, COEFF_B)
        mul(b, y, y)
        add(a, a, b)
        mul(b, x, y)
        return a.contentEquals(b)
    }

    private fun bytesToInt(data: ByteArray, offset: Int): IntArray {
        val value = zeros()
        var p = offset
        for (i in 0 until BITVEC_NWORDS) {
            value[i] = (data[p].toInt() and 0xFF) or
                ((data[p + 1].toInt() and 0xFF) shl 8) or
                ((data[p + 2].toInt() and 0xFF) shl 16) or
                ((data[p + 3].toInt() and 0xFF) shl 24)
            p += 4
        }
        return value
    }

    private fun intsToBytes(ints: IntArray, offset: Int, out: ByteArray) {
        var p = offset
        for (i in 0 until BITVEC_NWORDS) {
            val v = ints[i]
            out[p] = (v and 0xFF).toByte()
            out[p + 1] = ((v ushr 8) and 0xFF).toByte()
            out[p + 2] = ((v ushr 16) and 0xFF).toByte()
            out[p + 3] = ((v ushr 24) and 0xFF).toByte()
            p += 4
        }
    }

    private fun clearHighBits(privateKey: IntArray) {
        val nbits = degree(BASE_ORDER)
        for (i in nbits - 1 until BITVEC_NWORDS * 32) clrBit(privateKey, i)
    }

    private fun generateKeys(publicKey: ByteArray, privateKey: ByteArray): Boolean {
        val priv = bytesToInt(privateKey, 0)
        val pubX = zeros()
        val pubY = zeros()
        BASE_X.copyInto(pubX)
        BASE_Y.copyInto(pubY)
        if (degree(priv) < CURVE_DEGREE / 2) return false
        clearHighBits(priv)
        pointMul(pubX, pubY, priv)
        intsToBytes(pubX, 0, publicKey)
        intsToBytes(pubY, BITVEC_NBYTES, publicKey)
        return true
    }

    private fun sharedSecret(privateKey: ByteArray, othersPub: ByteArray, output: ByteArray): Boolean {
        val priv = bytesToInt(privateKey, 0)
        val ox = bytesToInt(othersPub, 0)
        val oy = bytesToInt(othersPub, BITVEC_NBYTES)
        if (!pointIsZero(ox, oy) && pointOnCurve(ox, oy)) {
            clearHighBits(priv)
            val outX = zeros()
            val outY = zeros()
            ox.copyInto(outX)
            oy.copyInto(outY)
            pointMul(outX, outY, priv)
            intsToBytes(outX, 0, output)
            intsToBytes(outY, BITVEC_NBYTES, output)
            return true
        }
        return false
    }

    /** 由 24 字节私钥生成 48 字节公钥；私钥无效时返回 null。 */
    fun generatePublic(privateEc: ByteArray): ByteArray? {
        require(privateEc.size == ECC_PRV_KEY_SIZE) { "private key must be 24 bytes" }
        val pub = ByteArray(ECC_PUB_KEY_SIZE)
        return if (generateKeys(pub, privateEc)) pub else null
    }

    /** 用本端私钥与对端 48 字节公钥协商 48 字节共享密钥；对端公钥无效时返回 null。 */
    fun generateShared(privateEc: ByteArray, remotePublicEc: ByteArray): ByteArray? {
        require(privateEc.size == ECC_PRV_KEY_SIZE && remotePublicEc.size == ECC_PUB_KEY_SIZE) { "bad key size" }
        val shared = ByteArray(ECC_PUB_KEY_SIZE)
        return if (sharedSecret(privateEc, remotePublicEc, shared)) shared else null
    }
}
