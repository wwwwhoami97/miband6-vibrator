package com.miband6.vibrator.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.miband6.vibrator.protocol.INTENSITY_LEVELS
import com.miband6.vibrator.protocol.PRESETS

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(viewModel: MainViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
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
                    Text("手环配置", style = MaterialTheme.typography.titleSmall)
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
