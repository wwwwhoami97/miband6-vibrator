package com.miband6.vibrator.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miband6.vibrator.ble.BandGatt
import com.miband6.vibrator.ble.BandSession
import com.miband6.vibrator.data.AppConfig
import com.miband6.vibrator.data.CustomPattern
import com.miband6.vibrator.protocol.INTENSITY_LEVELS
import com.miband6.vibrator.protocol.VibrationPreset
import com.miband6.vibrator.protocol.expandIntensity
import com.miband6.vibrator.protocol.splitPattern
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class UiState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val battery: Int? = null,
    val address: String = "",
    val authKey: String = "",
    val intensity: String = "strong",
    val steps: List<Pair<Int, Int>> = listOf(300 to 300),
    val repeat: Int = 3,
    val savedPatterns: List<String> = emptyList(),
    val selectedPattern: String = "",
    val vibrating: Boolean = false,
    val logLines: List<String> = emptyList(),
) {
    val canVibrate: Boolean get() = connected && !connecting && !vibrating
    val totalMs: Long get() = steps.sumOf { it.first.toLong() + it.second } * repeat
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val config = AppConfig(application)
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var gatt: BandGatt? = null
    private var session: BandSession? = null
    private var connectJob: Job? = null
    private var vibrateJob: Job? = null

    init {
        val patterns = config.customPatterns().keys.toList()
        _uiState.value = UiState(
            address = config.address,
            authKey = config.authKey,
            intensity = config.intensity,
            savedPatterns = patterns,
            selectedPattern = patterns.firstOrNull() ?: "",
        )
        log("就绪")
    }

    private fun log(text: String) {
        val ts = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        _uiState.update { state ->
            state.copy(logLines = (state.logLines + "[$ts] $text").takeLast(200))
        }
    }

    fun report(message: String) = log(message)

    // ---------- 配置 ----------

    fun updateAddress(value: String) {
        config.address = value
        _uiState.update { it.copy(address = value) }
    }

    fun updateAuthKey(value: String) {
        config.authKey = value
        _uiState.update { it.copy(authKey = value) }
    }

    fun setIntensity(code: String) {
        config.intensity = code
        _uiState.update { it.copy(intensity = code) }
    }

    // ---------- 节奏编辑器 ----------

    fun addStep() {
        _uiState.update { s ->
            val last = s.steps.lastOrNull() ?: (300 to 300)
            s.copy(steps = s.steps + last)
        }
    }

    fun removeStep(index: Int) {
        _uiState.update { s ->
            if (s.steps.size <= 1 || index !in s.steps.indices) s
            else s.copy(steps = s.steps.toMutableList().also { it.removeAt(index) })
        }
    }

    fun moveStep(index: Int, delta: Int) {
        _uiState.update { s ->
            val target = index + delta
            if (index !in s.steps.indices || target !in s.steps.indices) return@update s
            val list = s.steps.toMutableList()
            val tmp = list[index]
            list[index] = list[target]
            list[target] = tmp
            s.copy(steps = list)
        }
    }

    fun updateStep(index: Int, onMs: Int, offMs: Int) {
        _uiState.update { s ->
            if (index !in s.steps.indices) return@update s
            val list = s.steps.toMutableList()
            list[index] = onMs.coerceIn(1, 65535) to offMs.coerceIn(0, 65535)
            s.copy(steps = list)
        }
    }

    fun setRepeat(value: Int) {
        _uiState.update { it.copy(repeat = value.coerceIn(1, 255)) }
    }

    // ---------- 自定义方案 ----------

    fun selectPattern(name: String) {
        _uiState.update { it.copy(selectedPattern = name) }
    }

    fun savePattern(nameIn: String) {
        val name = nameIn.trim()
        if (name.isEmpty()) {
            log("方案名称不能为空")
            return
        }
        val s = _uiState.value
        if (s.steps.isEmpty()) {
            log("没有可保存的步骤")
            return
        }
        val existed = config.customPatterns().containsKey(name)
        config.savePattern(CustomPattern(name, s.steps, s.repeat))
        refreshPatterns(select = name)
        log(if (existed) "已覆盖自定义方案：$name" else "已保存自定义方案：$name")
    }

    fun loadSelectedPattern() {
        val name = _uiState.value.selectedPattern
        if (name.isEmpty()) {
            log("还没有保存的自定义方案")
            return
        }
        val pattern = config.customPatterns()[name]
        if (pattern == null) {
            log("未找到方案：$name")
            refreshPatterns()
            return
        }
        _uiState.update { it.copy(steps = pattern.steps, repeat = pattern.repeat) }
        log("已载入自定义方案：$name")
    }

    fun deleteSelectedPattern() {
        val name = _uiState.value.selectedPattern
        if (name.isEmpty()) return
        config.deletePattern(name)
        refreshPatterns()
        log("已删除自定义方案：$name")
    }

    private fun refreshPatterns(select: String? = null) {
        val names = config.customPatterns().keys.toList()
        _uiState.update { s ->
            val sel = when {
                select != null && select in names -> select
                s.selectedPattern in names -> s.selectedPattern
                else -> names.firstOrNull() ?: ""
            }
            s.copy(savedPatterns = names, selectedPattern = sel)
        }
    }

    // ---------- 连接管理 ----------

    fun connect() {
        val s = _uiState.value
        if (s.connecting || session != null) return
        val key = parseKey(s.authKey)
        if (key == null) {
            log("auth key 格式不正确（应为 32 位十六进制）")
            return
        }
        val address = s.address.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            log("手环地址格式不正确（示例 AA:BB:CC:DD:EE:FF）")
            return
        }
        val app = getApplication<Application>()
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            log("此设备不支持蓝牙")
            return
        }
        if (!adapter.isEnabled) {
            log("请先打开手机蓝牙")
            return
        }
        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            _uiState.update { it.copy(connecting = true) }
            log("正在连接手环 $address ...")
            var g: BandGatt? = null
            var band: BandSession? = null
            try {
                val device = adapter.getRemoteDevice(address)
                val newGatt = BandGatt(app)
                g = newGatt
                val mtu = withContext(Dispatchers.IO) { newGatt.connect(device, 25000) }
                val newBand = BandSession(newGatt, key, mtu)
                band = newBand
                withContext(Dispatchers.IO) { newBand.start() }
                gatt = newGatt
                session = newBand
                newGatt.onDisconnected = { onLinkLost(newGatt) }
                log("已连接并认证（MTU=$mtu）")
                _uiState.update { it.copy(connected = true, battery = null) }
                refreshBattery()
            } catch (e: CancellationException) {
                band?.close()
                g?.close()
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                log("连接失败: $msg")
                if (msg.contains("连接超时")) {
                    log("提示: 请点亮手环屏幕保持唤醒、强行停止小米运动健康，并确认手环未被电脑蓝牙占用")
                }
                band?.close()
                g?.close()
            } finally {
                _uiState.update { it.copy(connecting = false) }
            }
        }
    }

    fun disconnect() {
        val g = gatt
        val s = session
        gatt = null
        session = null
        vibrateJob?.cancel()
        viewModelScope.launch {
            s?.close()
            g?.close()
            _uiState.update { it.copy(connected = false, battery = null, vibrating = false) }
            log("已断开连接")
        }
    }

    private fun onLinkLost(g: BandGatt) {
        viewModelScope.launch {
            if (gatt !== g) return@launch
            gatt = null
            session = null
            vibrateJob?.cancel()
            _uiState.update { it.copy(connected = false, battery = null, vibrating = false) }
            log("连接已断开")
        }
    }

    private fun parseKey(text: String): ByteArray? {
        var t = text.trim()
        if (t.startsWith("0x", ignoreCase = true)) t = t.substring(2)
        if (t.length != 32) return null
        return try {
            t.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } catch (e: NumberFormatException) {
            null
        }
    }

    // ---------- 功能操作 ----------

    fun refreshBattery() {
        val s = session
        if (s == null) {
            log("未连接手环")
            return
        }
        viewModelScope.launch {
            try {
                val battery = withContext(Dispatchers.IO) { s.readBattery() }
                _uiState.update { it.copy(battery = battery) }
                log("电量: $battery%")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("读电量失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun sendPreset(preset: VibrationPreset) {
        val pairs = List(preset.repeat) { preset.onMs to preset.offMs }
        startPattern(pairs, "预设 ${preset.label}")
    }

    fun sendCustom() {
        val s = _uiState.value
        if (s.steps.isEmpty()) {
            log("请先添加至少一步节奏")
            return
        }
        val pairs = ArrayList<Pair<Int, Int>>()
        repeat(s.repeat) { pairs.addAll(s.steps) }
        startPattern(pairs, "自定义 ${s.steps.size} 步 × ${s.repeat} 次")
    }

    private fun startPattern(pairs: List<Pair<Int, Int>>, desc: String) {
        val s = session
        if (s == null) {
            log("未连接手环")
            return
        }
        if (vibrateJob?.isActive == true) {
            log("上一次震动尚未结束")
            return
        }
        _uiState.update { it.copy(vibrating = true) }
        vibrateJob = viewModelScope.launch {
            try {
                runPattern(s, pairs, desc)
            } catch (e: CancellationException) {
                // 已停止
            } catch (e: Exception) {
                log("震动失败: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                _uiState.update { it.copy(vibrating = false) }
            }
        }
    }

    private suspend fun runPattern(s: BandSession, pairs: List<Pair<Int, Int>>, desc: String) {
        val intensityCode = _uiState.value.intensity
        val level = INTENSITY_LEVELS.firstOrNull { it.key == intensityCode } ?: INTENSITY_LEVELS.first()
        val totalMs = pairs.sumOf { it.first.toLong() + it.second }
        val expanded = expandIntensity(pairs, level.duty)
        val chunks = splitPattern(expanded)
        if (chunks.isEmpty()) {
            log("震动节奏为空")
            return
        }
        val extra = if (level.duty >= 1.0) "" else "，强度 ${level.label}"
        log("发送震动: $desc（约 ${"%.1f".format(totalMs / 1000.0)}s$extra）")
        for ((idx, chunk) in chunks.withIndex()) {
            if (chunk.delayBeforeMs > 0) delay(chunk.delayBeforeMs.toLong())
            withContext(Dispatchers.IO) { s.sendPatternPairs(chunk.pairs) }
            if (idx < chunks.lastIndex) {
                val chunkMs = chunk.pairs.sumOf { it.first.toLong() + it.second }
                delay(chunkMs)
            }
        }
        log("震动指令已发送完毕")
    }

    fun stop() {
        val s = session
        if (s == null) {
            log("未连接手环")
            return
        }
        vibrateJob?.cancel()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { s.stopVibration() }
                log("已发送停止震动")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("停止失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    override fun onCleared() {
        vibrateJob?.cancel()
        connectJob?.cancel()
        val s = session
        val g = gatt
        session = null
        gatt = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
        try {
            g?.close()
        } catch (_: Exception) {
        }
        super.onCleared()
    }
}
