package com.miband6.vibrator.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EcdhB163Test {
    private val privA = hexToBytes("0102030405060708090a0b0c0d0e0f101112131415161718")
    private val privB = hexToBytes("1f1e1d1c1b1a191817161514131211100f0e0d0c0b0a0908")

    @Test
    fun publicKeysMatchPythonVectors() {
        assertEquals(
            "a1e4ad02c2a44ea24152962c140ea063c69b2e5c07000000cd5073a06d67b78a3bc5f519ab85fb9cf5855dc801000000",
            bytesToHex(EcdhB163.generatePublic(privA)!!),
        )
        assertEquals(
            "001ca5a52c8b8b56da250e31f752a01532722c2107000000655c42b825ca8bcb04bb53e72e6311ea84f2753504000000",
            bytesToHex(EcdhB163.generatePublic(privB)!!),
        )
    }

    @Test
    fun sharedSecretMatchesPythonVectorAndIsSymmetric() {
        val pubA = EcdhB163.generatePublic(privA)!!
        val pubB = EcdhB163.generatePublic(privB)!!
        val sharedAB = EcdhB163.generateShared(privA, pubB)!!
        val sharedBA = EcdhB163.generateShared(privB, pubA)!!
        assertEquals(
            "d6d674116d598cb9e3019ca0154021b11ff8bba4070000007062e1419f4a457e120f4011649620f0d762ebb504000000",
            bytesToHex(sharedAB),
        )
        assertArrayEquals(sharedAB, sharedBA)
    }

    @Test
    fun invalidKeysReturnNull() {
        assertNull(EcdhB163.generatePublic(ByteArray(24)))
        assertNull(EcdhB163.generateShared(privA, ByteArray(48)))
    }
}
