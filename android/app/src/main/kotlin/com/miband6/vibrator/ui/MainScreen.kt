package com.miband6.vibrator.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.miband6.vibrator.auth.CloudDevice
import com.miband6.vibrator.ble.ScanCandidate
import com.miband6.vibrator.protocol.INTENSITY_LEVELS
import com.miband6.vibrator.protocol.PRESETS
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(viewModel: MainViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val audioLevel by viewModel.audioLevel.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showSaveDialog by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.BLUETOOTH_CONNECT] == true ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        if (granted) viewModel.connect() else viewModel.report("未授予附近设备（蓝牙）权限，无法连接手环")
    }

    val onConnectClick: () -> Unit = {
        if (state.connected) {
            viewModel.disconnect()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                viewModel.connect()
            } else {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_SCAN,
                    )
                )
            }
        } else {
            viewModel.connect()
        }
    }

    val scanPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val allGranted = scanPermissions().all { perm ->
            result[perm] == true ||
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            viewModel.startScan()
        } else {
            viewModel.report("未授予扫描所需权限，无法扫描附近手环")
        }
    }

    val onScanClick: () -> Unit = {
        if (state.scanning) {
            viewModel.stopScan()
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled(context)) {
            viewModel.report("Android 11 及以下需要开启系统定位才能扫描 BLE，请打开定位后重试")
        } else {
            val missing = scanPermissions().filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                viewModel.startScan()
            } else {
                scanPermissionLauncher.launch(missing.toTypedArray())
            }
        }
    }

    val audioProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.startAudioReactive(result.resultCode, data)
        } else {
            viewModel.report("已取消系统音频捕获授权")
        }
    }

    val onAudioClick: () -> Unit = {
        when {
            state.audioActive -> viewModel.stopAudioReactive()
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> viewModel.report("Android 10 以下不支持捕获系统播放音频")
            !state.connected -> viewModel.report("请先连接手环")
            state.vibrating -> viewModel.report("请先停止当前震动")
            else -> {
                val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                audioProjectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶部状态与连接
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = buildString {
                        append(
                            when {
                                state.connected -> "已连接"
                                state.connecting -> "连接中..."
                                else -> "未连接"
                            }
                        )
                        if (state.connected && state.bandName.isNotBlank()) append(" · ${state.bandName}")
                        state.battery?.let { append(" · 电量 $it%") }
                    },
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (state.connected) {
                    TextButton(onClick = viewModel::refreshBattery) { Text("刷新电量") }
                }
                Button(onClick = onConnectClick, enabled = !state.connecting) {
                    Text(if (state.connected) "断开" else "连接")
                }
            }

            // 手环配置
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (state.bandName.isNotBlank()) "手环配置 · ${state.bandName}" else "手环配置",
                        style = MaterialTheme.typography.titleSmall,
                    )

                    // 已保存手环列表
                    if (state.savedBands.isNotEmpty()) {
                        Text("已保存手环", style = MaterialTheme.typography.labelMedium)
                        state.savedBands.forEach { band ->
                            val isCurrent = band.address.equals(state.address.trim(), ignoreCase = true)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = band.name.ifBlank { "小米手环6" } + if (isCurrent) "（当前）" else "",
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = band.address,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(
                                    onClick = { viewModel.selectSavedBand(band) },
                                    enabled = !state.connected && !state.connecting && !isCurrent,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) { Text("选择") }
                                TextButton(
                                    onClick = { viewModel.deleteSavedBand(band) },
                                    enabled = !state.connected && !state.connecting,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) { Text("删除") }
                            }
                        }
                    }

                    // 扫描附近小米手环6
                    Button(
                        onClick = onScanClick,
                        enabled = !state.connected && !state.connecting,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (state.scanning) "停止扫描" else "扫描附近的小米手环6") }
                    if (state.scanning) {
                        Text(
                            "正在扫描…（约 10 秒，请保持手环亮屏且未被其他设备连接）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (state.scanResults.isNotEmpty()) {
                        Text("扫描结果（点击选择并连接）", style = MaterialTheme.typography.labelMedium)
                        state.scanResults.forEach { item ->
                            val saved = state.savedBands.any { it.address.equals(item.address, true) }
                            val isCurrent = item.address.equals(state.address.trim(), true)
                            OutlinedButton(
                                onClick = { viewModel.onScanResultClick(item) },
                                enabled = !state.connected && !state.connecting,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    horizontalAlignment = Alignment.Start,
                                ) {
                                    Text(
                                        text = item.name.ifBlank { "小米手环6" } + when {
                                            saved && isCurrent -> " · 已保存 · 当前"
                                            saved -> " · 已保存"
                                            isCurrent -> " · 当前"
                                            else -> ""
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = item.address,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text("${item.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    } else if (!state.scanning && state.scanPerformed) {
                        Text(
                            "未发现附近的小米手环6：请点亮手环屏幕，强行停止「小米运动健康」，关闭电脑/其他设备蓝牙后重试；也可手动输入下方地址。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // 小米账号登录获取密钥
                    OutlinedButton(
                        onClick = viewModel::openLoginDialog,
                        enabled = !state.connected && !state.connecting && !state.loginBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("小米账号登录获取密钥") }

                    // 手动输入（兜底/高级）
                    OutlinedTextField(
                        value = state.address,
                        onValueChange = viewModel::updateAddress,
                        label = { Text("手环蓝牙地址") },
                        enabled = !state.connected && !state.connecting,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.authKey,
                        onValueChange = viewModel::updateAuthKey,
                        label = { Text("auth key（32 位十六进制）") },
                        enabled = !state.connected && !state.connecting,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "连接成功的手环会自动保存为档案，下次可直接选择或从扫描结果一键连接",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 震动强度
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("震动强度", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        INTENSITY_LEVELS.forEach { level ->
                            FilterChip(
                                selected = state.intensity == level.key,
                                onClick = { viewModel.setIntensity(level.key) },
                                label = { Text(level.label) },
                            )
                        }
                    }
                    Text(
                        "手环6 无原生振幅调节，中/弱通过脉冲占空比模拟",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 预设模式
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("预设模式", style = MaterialTheme.typography.titleSmall)
                    PRESETS.chunked(2).forEach { rowPresets ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            rowPresets.forEach { preset ->
                                OutlinedButton(
                                    onClick = { viewModel.sendPreset(preset) },
                                    enabled = state.canVibrate,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(preset.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (rowPresets.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            // 自定义震动
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("自定义震动", style = MaterialTheme.typography.titleSmall)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PatternDropdown(
                            names = state.savedPatterns,
                            selected = state.selectedPattern,
                            onSelect = viewModel::selectPattern,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = viewModel::loadSelectedPattern,
                            enabled = state.savedPatterns.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("载入") }
                        OutlinedButton(
                            onClick = viewModel::deleteSelectedPattern,
                            enabled = state.savedPatterns.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("删除") }
                    }

                    state.steps.forEachIndexed { index, step ->
                        StepRow(
                            index = index,
                            step = step,
                            canRemove = state.steps.size > 1,
                            onChanged = { on, off -> viewModel.updateStep(index, on, off) },
                            onMoveUp = { viewModel.moveStep(index, -1) },
                            onMoveDown = { viewModel.moveStep(index, 1) },
                            onRemove = { viewModel.removeStep(index) },
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = viewModel::addStep,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) { Text("添加步骤") }
                        Spacer(Modifier.weight(1f))
                        Text("重复", style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(
                            onClick = { viewModel.setRepeat(state.repeat - 1) },
                            enabled = state.repeat > 1,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text("−") }
                        Text(state.repeat.toString(), style = MaterialTheme.typography.bodyLarge)
                        OutlinedButton(
                            onClick = { viewModel.setRepeat(state.repeat + 1) },
                            enabled = state.repeat < 255,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text("+") }
                    }

                    Text(
                        "总时长：${"%.1f".format(state.totalMs / 1000.0)}s（${state.steps.size} 步 × ${state.repeat} 次）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showSaveDialog = true },
                            modifier = Modifier.weight(1f),
                        ) { Text("保存为…") }
                        Button(
                            onClick = viewModel::sendCustom,
                            enabled = state.canVibrate,
                            modifier = Modifier.weight(1f),
                        ) { Text("试震") }
                    }
                }
            }

            // 音频律动
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("音频律动（跟随手机正在播放的声音）", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.audioMode == "beat",
                            onClick = { viewModel.setAudioMode("beat") },
                            label = { Text("节拍模式") },
                        )
                        FilterChip(
                            selected = state.audioMode == "level",
                            onClick = { viewModel.setAudioMode("level") },
                            label = { Text("音量律动") },
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("灵敏度", style = MaterialTheme.typography.bodyMedium)
                        Slider(
                            value = state.audioSensitivity.toFloat(),
                            onValueChange = { viewModel.setAudioSensitivity(it.roundToInt()) },
                            valueRange = 1f..10f,
                            steps = 8,
                            modifier = Modifier.weight(1f),
                        )
                        Text(state.audioSensitivity.toString(), style = MaterialTheme.typography.bodySmall)
                    }
                    LinearProgressIndicator(
                        progress = { audioLevel.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = onAudioClick,
                        enabled = state.audioActive ||
                            (state.connected && !state.connecting && !state.vibrating),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (state.audioActive) "停止律动" else "开始律动") }
                    Text(
                        when {
                            state.audioActive -> "正在跟随手机声音震动，可点「停止律动」或「停止震动」结束"
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> "Android 10 以下不支持捕获系统播放音频"
                            !state.connected -> "连接手环后可开启：播放手机声音时手环随之震动"
                            else -> "开始时系统会弹出屏幕录制/投射授权，本功能仅用于捕获应用播放的声音，不采集屏幕内容"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 停止震动
            Button(
                onClick = viewModel::stop,
                enabled = state.connected,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text("停止震动") }

            // 日志
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("日志", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.width(4.dp))
                    state.logLines.takeLast(12).forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            ),
                        )
                    }
                }
            }
        }
    }

    state.pendingScanDevice?.let { device ->
        AuthKeyDialog(
            device = device,
            onDismiss = viewModel::cancelPendingDevice,
            onConfirm = { key -> viewModel.connectPendingDevice(key) },
            onCloudLogin = viewModel::openLoginForPendingDevice,
        )
    }

    if (state.loginDialogVisible) {
        XiaomiLoginDialog(
            initialAccount = state.loginAccount,
            initialRegion = state.loginRegion,
            busy = state.loginBusy,
            status = state.loginStatus,
            onLogin = { account, password, region -> viewModel.loginXiaomi(account, password, region) },
            onCancelBusy = viewModel::cancelLogin,
            onDismiss = viewModel::closeLoginDialog,
        )
    }

    state.webAuth?.let { auth ->
        WebAuthDialog(
            state = auth,
            onUrl = viewModel::reportWebAuthUrl,
            onPragma = viewModel::reportWebAuthPragma,
            onCancel = viewModel::cancelWebAuth,
        )
    }

    if (state.cloudDevices.isNotEmpty()) {
        CloudDevicesDialog(
            devices = state.cloudDevices,
            onSelect = viewModel::importCloudDevice,
            onDismiss = viewModel::clearCloudDevices,
        )
    }

    if (showSaveDialog) {
        var name by remember { mutableStateOf(state.selectedPattern) }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("保存自定义方案") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("方案名称") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.savePattern(name)
                    showSaveDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("取消") }
            },
        )
    }
}

private fun scanPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

private fun isLocationEnabled(context: Context): Boolean {
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        lm.isLocationEnabled
    } else {
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
}

@Composable
private fun AuthKeyDialog(
    device: ScanCandidate,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onCloudLogin: () -> Unit,
) {
    var key by remember(device.address) { mutableStateOf("") }
    var error by remember(device.address) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("输入手环 auth key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${device.name.ifBlank { "小米手环6" }}（${device.address}）",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        error = ""
                    },
                    label = { Text("auth key（32 位十六进制）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    isError = error.isNotEmpty(),
                    supportingText = {
                        Text(error.ifBlank { "首次连接该手环需填写，也可从小米账号自动获取" })
                    },
                )
                TextButton(
                    onClick = onCloudLogin,
                    contentPadding = PaddingValues(0.dp),
                ) { Text("从小米账号自动获取 auth key") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val k = key.trim()
                val hex = if (k.startsWith("0x", ignoreCase = true)) k.substring(2) else k
                if (hex.length != 32 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                    error = "auth key 应为 32 位十六进制"
                } else {
                    onConfirm(k)
                }
            }) { Text("连接") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun XiaomiLoginDialog(
    initialAccount: String,
    initialRegion: String,
    busy: Boolean,
    status: String,
    onLogin: (String, String, String) -> Unit,
    onCancelBusy: () -> Unit,
    onDismiss: () -> Unit,
) {
    var account by remember { mutableStateOf(initialAccount) }
    var password by remember { mutableStateOf("") }
    var region by remember { mutableStateOf(initialRegion.ifBlank { "cn" }) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("小米账号登录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = account,
                    onValueChange = { account = it },
                    label = { Text("账号（手机号/邮箱）") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = region,
                    onValueChange = { region = it },
                    label = { Text("服务器地区（cn/us/de/ru/sg/tw/in/i2）") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (status.isNotBlank()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status.contains("失败") || status.contains("错误") || status.contains("超时")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Text(
                    "登录仅用于从小米云端读取已绑定手环的 auth key，密码不会保存",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onLogin(account, password, region) },
                enabled = !busy,
            ) { Text(if (busy) "请稍候…" else "登录") }
        },
        dismissButton = {
            TextButton(onClick = { if (busy) onCancelBusy() else onDismiss() }) {
                Text(if (busy) "取消登录" else "取消")
            }
        },
    )
}

private class WebAuthBridge(private val onPragma: (String) -> Unit) {
    @JavascriptInterface
    fun onExtensionPragma(header: String) {
        onPragma(header)
    }
}

private const val PRAGMA_HOOK_JS = """
(function(){
  if (window.__miBandHook) return;
  window.__miBandHook = true;
  function report(h) {
    if (h && h.indexOf('ssecurity') >= 0) {
      try { window.MiBandBridge.onExtensionPragma(String(h)); } catch (e) {}
    }
  }
  var origOpen = XMLHttpRequest.prototype.open;
  var origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function() {
    this.__mbHooked = false;
    return origOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function() {
    var xhr = this;
    if (!xhr.__mbHooked) {
      xhr.__mbHooked = true;
      xhr.addEventListener('readystatechange', function() {
        try {
          var h = xhr.getResponseHeader('extension-pragma');
          if (h) report(h);
        } catch (e) {}
      });
    }
    return origSend.apply(this, arguments);
  };
  var origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function() {
      return origFetch.apply(this, arguments).then(function(resp) {
        try {
          var h = resp.headers && resp.headers.get('extension-pragma');
          if (h) report(h);
        } catch (e) {}
        return resp;
      });
    };
  }
})();
"""

@Composable
private fun WebAuthDialog(
    state: WebAuthState,
    onUrl: (String) -> Unit,
    onPragma: (String) -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        androidx.compose.material3.Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("小米账号二次验证", style = MaterialTheme.typography.titleMedium)
                        Text(
                            state.status.ifBlank { "请按页面提示完成验证" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onCancel) { Text("取消") }
                }
                key(state.notificationUrl) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)
                                cm.removeAllCookies(null)
                                cm.setCookie(
                                    "https://account.xiaomi.com",
                                    "deviceId=${state.deviceId}; Domain=.xiaomi.com; Path=/",
                                )
                                addJavascriptInterface(WebAuthBridge(onPragma), "MiBandBridge")
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        if (!url.isNullOrBlank()) onUrl(url)
                                    }

                                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        if (!url.isNullOrBlank()) onUrl(url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        view?.evaluateJavascript(PRAGMA_HOOK_JS, null)
                                    }
                                }
                                loadUrl(state.notificationUrl)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudDevicesDialog(
    devices: List<CloudDevice>,
    onSelect: (CloudDevice) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("账号下的设备") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                devices.forEach { device ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = device.name.ifBlank { "未知设备" },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = device.mac.ifBlank { "（无 MAC）" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val valid = device.authKey.length >= 32
                        TextButton(
                            onClick = { onSelect(device) },
                            enabled = valid,
                        ) { Text("使用") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun PatternDropdown(
    names: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = names.isNotEmpty(),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (selected.isEmpty()) "（无已保存方案）" else selected,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            names.forEach { name ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        onSelect(name)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun StepRow(
    index: Int,
    step: Pair<Int, Int>,
    canRemove: Boolean,
    onChanged: (Int, Int) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    var onText by remember(step) { mutableStateOf(step.first.toString()) }
    var offText by remember(step) { mutableStateOf(step.second.toString()) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "${index + 1}",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(18.dp),
        )
        OutlinedTextField(
            value = onText,
            onValueChange = { text ->
                val filtered = text.filter { it.isDigit() }.take(5)
                onText = filtered
                val v = filtered.toIntOrNull()
                if (v != null && v in 1..65535) onChanged(v, step.second)
            },
            label = { Text("震(ms)", fontSize = 10.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = offText,
            onValueChange = { text ->
                val filtered = text.filter { it.isDigit() }.take(5)
                offText = filtered
                val v = filtered.toIntOrNull()
                if (v != null && v in 0..65535) onChanged(step.first, v)
            },
            label = { Text("停(ms)", fontSize = 10.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onMoveUp,
            enabled = index > 0,
            contentPadding = PaddingValues(2.dp),
            modifier = Modifier.widthIn(min = 26.dp),
        ) { Text("↑") }
        TextButton(
            onClick = onMoveDown,
            contentPadding = PaddingValues(2.dp),
            modifier = Modifier.widthIn(min = 26.dp),
        ) { Text("↓") }
        TextButton(
            onClick = onRemove,
            enabled = canRemove,
            contentPadding = PaddingValues(2.dp),
            modifier = Modifier.widthIn(min = 26.dp),
        ) { Text("✕") }
    }
}
