package com.miband6.vibrator.protocol

fun hexToBytes(hex: String): ByteArray =
    hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun bytesToHex(bytes: ByteArray): String = bytes.toHex()
