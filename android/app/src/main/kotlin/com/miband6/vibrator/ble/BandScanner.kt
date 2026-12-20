package com.miband6.vibrator.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.util.Log

/** 一次 BLE 扫描发现的候选手环。 */
data class ScanCandidate(
    val address: String,
    val name: String,
    val rssi: Int,
)

/**
 * 低功耗蓝牙扫描：只保留名称匹配小米手环6（含 NFC 版）的广播设备。
 * 调用前需确保已获得 BLUETOOTH_SCAN（Android 12+）或定位权限（Android 11 及以下）。
 */
@SuppressLint("MissingPermission")
class BandScanner {
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var callback: ScanCallback? = null

    fun start(
        adapter: BluetoothAdapter,
        onResult: (ScanCandidate) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            onError("蓝牙未开启或不可用")
            return
        }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = extractName(result)
                if (!isMiBand6Name(name)) return
                val mac = result.device.address?.trim()?.uppercase().orEmpty()
                if (mac.isEmpty()) return
                onResult(ScanCandidate(address = mac, name = name, rssi = result.rssi))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "onScanFailed errorCode=$errorCode")
                onError("扫描启动失败 (code=$errorCode)")
            }
        }
        scanner = leScanner
        callback = cb
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            leScanner.startScan(null, settings, cb)
        } catch (e: SecurityException) {
            stop()
            onError("缺少蓝牙扫描权限")
        } catch (e: Exception) {
            stop()
            onError("扫描启动失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun stop() {
        val leScanner = scanner
        val cb = callback
        scanner = null
        callback = null
        if (leScanner != null && cb != null) {
            try {
                leScanner.stopScan(cb)
            } catch (_: Exception) {
            }
        }
    }

    private fun extractName(result: ScanResult): String {
        val fromRecord = result.scanRecord?.deviceName?.trim().orEmpty()
        if (fromRecord.isNotEmpty()) return fromRecord
        return try {
            result.device.name?.trim().orEmpty()
        } catch (_: SecurityException) {
            ""
        }
    }

    companion object {
        private const val TAG = "MiBand6"

        /** 名称匹配小米手环6（标准版 / NFC 版，含中英文与大小写变体）。 */
        fun isMiBand6Name(name: String): Boolean {
            val n = name.lowercase()
            return n.contains("mi smart band 6") ||
                n.contains("mi band 6") ||
                n.contains("小米手环6") ||
                n.contains("小米手环 6")
        }
    }
}
