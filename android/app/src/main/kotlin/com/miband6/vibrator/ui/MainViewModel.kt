package com.miband6.vibrator.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miband6.vibrator.audio.AudioReactiveBus
import com.miband6.vibrator.audio.MediaProjectionService
import com.miband6.vibrator.auth.CloudDevice
import com.miband6.vibrator.auth.LoginStartResult
import com.miband6.vibrator.auth.XiaomiAccountClient
import com.miband6.vibrator.auth.XiaomiCredentials
import com.miband6.vibrator.ble.BandGatt
import com.miband6.vibrator.ble.BandScanner
import com.miband6.vibrator.ble.BandSession
import com.miband6.vibrator.ble.ScanCandidate
import com.miband6.vibrator.data.AppConfig
import com.miband6.vibrator.data.CustomPattern
import com.miband6.vibrator.data.SavedBand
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class WebAuthState(
    val notificationUrl: String,
    val deviceId: String,
    val status: String = "",
)

data class UiState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val battery: Int? = null,
    val address: String = "",
    val authKey: String = "",
    val bandName: String = "",
    val intensity: String = "strong",
    val steps: List<Pair<Int, Int>> = listOf(300 to 300),
    val repeat: Int = 3,
    val savedPatterns: List<String> = emptyList(),
    val selectedPattern: String = "",
    val savedBands: List<SavedBand> = emptyList(),
    val scanning: Boolean = false,
    val scanPerformed: Boolean = false,
    val scanResults: List<ScanCandidate> = emptyList(),
    val pendingScanDevice: ScanCandidate? = null,
    val loginDialogVisible: Boolean = false,
    val loginBusy: Boolean = false,
    val loginStatus: String = "",
    val loginAccount: String = "",
    val loginRegion: String = "cn",
    val webAuth: WebAuthState? = null,
    val cloudDevices: List<CloudDevice> = emptyList(),
    val audioActive: Boolean = false,
    val audioMode: String = "beat",
    val audioSensitivity: Int = 6,
    val vibrating: Boolean = false,
    val logLines: List<String> = emptyList(),
) {
    val canVibrate: Boolean get() = connected && !connecting && !vibrating && !audioActive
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
    private val scanner = BandScanner()
    private var scanJob: Job? = null
    private val xiaomiClient = XiaomiAccountClient()
    private var loginJob: Job? = null
    private var webAuthJob: Job? = null
    private var webAuthCreds: XiaomiCredentials? = null
    @Volatile
    private var webAuthEndUrl: String? = null
    @Volatile
    private var webAuthPragma: String? = null
    private var pendingLoginDevice: ScanCandidate? = null
    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()
    private var audioJob: Job? = null
    private var lastAudioErrorLog = 0L

    init {
        AudioReactiveBus.sensitivity = 0.6f
        viewModelScope.launch {
            AudioReactiveBus.errors.collect { msg -> onAudioError(msg) }
        }
        val patterns = config.customPatterns().keys.toList()
        val bands = config.savedBands()
        val activeAddress = config.address
        val activeBand = bands.firstOrNull { it.address.equals(activeAddress.trim(), ignoreCase = true) }
        _uiState.value = UiState(
            address = activeAddress,
            authKey = config.authKey,
            bandName = config.bandName.ifBlank { activeBand?.name ?: "" },
            intensity = config.intensity,
            savedPatterns = patterns,
            selectedPattern = patterns.firstOrNull() ?: "",
            savedBands = bands,
            loginAccount = config.xiaomiAccount,
            loginRegion = config.xiaomiRegion,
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

    // ---------- 扫描与多手环管理 ----------

    fun startScan() {
        val s = _uiState.value
        if (s.connected || s.connecting) {
            log("请先断开当前手环连接再扫描")
            return
        }
        if (s.scanning) return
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
        _uiState.update { it.copy(scanning = true, scanPerformed = true, scanResults = emptyList()) }
        log("开始扫描附近的小米手环6…")
        val seen = HashSet<String>()
        scanner.start(
            adapter,
            onResult = { item ->
                val isNew = seen.add(item.address)
                _uiState.update { st ->
                    if (!st.scanning) {
                        st
                    } else {
                        val rest = st.scanResults.filterNot { it.address == item.address }
                        st.copy(scanResults = (rest + item).sortedByDescending { it.rssi })
                    }
                }
                if (isNew) log("发现手环6: ${item.name.ifBlank { "小米手环6" }} (${item.address}) 信号 ${item.rssi}dBm")
            },
            onError = { msg ->
                log(msg)
                stopScanInternal()
            },
        )
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            delay(SCAN_DURATION_MS)
            if (_uiState.value.scanning) {
                stopScanInternal()
                val count = _uiState.value.scanResults.size
                log("扫描结束，共发现 $count 台手环6")
                if (count == 0) {
                    log("提示: 请点亮手环屏幕，强行停止小米运动健康/关闭其他设备蓝牙后重试")
                }
            }
        }
    }

    /** 用户手动停止扫描。 */
    fun stopScan() {
        if (!_uiState.value.scanning) return
        scanJob?.cancel()
        scanJob = null
        stopScanInternal()
        log("已停止扫描")
    }

    private fun stopScanInternal() {
        scanner.stop()
        if (_uiState.value.scanning) {
            _uiState.update { it.copy(scanning = false) }
        }
    }

    /** 点击扫描结果：已保存且 key 有效则直接选中并连接；否则弹出 key 输入框。 */
    fun onScanResultClick(item: ScanCandidate) {
        val s = _uiState.value
        if (s.connected || s.connecting) return
        val saved = config.savedBands().firstOrNull {
            it.address.equals(item.address.trim(), ignoreCase = true)
        }
        if (saved != null && parseKey(saved.authKey) != null) {
            stopScanInternal()
            scanJob?.cancel()
            scanJob = null
            selectBand(saved.address, saved.name.ifBlank { item.name }, saved.authKey)
            log("选择已保存手环：${saved.name.ifBlank { saved.address }}（${saved.address}）")
            connect()
        } else {
            _uiState.update { it.copy(pendingScanDevice = item) }
        }
    }

    fun cancelPendingDevice() {
        _uiState.update { it.copy(pendingScanDevice = null) }
    }

    /** 扫描到的新手环：填写 auth key 后选中并连接，连接成功后自动保存档案。 */
    fun connectPendingDevice(keyText: String) {
        val item = _uiState.value.pendingScanDevice ?: return
        if (parseKey(keyText) == null) {
            log("auth key 格式不正确（应为 32 位十六进制）")
            return
        }
        _uiState.update { it.copy(pendingScanDevice = null) }
        stopScanInternal()
        scanJob?.cancel()
        scanJob = null
        selectBand(item.address, item.name.ifBlank { "小米手环6" }, keyText.trim())
        log("选择手环：${item.name.ifBlank { item.address }}（${item.address}）")
        connect()
    }

    fun selectSavedBand(band: SavedBand) {
        val s = _uiState.value
        if (s.connected || s.connecting) {
            log("请先断开当前连接再切换手环")
            return
        }
        selectBand(band.address, band.name, band.authKey)
        log("已选择手环：${band.name.ifBlank { band.address }}（${band.address}）")
    }

    fun deleteSavedBand(band: SavedBand) {
        val s = _uiState.value
        if (s.connected || s.connecting) {
            log("请先断开当前连接再删除手环")
            return
        }
        config.deleteBand(band.address)
        refreshSavedBands()
        log("已删除保存的手环：${band.name.ifBlank { band.address }}（${band.address}）")
    }

    private fun selectBand(address: String, name: String, key: String) {
        val addr = address.trim().uppercase()
        val trimmedKey = key.trim()
        config.address = addr
        config.authKey = trimmedKey
        config.bandName = name
        _uiState.update { it.copy(address = addr, authKey = trimmedKey, bandName = name) }
    }

    private fun refreshSavedBands() {
        _uiState.update { it.copy(savedBands = config.savedBands()) }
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

    // ---------- 小米账号登录 ----------

    fun openLoginDialog() {
        pendingLoginDevice = null
        _uiState.update {
            it.copy(loginDialogVisible = true, loginStatus = "", cloudDevices = emptyList())
        }
    }

    /** 从扫描设备的 key 输入弹窗跳转到账号登录，登录后按 MAC 自动匹配该手环的 key。 */
    fun openLoginForPendingDevice() {
        val device = _uiState.value.pendingScanDevice ?: return
        pendingLoginDevice = device
        _uiState.update {
            it.copy(
                pendingScanDevice = null,
                loginDialogVisible = true,
                loginStatus = "",
                cloudDevices = emptyList(),
            )
        }
    }

    fun closeLoginDialog() {
        if (_uiState.value.loginBusy) return
        _uiState.update { it.copy(loginDialogVisible = false, loginStatus = "") }
    }

    fun clearCloudDevices() {
        _uiState.update { it.copy(cloudDevices = emptyList()) }
    }

    fun loginXiaomi(account: String, password: String, region: String) {
        val user = account.trim()
        val pwd = password
        val reg = region.trim().lowercase().ifBlank { "cn" }
        if (user.isEmpty() || pwd.isEmpty()) {
            _uiState.update { it.copy(loginStatus = "请填写小米账号和密码") }
            return
        }
        if (_uiState.value.loginBusy || _uiState.value.webAuth != null) return
        if (_uiState.value.connected || _uiState.value.connecting) {
            _uiState.update { it.copy(loginStatus = "请先断开手环连接再登录账号") }
            return
        }
        config.xiaomiAccount = user
        config.xiaomiRegion = reg
        loginJob?.cancel()
        loginJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    loginBusy = true,
                    loginStatus = "正在登录小米账号…",
                    loginAccount = user,
                    loginRegion = reg,
                )
            }
            log("开始登录小米账号…")
            try {
                val result = withContext(Dispatchers.IO) { xiaomiClient.beginLogin(user, pwd) }
                when (result) {
                    is LoginStartResult.Need2Fa -> {
                        webAuthCreds = result.credentials
                        webAuthEndUrl = null
                        webAuthPragma = null
                        _uiState.update {
                            it.copy(
                                loginBusy = false,
                                loginStatus = "需要二次验证",
                                loginDialogVisible = false,
                                webAuth = WebAuthState(result.notificationUrl, result.deviceId),
                            )
                        }
                        log("小米账号要求二次验证，请在页面中完成验证")
                        startWebAuthPolling(reg)
                    }
                    is LoginStartResult.Success -> {
                        log("登录成功，正在读取已绑定设备…")
                        _uiState.update { it.copy(loginStatus = "正在读取设备列表…") }
                        val devices = withContext(Dispatchers.IO) {
                            xiaomiClient.fetchCloudDevices(result.credentials, reg)
                        }
                        onLoginDevicesFetched(devices)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                log("登录失败: $msg")
                _uiState.update {
                    it.copy(loginBusy = false, loginStatus = "登录失败: $msg", loginDialogVisible = true)
                }
            }
        }
    }

    fun cancelLogin() {
        loginJob?.cancel()
        loginJob = null
        webAuthJob?.cancel()
        webAuthJob = null
        webAuthCreds = null
        webAuthEndUrl = null
        webAuthPragma = null
        pendingLoginDevice = null
        _uiState.update {
            it.copy(loginBusy = false, loginStatus = "", webAuth = null, loginDialogVisible = true)
        }
        log("已取消登录")
    }

    fun cancelWebAuth() {
        if (_uiState.value.webAuth == null) return
        webAuthJob?.cancel()
        webAuthJob = null
        webAuthCreds = null
        webAuthEndUrl = null
        webAuthPragma = null
        pendingLoginDevice = null
        _uiState.update {
            it.copy(
                webAuth = null,
                loginBusy = false,
                loginStatus = "已取消二次验证",
                loginDialogVisible = true,
            )
        }
        log("已取消二次验证")
    }

    /** WebView 回调：记录访问到的 URL，用于提取 Auth2/end 地址。 */
    fun reportWebAuthUrl(url: String) {
        if (_uiState.value.webAuth == null) return
        if (url.contains("serviceLoginAuth2/end", ignoreCase = true)) {
            webAuthEndUrl = url
        }
    }

    /** WebView 回调：记录 JS 捕获到的 extension-pragma 响应头（含 ssecurity）。 */
    fun reportWebAuthPragma(header: String) {
        if (_uiState.value.webAuth == null) return
        if (header.contains("ssecurity")) {
            webAuthPragma = header
        }
    }

    private fun startWebAuthPolling(region: String) {
        webAuthJob?.cancel()
        webAuthJob = viewModelScope.launch {
            val creds = webAuthCreds ?: return@launch
            val deadline = System.currentTimeMillis() + 300_000L
            var resolved: XiaomiCredentials? = null
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(700)
                if (_uiState.value.webAuth == null) return@launch
                val cookies = collectWebViewCookies()
                if (cookies["serviceToken"].isNullOrBlank() || cookies["cUserId"].isNullOrBlank()) continue
                _uiState.update { st ->
                    st.copy(webAuth = st.webAuth?.copy(status = "验证完成，正在获取登录凭证…"))
                }
                try {
                    resolved = withContext(Dispatchers.IO) {
                        xiaomiClient.complete2Fa(creds, cookies, webAuthEndUrl, webAuthPragma)
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = e.message ?: e.javaClass.simpleName
                    log("二次验证后获取凭证失败: $msg")
                    webAuthJob = null
                    _uiState.update {
                        it.copy(
                            webAuth = null,
                            loginBusy = false,
                            loginStatus = "二次验证后获取凭证失败: $msg",
                            loginDialogVisible = true,
                        )
                    }
                    return@launch
                }
            }
            val finalCreds = resolved
            if (finalCreds == null) {
                if (isActive && _uiState.value.webAuth != null) {
                    log("二次验证超时")
                    _uiState.update {
                        it.copy(
                            webAuth = null,
                            loginBusy = false,
                            loginStatus = "二次验证超时，请重试",
                            loginDialogVisible = true,
                        )
                    }
                }
                return@launch
            }
            webAuthCreds = null
            webAuthEndUrl = null
            webAuthPragma = null
            _uiState.update { it.copy(webAuth = null) }
            log("二次验证完成，正在读取已绑定设备…")
            try {
                val devices = withContext(Dispatchers.IO) {
                    xiaomiClient.fetchCloudDevices(finalCreds, region)
                }
                onLoginDevicesFetched(devices)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                log("读取设备列表失败: $msg")
                _uiState.update {
                    it.copy(
                        loginBusy = false,
                        loginStatus = "读取设备列表失败: $msg",
                        loginDialogVisible = true,
                        webAuth = null,
                    )
                }
            }
        }
    }

    private fun collectWebViewCookies(): Map<String, String> {
        val cm = CookieManager.getInstance()
        val result = LinkedHashMap<String, String>()
        for (url in COOKIE_URLS) {
            val raw = try {
                cm.getCookie(url)
            } catch (_: Exception) {
                null
            } ?: continue
            for (part in raw.split(";")) {
                val kv = part.trim()
                val idx = kv.indexOf('=')
                if (idx <= 0) continue
                val name = kv.substring(0, idx).trim()
                val value = kv.substring(idx + 1).trim()
                if (name.isNotEmpty() && !result.containsKey(name)) result[name] = value
            }
        }
        return result
    }

    private fun onLoginDevicesFetched(devices: List<CloudDevice>) {
        log("读取到 ${devices.size} 台已绑定设备")
        for (d in devices) {
            log("设备: ${d.name} MAC=${d.mac} auth_key=${if (d.authKey.isNotBlank()) "有" else "无"}")
        }
        val pending = pendingLoginDevice
        if (pending != null) {
            val match = devices.firstOrNull {
                it.mac.equals(pending.address, ignoreCase = true) && parseKey(it.authKey) != null
            }
            if (match != null) {
                pendingLoginDevice = null
                val name = match.name.ifBlank { pending.name.ifBlank { "小米手环6" } }
                selectBand(pending.address, name, match.authKey)
                _uiState.update {
                    it.copy(
                        loginBusy = false,
                        loginStatus = "",
                        loginDialogVisible = false,
                        cloudDevices = emptyList(),
                    )
                }
                log("已从账号匹配到手环 ${match.name}（${match.mac}）的 auth key")
                connect()
                return
            }
            log("未在账号设备中找到与扫描手环 MAC 匹配的设备")
        }
        pendingLoginDevice = null
        if (devices.isEmpty()) {
            _uiState.update {
                it.copy(
                    loginBusy = false,
                    loginStatus = "登录成功，但账号下未找到已绑定设备",
                    loginDialogVisible = true,
                    cloudDevices = emptyList(),
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                loginBusy = false,
                loginStatus = "",
                loginDialogVisible = false,
                cloudDevices = devices,
            )
        }
    }

    fun importCloudDevice(device: CloudDevice) {
        val key = parseKey(device.authKey)
        if (key == null) {
            log("该设备的 auth key 格式无效")
            return
        }
        val addr = device.mac.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(addr)) {
            log("该设备 MAC 地址无效: ${device.mac}")
            return
        }
        val name = device.name.ifBlank { "小米手环6" }
        val existing = config.savedBands().firstOrNull { it.address.equals(addr, ignoreCase = true) }
        config.saveBand(
            SavedBand(
                address = addr,
                name = name,
                authKey = device.authKey.trim(),
                lastConnectedAt = existing?.lastConnectedAt ?: 0L,
            )
        )
        refreshSavedBands()
        selectBand(addr, name, device.authKey.trim())
        _uiState.update { it.copy(cloudDevices = emptyList(), loginDialogVisible = false) }
        log("已从账号导入手环档案：$name（$addr）")
    }

    // ---------- 音频律动（捕获手机正在播放的声音） ----------

    fun setAudioMode(mode: String) {
        if (mode != "beat" && mode != "level") return
        _uiState.update { it.copy(audioMode = mode) }
        if (_uiState.value.audioActive) {
            log("已切换音频模式：${if (mode == "beat") "节拍模式" else "音量律动"}")
        }
    }

    fun setAudioSensitivity(value: Int) {
        val v = value.coerceIn(1, 10)
        AudioReactiveBus.sensitivity = v / 10f
        _uiState.update { it.copy(audioSensitivity = v) }
    }

    /** 用户已同意 MediaProjection 授权后调用：启动前台服务捕获系统播放音频，并开始驱动震动。 */
    fun startAudioReactive(resultCode: Int, data: Intent) {
        val s = _uiState.value
        val sess = session
        if (!s.connected || sess == null) {
            log("请先连接手环再开启音频律动")
            return
        }
        if (s.audioActive) return
        if (s.vibrating || vibrateJob?.isActive == true) {
            log("请先停止当前震动")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            log("Android 10 以下不支持捕获系统播放音频")
            return
        }
        AudioReactiveBus.clearUpdates()
        AudioReactiveBus.sensitivity = s.audioSensitivity / 10f
        _audioLevel.value = 0f
        _uiState.update { it.copy(audioActive = true) }
        val app = getApplication<Application>()
        val intent = Intent(app, MediaProjectionService::class.java).apply {
            action = MediaProjectionService.ACTION_START
            putExtra(MediaProjectionService.EXTRA_RESULT_CODE, resultCode)
            putExtra(MediaProjectionService.EXTRA_RESULT_DATA, data)
        }
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            _uiState.update { it.copy(audioActive = false) }
            log("启动系统音频捕获服务失败: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        log("开始音频律动（${if (s.audioMode == "beat") "节拍模式" else "音量律动"}），请播放声音")
        audioJob?.cancel()
        audioJob = viewModelScope.launch {
            try {
                runAudioReactiveLoop(sess)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("音频律动异常: ${e.message ?: e.javaClass.simpleName}")
                stopAudioReactive(sendStop = false)
            }
        }
    }

    fun stopAudioReactive(sendStop: Boolean = true) {
        val wasActive = _uiState.value.audioActive || audioJob?.isActive == true
        val job = audioJob
        audioJob = null
        if (_uiState.value.audioActive) {
            _uiState.update { it.copy(audioActive = false) }
        }
        _audioLevel.value = 0f
        stopAudioService()
        viewModelScope.launch {
            try {
                job?.cancel()
                if (job != null) {
                    try {
                        job.join()
                    } catch (_: Exception) {
                    }
                }
                if (sendStop) {
                    val s = session
                    if (s != null) {
                        try {
                            withContext(Dispatchers.IO) { s.stopVibration() }
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: CancellationException) {
            }
        }
        if (wasActive) log("已停止音频律动")
    }

    private fun stopAudioService() {
        val app = getApplication<Application>()
        try {
            app.stopService(Intent(app, MediaProjectionService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun onAudioError(msg: String) {
        if (!_uiState.value.audioActive) return
        val job = audioJob
        audioJob = null
        job?.cancel()
        _uiState.update { it.copy(audioActive = false, vibrating = false) }
        _audioLevel.value = 0f
        stopAudioService()
        log("音频律动结束: $msg")
    }

    private suspend fun runAudioReactiveLoop(sess: BandSession) {
        var lastPulse = 0L
        var lastWasLoud = false
        while (currentCoroutineIsActive()) {
            val update = withTimeoutOrNull(300) { AudioReactiveBus.updates.receive() }
            if (update == null) {
                _audioLevel.value = 0f
                if (_uiState.value.audioMode == "level" && lastWasLoud) {
                    sendAudioPulse(sess, null)
                    lastWasLoud = false
                }
                continue
            }
            _audioLevel.value = update.level
            val now = SystemClock.elapsedRealtime()
            when (_uiState.value.audioMode) {
                "beat" -> {
                    if (update.onset && now - lastPulse >= 160) {
                        lastPulse = now
                        val pulse = (70 + 90 * update.level.coerceIn(0.2f, 1f)).toInt()
                        sendAudioPulse(sess, listOf(pulse to 0))
                    }
                }
                else -> {
                    if (now - lastPulse < 120) continue
                    lastPulse = now
                    if (update.level < 0.35f) {
                        if (lastWasLoud) {
                            sendAudioPulse(sess, null)
                            lastWasLoud = false
                        }
                    } else {
                        val norm = ((update.level - 0.35f) / 0.65f).coerceIn(0f, 1f)
                        val onMs = (50 + 90 * norm).toInt()
                        sendAudioPulse(sess, listOf(onMs to 0))
                        lastWasLoud = true
                    }
                }
            }
        }
    }

    private suspend fun sendAudioPulse(sess: BandSession, pairs: List<Pair<Int, Int>>?) {
        try {
            withContext(Dispatchers.IO) {
                if (pairs == null) {
                    sess.stopVibration()
                } else {
                    val code = _uiState.value.intensity
                    val duty = INTENSITY_LEVELS.firstOrNull { it.key == code }?.duty ?: 1.0
                    sess.sendPatternPairs(expandIntensity(pairs, duty))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAudioErrorLog > 2000) {
                lastAudioErrorLog = now
                log("音频震动失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun currentCoroutineIsActive(): Boolean = kotlinx.coroutines.currentCoroutineContext().isActive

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
        if (_uiState.value.scanning) {
            scanJob?.cancel()
            scanJob = null
            stopScanInternal()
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
                val current = _uiState.value
                val name = current.bandName.ifBlank { "小米手环6" }
                config.bandName = name
                config.saveBand(
                    SavedBand(
                        address = address,
                        name = name,
                        authKey = current.authKey.trim(),
                        lastConnectedAt = System.currentTimeMillis(),
                    )
                )
                refreshSavedBands()
                _uiState.update { it.copy(connected = true, battery = null, bandName = name) }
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
        if (_uiState.value.audioActive || audioJob?.isActive == true) {
            stopAudioReactive(sendStop = false)
        }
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
            if (_uiState.value.audioActive || audioJob?.isActive == true) {
                stopAudioReactive(sendStop = false)
            }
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
        if (_uiState.value.audioActive) {
            log("音频律动进行中，请先停止音频律动")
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
        if (_uiState.value.audioActive || audioJob?.isActive == true) {
            stopAudioReactive(sendStop = true)
            return
        }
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
        scanJob?.cancel()
        loginJob?.cancel()
        webAuthJob?.cancel()
        audioJob?.cancel()
        audioJob = null
        stopAudioService()
        AudioReactiveBus.clearUpdates()
        _audioLevel.value = 0f
        scanner.stop()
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

    companion object {
        private const val SCAN_DURATION_MS = 10_000L

        private val COOKIE_URLS = listOf(
            "https://account.xiaomi.com/",
            "https://sts.api.io.mi.com/",
            "https://sts-hlth.io.mi.com/",
            "https://hlth.io.mi.com/",
            "https://api.io.mi.com/",
            "https://mi.com/",
        )
    }
}
