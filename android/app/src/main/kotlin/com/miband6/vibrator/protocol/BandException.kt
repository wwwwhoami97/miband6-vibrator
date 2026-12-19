package com.miband6.vibrator.protocol

/** 协议层 / 设备会话统一异常。 */
class BandException(message: String) : Exception(message)

/** 字节数组转十六进制字符串（小写）。 */
fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
