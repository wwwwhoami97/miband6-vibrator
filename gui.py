r"""Mi Smart Band 6 震动控制 PySide6 界面。

运行：.\.venv\Scripts\python.exe gui.py
"""

import asyncio
import sys
from datetime import datetime

import qasync
from bleak import BleakClient
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (
    QAbstractItemView,
    QApplication,
    QComboBox,
    QDialog,
    QFormLayout,
    QGridLayout,
    QGroupBox,
    QHBoxLayout,
    QHeaderView,
    QInputDialog,
    QLabel,
    QLineEdit,
    QMainWindow,
    QMessageBox,
    QPlainTextEdit,
    QProgressBar,
    QPushButton,
    QSlider,
    QSpinBox,
    QTableWidget,
    QVBoxLayout,
    QWidget,
)

import audio_vibe
import fetch_key
import miband6 as mb

PRESET_LABELS = {
    "short": "短震 200/200×1",
    "medium": "中震 300/600×1",
    "long": "长震 1000/500×1",
    "staccato": "连震 100/100×5",
    "heartbeat": "心跳 80/120×8",
    "alarm": "闹钟 500/500×5",
}

REGION_LABELS = {
    "cn": "中国大陆 (cn)",
    "sg": "新加坡 (sg)",
    "de": "德国 (de)",
    "us": "美国 (us)",
    "ru": "俄罗斯 (ru)",
    "in": "印度 (in)",
}


class LoginDialog(QDialog):
    """小米账号登录对话框：收集账号密码，登录流程由主窗口异步执行。"""

    start_requested = Signal(str, str, str)  # 账号, 密码, 地区

    def __init__(self, parent=None, account="", region="cn"):
        super().__init__(parent)
        self.setWindowTitle("小米账号登录 / 获取 auth key")
        self.setMinimumWidth(440)
        self._running = False

        layout = QVBoxLayout(self)
        tip = QLabel(
            "登录小米账号后自动读取已绑定手环的 auth key 并写入 config.json。\n"
            "若账号触发二次验证，会打开 Edge 浏览器窗口，请在浏览器中完成验证。\n"
            "密码仅用于本次登录，不会保存到本地。"
        )
        tip.setWordWrap(True)
        layout.addWidget(tip)

        form = QFormLayout()
        self.account_edit = QLineEdit(account)
        self.account_edit.setPlaceholderText("手机号或邮箱")
        form.addRow("小米账号", self.account_edit)
        self.password_edit = QLineEdit()
        self.password_edit.setEchoMode(QLineEdit.EchoMode.Password)
        self.password_edit.setPlaceholderText("密码")
        self.password_edit.returnPressed.connect(self._on_start)
        form.addRow("密码", self.password_edit)
        self.region_combo = QComboBox()
        for code, label in REGION_LABELS.items():
            self.region_combo.addItem(label, code)
        idx = self.region_combo.findData(region)
        if idx >= 0:
            self.region_combo.setCurrentIndex(idx)
        form.addRow("服务器地区", self.region_combo)
        layout.addLayout(form)

        self.status_label = QLabel("")
        self.status_label.setWordWrap(True)
        layout.addWidget(self.status_label)

        btns = QHBoxLayout()
        btns.addStretch(1)
        self.start_btn = QPushButton("登录并获取密钥")
        self.start_btn.setDefault(True)
        self.start_btn.clicked.connect(self._on_start)
        btns.addWidget(self.start_btn)
        self.close_btn = QPushButton("关闭")
        self.close_btn.clicked.connect(self.close)
        btns.addWidget(self.close_btn)
        layout.addLayout(btns)

    def _on_start(self):
        if self._running:
            return
        account = self.account_edit.text().strip()
        password = self.password_edit.text()
        if not account or not password:
            self.set_status("请填写小米账号和密码", ok=False)
            return
        self.set_status("正在登录...")
        self.start_requested.emit(account, password, self.region_combo.currentData())

    def set_running(self, running):
        self._running = running
        self.account_edit.setEnabled(not running)
        self.password_edit.setEnabled(not running)
        self.region_combo.setEnabled(not running)
        self.start_btn.setEnabled(not running)
        self.close_btn.setEnabled(not running)

    def set_status(self, text, ok=None):
        if ok is True:
            self.status_label.setStyleSheet("color: #1a7f37;")
        elif ok is False:
            self.status_label.setStyleSheet("color: #cf222e;")
        else:
            self.status_label.setStyleSheet("")
        self.status_label.setText(text)

    def reject(self):
        if self._running:
            return
        super().reject()

    def closeEvent(self, event):
        if self._running:
            event.ignore()
            return
        super().closeEvent(event)


class MainWindow(QMainWindow):
    login_progress = Signal(str)
    audio_level_signal = Signal(float)

    def __init__(self):
        super().__init__()
        self.setWindowTitle("小米手环6 震动控制")
        self.setMinimumWidth(580)
        self.resize(600, 850)

        self.client = None
        self.band = None
        self._lock = asyncio.Lock()
        self._vibrate_task = None
        self._busy = False
        self._vibrating = False
        self._battery = None
        self._closing = False
        self._login_running = False
        self._login_dialog = None
        self._audio_available = False
        self._audio_active = False
        self._audio_capture = None
        self._audio_task = None
        self._audio_queue = None
        self._audio_last_error_log = 0.0

        self.login_progress.connect(self._on_login_progress)
        self.audio_level_signal.connect(self._on_audio_level)

        self._build_ui()
        self._refresh_audio_devices()
        self._load_settings()
        self._update_status()
        self._update_controls()

    # ---------- 界面搭建 ----------

    def _build_ui(self):
        root = QWidget()
        layout = QVBoxLayout(root)

        top = QHBoxLayout()
        self.status_label = QLabel()
        top.addWidget(self.status_label, 1)
        self.connect_btn = QPushButton("连接")
        self.connect_btn.clicked.connect(self.on_connect)
        top.addWidget(self.connect_btn)
        self.battery_btn = QPushButton("刷新电量")
        self.battery_btn.clicked.connect(self.on_refresh_battery)
        top.addWidget(self.battery_btn)
        self.login_btn = QPushButton("登录 / 获取密钥")
        self.login_btn.setToolTip("登录小米账号，自动获取并更新手环 auth key")
        self.login_btn.clicked.connect(self.on_login)
        top.addWidget(self.login_btn)
        layout.addLayout(top)

        intensity_box = QGroupBox("震动强度")
        irow = QHBoxLayout(intensity_box)
        irow.addWidget(QLabel("强度"))
        self.intensity_combo = QComboBox()
        for code, (label, _duty) in mb.INTENSITY_LEVELS.items():
            self.intensity_combo.addItem(label, code)
        self.intensity_combo.setToolTip(
            "小米手环6 固件不支持直接调节马达振幅；中/弱通过快速通断（脉冲占空比）模拟，实际手感略有差异。"
        )
        irow.addWidget(self.intensity_combo)
        hint = QLabel("中/弱为脉冲占空比模拟（手环6 无原生振幅调节）")
        hint.setStyleSheet("color: gray;")
        irow.addWidget(hint, 1)
        layout.addWidget(intensity_box)

        preset_box = QGroupBox("预设模式")
        grid = QGridLayout(preset_box)
        self._preset_buttons = []
        for i, (name, label) in enumerate(PRESET_LABELS.items()):
            btn = QPushButton(label)
            btn.clicked.connect(lambda _=False, n=name: self.on_preset(n))
            grid.addWidget(btn, i // 3, i % 3)
            self._preset_buttons.append(btn)
        layout.addWidget(preset_box)

        layout.addWidget(self._build_editor())

        layout.addWidget(self._build_audio_box())

        bottom = QHBoxLayout()
        self.stop_btn = QPushButton("停止震动")
        self.stop_btn.clicked.connect(self.on_stop)
        bottom.addWidget(self.stop_btn)
        layout.addLayout(bottom)

        self.log_view = QPlainTextEdit()
        self.log_view.setReadOnly(True)
        self.log_view.setMaximumBlockCount(300)
        self.log_view.setFixedHeight(130)
        layout.addWidget(self.log_view)

        self.setCentralWidget(root)

    def _build_editor(self):
        box = QGroupBox("自定义震动")
        col = QVBoxLayout(box)

        row1 = QHBoxLayout()
        row1.addWidget(QLabel("方案"))
        self.pattern_combo = QComboBox()
        self.pattern_combo.setMinimumWidth(150)
        row1.addWidget(self.pattern_combo, 1)
        self.load_pattern_btn = QPushButton("载入")
        self.load_pattern_btn.clicked.connect(self.on_load_pattern)
        row1.addWidget(self.load_pattern_btn)
        self.save_pattern_btn = QPushButton("保存为…")
        self.save_pattern_btn.clicked.connect(self.on_save_pattern)
        row1.addWidget(self.save_pattern_btn)
        self.delete_pattern_btn = QPushButton("删除")
        self.delete_pattern_btn.clicked.connect(self.on_delete_pattern)
        row1.addWidget(self.delete_pattern_btn)
        col.addLayout(row1)

        self.steps_table = QTableWidget(0, 2)
        self.steps_table.setHorizontalHeaderLabels(["震动 (ms)", "停顿 (ms)"])
        self.steps_table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        self.steps_table.verticalHeader().setDefaultSectionSize(30)
        self.steps_table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.steps_table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.steps_table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.steps_table.setFixedHeight(150)
        col.addWidget(self.steps_table)

        row2 = QHBoxLayout()
        self.add_step_btn = QPushButton("添加步骤")
        self.add_step_btn.clicked.connect(self.on_add_step)
        row2.addWidget(self.add_step_btn)
        self.del_step_btn = QPushButton("删除步骤")
        self.del_step_btn.clicked.connect(self.on_del_step)
        row2.addWidget(self.del_step_btn)
        self.up_step_btn = QPushButton("上移")
        self.up_step_btn.clicked.connect(lambda: self.on_move_step(-1))
        row2.addWidget(self.up_step_btn)
        self.down_step_btn = QPushButton("下移")
        self.down_step_btn.clicked.connect(lambda: self.on_move_step(1))
        row2.addWidget(self.down_step_btn)
        row2.addStretch(1)
        row2.addWidget(QLabel("整体重复"))
        self.repeat_spin = QSpinBox()
        self.repeat_spin.setRange(1, 255)
        self.repeat_spin.setValue(1)
        self.repeat_spin.valueChanged.connect(self._update_total)
        row2.addWidget(self.repeat_spin)
        row2.addWidget(QLabel("次"))
        col.addLayout(row2)

        row3 = QHBoxLayout()
        self.total_label = QLabel()
        row3.addWidget(self.total_label, 1)
        self.custom_btn = QPushButton("试震")
        self.custom_btn.setToolTip("按当前编辑的节奏震动（应用所选强度）")
        self.custom_btn.clicked.connect(self.on_custom)
        row3.addWidget(self.custom_btn)
        col.addLayout(row3)

        return box

    def _build_audio_box(self):
        box = QGroupBox("音频律动（跟随电脑正在播放的声音）")
        col = QVBoxLayout(box)

        row1 = QHBoxLayout()
        row1.addWidget(QLabel("输出设备"))
        self.audio_device_combo = QComboBox()
        self.audio_device_combo.setSizeAdjustPolicy(
            QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon
        )
        row1.addWidget(self.audio_device_combo, 1)
        self.audio_mode_combo = QComboBox()
        self.audio_mode_combo.addItem("节拍模式", "beat")
        self.audio_mode_combo.addItem("音量律动", "level")
        self.audio_mode_combo.setToolTip(
            "节拍模式：检测鼓点/瞬态时触发短震；音量律动：随声音响度持续震动"
        )
        row1.addWidget(self.audio_mode_combo)
        col.addLayout(row1)

        row2 = QHBoxLayout()
        row2.addWidget(QLabel("灵敏度"))
        self.audio_sens_slider = QSlider(Qt.Orientation.Horizontal)
        self.audio_sens_slider.setRange(1, 10)
        self.audio_sens_slider.setValue(6)
        self.audio_sens_slider.setFixedWidth(100)
        self.audio_sens_slider.setToolTip("越高越容易触发震动")
        self.audio_sens_slider.valueChanged.connect(self.on_audio_sensitivity_changed)
        row2.addWidget(self.audio_sens_slider)
        row2.addWidget(QLabel("音量"))
        self.audio_level_bar = QProgressBar()
        self.audio_level_bar.setRange(0, 100)
        self.audio_level_bar.setValue(0)
        self.audio_level_bar.setTextVisible(False)
        self.audio_level_bar.setFixedWidth(90)
        self.audio_level_bar.setFixedHeight(10)
        row2.addWidget(self.audio_level_bar)
        row2.addStretch(1)
        self.audio_btn = QPushButton("开始律动")
        self.audio_btn.clicked.connect(self.on_toggle_audio)
        row2.addWidget(self.audio_btn)
        col.addLayout(row2)

        self.audio_status_label = QLabel("")
        self.audio_status_label.setStyleSheet("color: gray;")
        col.addWidget(self.audio_status_label)
        return box

    def _refresh_audio_devices(self):
        self.audio_device_combo.clear()
        if not audio_vibe.is_available():
            self._audio_available = False
            self.audio_device_combo.addItem("缺少依赖 pyaudiowpatch / numpy")
            self.log(f"音频律动不可用: {audio_vibe.import_error_text()}")
            return
        try:
            devices = audio_vibe.list_loopback_devices()
        except Exception as e:
            self._audio_available = False
            self.audio_device_combo.addItem("未找到可用输出设备")
            self.log(f"枚举输出设备失败: {type(e).__name__}: {e}")
            return
        if not devices:
            self._audio_available = False
            self.audio_device_combo.addItem("未找到可环回输出设备（请确认扬声器/耳机已连接）")
            return
        self._audio_available = True
        for dev in devices:
            self.audio_device_combo.addItem(audio_vibe.display_name(dev.name), dev.index)

    def _load_settings(self):
        cfg = mb.load_config()
        idx = self.intensity_combo.findData(cfg.get("intensity", "strong"))
        if idx >= 0:
            self.intensity_combo.setCurrentIndex(idx)
        self.intensity_combo.currentIndexChanged.connect(self.on_intensity_changed)

        self._append_row(300, 300)
        self.repeat_spin.setValue(3)
        self._refresh_pattern_combo()
        self._update_total()

    # ---------- 状态与日志 ----------

    def log(self, text):
        ts = datetime.now().strftime("%H:%M:%S")
        self.log_view.appendPlainText(f"[{ts}] {text}")

    def _update_status(self):
        if self.band is not None:
            battery = f" · 电量 {self._battery}%" if self._battery is not None else ""
            self.status_label.setText(f"状态：已连接{battery}")
            return
        try:
            has_key = mb.parse_key(mb.load_config().get("auth_key")) is not None
        except mb.BandError:
            has_key = False
        self.status_label.setText("状态：未连接" if has_key else "状态：未连接 · 未配置密钥")

    def _update_controls(self):
        connected = self.band is not None
        self.connect_btn.setEnabled(not connected and not self._busy)
        self.battery_btn.setEnabled(connected)
        self.stop_btn.setEnabled(connected)
        can_vibrate = connected and not self._busy and not self._vibrating and not self._audio_active
        self.custom_btn.setEnabled(can_vibrate)
        for btn in self._preset_buttons:
            btn.setEnabled(can_vibrate)

        audio_running = self._audio_active
        self.audio_btn.setText("停止律动" if audio_running else "开始律动")
        self.audio_btn.setEnabled(
            self._audio_available
            and connected
            and (audio_running or (not self._busy and not self._vibrating))
        )
        self.audio_device_combo.setEnabled(self._audio_available and not audio_running)
        self.audio_mode_combo.setEnabled(self._audio_available and not audio_running)
        self.audio_sens_slider.setEnabled(self._audio_available)
        self._update_audio_status(connected)

    def _update_audio_status(self, connected):
        if not self._audio_available:
            self.audio_status_label.setText("不可用：缺少 pyaudiowpatch / numpy 或未找到可环回输出设备")
        elif self._audio_active:
            mode_txt = "节拍模式" if self.audio_mode_combo.currentData() == "beat" else "音量律动"
            self.audio_status_label.setText(f"正在跟随系统声音（{mode_txt}）…")
        elif not connected:
            self.audio_status_label.setText("连接手环后可开启：播放电脑声音时手环随之震动")
        else:
            self.audio_status_label.setText("就绪：点击“开始律动”，播放声音即可")

    # ---------- 音频律动 ----------

    def on_audio_sensitivity_changed(self, value):
        cap = self._audio_capture
        if cap is not None:
            cap.set_sensitivity(value / 10.0)

    def on_toggle_audio(self):
        if self._audio_active:
            asyncio.create_task(self._stop_audio_vibe(send_stop=True))
        else:
            asyncio.create_task(self._start_audio_vibe())

    def _on_audio_level(self, level):
        self.audio_level_bar.setValue(int(max(0.0, min(1.0, float(level))) * 100))

    def _enqueue_audio_update(self, update):
        q = self._audio_queue
        if q is None:
            return
        try:
            q.put_nowait(update)
        except asyncio.QueueFull:
            try:
                q.get_nowait()
            except asyncio.QueueEmpty:
                pass
            try:
                q.put_nowait(update)
            except asyncio.QueueFull:
                pass

    async def _start_audio_vibe(self):
        if self.band is None:
            self.log("请先连接手环")
            return
        if self._audio_active or self._busy:
            return
        if not self._audio_available:
            self.log("音频律动不可用（缺少依赖或未找到环回设备）")
            return
        device_index = self.audio_device_combo.currentData()
        if device_index is None:
            self.log("请选择用于捕获声音的输出设备")
            return
        mode = self.audio_mode_combo.currentData() or "beat"
        sensitivity = self.audio_sens_slider.value() / 10.0
        loop = asyncio.get_running_loop()
        queue: asyncio.Queue = asyncio.Queue(maxsize=32)
        self._audio_queue = queue

        def on_update(update):
            try:
                self.audio_level_signal.emit(float(update.level))
            except Exception:
                pass
            try:
                loop.call_soon_threadsafe(self._enqueue_audio_update, update)
            except RuntimeError:
                pass

        capture = audio_vibe.SystemAudioCapture(
            device_index=int(device_index), sensitivity=sensitivity
        )
        try:
            await asyncio.to_thread(capture.start, on_update)
        except Exception as e:
            self._audio_queue = None
            self.log(f"启动系统音频捕获失败: {type(e).__name__}: {e}")
            return
        self._audio_capture = capture
        self._audio_active = True
        self._audio_last_error_log = 0.0
        async with self._lock:
            if self.band is not None:
                try:
                    await self.band.stop_vibration()
                except Exception:
                    pass
        mode_txt = "节拍模式" if mode == "beat" else "音量律动"
        self.log(f"开始音频律动（{mode_txt}，捕获: {self.audio_device_combo.currentText()}）")
        self._update_controls()
        self._audio_task = asyncio.create_task(self._audio_send_loop(mode))

    async def _stop_audio_vibe(self, send_stop=True, message=True):
        was_active = (
            self._audio_active
            or self._audio_capture is not None
            or self._audio_task is not None
        )
        self._audio_active = False
        task = self._audio_task
        self._audio_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
            except Exception:
                pass
        capture = self._audio_capture
        self._audio_capture = None
        if capture is not None:
            try:
                await asyncio.to_thread(capture.stop)
            except Exception:
                pass
        self._audio_queue = None
        try:
            self.audio_level_signal.emit(0.0)
        except Exception:
            pass
        if send_stop and self.band is not None:
            async with self._lock:
                if self.band is not None:
                    try:
                        await self.band.stop_vibration()
                    except Exception:
                        pass
        if message and was_active:
            self.log("已停止音频律动")
        self._update_controls()

    async def _audio_send_loop(self, mode):
        tick = 0.14
        last_pulse = 0.0
        last_was_loud = False
        level_threshold = 0.35
        try:
            while True:
                try:
                    upd = await asyncio.wait_for(self._audio_queue.get(), timeout=0.3)
                except asyncio.TimeoutError:
                    # 系统没有任何声音播放时，WASAPI 环回不会产生回调
                    try:
                        self.audio_level_signal.emit(0.0)
                    except Exception:
                        pass
                    if mode == "level" and last_was_loud:
                        await self._send_audio_pulse(None)
                        last_was_loud = False
                    continue

                onset = upd.onset
                level = upd.level
                while not self._audio_queue.empty():
                    nxt = self._audio_queue.get_nowait()
                    onset = onset or nxt.onset
                    level = nxt.level
                now = asyncio.get_running_loop().time()

                if mode == "beat":
                    if onset and (now - last_pulse) >= 0.16:
                        last_pulse = now
                        pulse = int(70 + 90 * max(0.2, min(1.0, level)))
                        await self._send_audio_pulse([(pulse, 0)])
                else:
                    wait = tick - (now - last_pulse)
                    if wait > 0:
                        await asyncio.sleep(wait)
                    last_pulse = asyncio.get_running_loop().time()
                    if level < level_threshold:
                        if last_was_loud:
                            await self._send_audio_pulse(None)
                            last_was_loud = False
                    else:
                        norm = (level - level_threshold) / (1.0 - level_threshold)
                        on_ms = int(50 + 90 * max(0.0, min(1.0, norm)))
                        await self._send_audio_pulse([(on_ms, 0)])
                        last_was_loud = True
        except asyncio.CancelledError:
            raise
        except Exception as e:
            self.log(f"音频律动异常: {type(e).__name__}: {e}")

    async def _send_audio_pulse(self, pairs):
        async with self._lock:
            if self.band is None:
                return
            try:
                if pairs is None:
                    await self.band.stop_vibration()
                else:
                    level = self.intensity_combo.currentData()
                    _, duty = mb.INTENSITY_LEVELS.get(level, mb.INTENSITY_LEVELS["strong"])
                    expanded = mb.expand_intensity(pairs, duty)
                    await self.band.send_pattern_pairs(expanded)
            except Exception as e:
                now = asyncio.get_running_loop().time()
                if now - self._audio_last_error_log > 2.0:
                    self._audio_last_error_log = now
                    self.log(f"音频震动失败: {type(e).__name__}: {e}")

    # ---------- 节奏编辑器 ----------

    def _make_spin(self, value, minimum):
        spin = QSpinBox()
        spin.setRange(minimum, 65535)
        spin.setValue(value)
        spin.setFrame(False)
        spin.valueChanged.connect(self._update_total)
        return spin

    def _append_row(self, on_ms=300, off_ms=300):
        r = self.steps_table.rowCount()
        self.steps_table.insertRow(r)
        self.steps_table.setCellWidget(r, 0, self._make_spin(int(on_ms), 1))
        self.steps_table.setCellWidget(r, 1, self._make_spin(int(off_ms), 0))

    def _read_steps(self):
        steps = []
        for r in range(self.steps_table.rowCount()):
            on_spin = self.steps_table.cellWidget(r, 0)
            off_spin = self.steps_table.cellWidget(r, 1)
            steps.append((on_spin.value(), off_spin.value()))
        return steps

    def _set_steps(self, steps, repeat=1):
        self.steps_table.setRowCount(0)
        for on_ms, off_ms in steps:
            self._append_row(on_ms, off_ms)
        self.repeat_spin.setValue(max(1, min(255, int(repeat))))
        self._update_total()

    def _update_total(self, *_):
        steps = self._read_steps()
        repeat = self.repeat_spin.value()
        total_ms = sum(on + off for on, off in steps) * repeat
        self.total_label.setText(f"总时长：{total_ms / 1000:.1f}s（{len(steps)} 步 × {repeat} 次）")

    def on_add_step(self):
        steps = self._read_steps()
        on_ms, off_ms = steps[-1] if steps else (300, 300)
        r = self.steps_table.rowCount()
        self._append_row(on_ms, off_ms)
        self.steps_table.selectRow(r)
        self._update_total()

    def on_del_step(self):
        count = self.steps_table.rowCount()
        if count <= 1:
            self.log("至少保留一步节奏")
            return
        r = self.steps_table.currentRow()
        if r < 0:
            r = count - 1
        self.steps_table.removeRow(r)
        self.steps_table.selectRow(min(r, count - 2))
        self._update_total()

    def on_move_step(self, delta):
        r = self.steps_table.currentRow()
        t = r + delta
        if r < 0 or t < 0 or t >= self.steps_table.rowCount():
            return
        a = (self.steps_table.cellWidget(r, 0).value(), self.steps_table.cellWidget(r, 1).value())
        b = (self.steps_table.cellWidget(t, 0).value(), self.steps_table.cellWidget(t, 1).value())
        self.steps_table.cellWidget(r, 0).setValue(b[0])
        self.steps_table.cellWidget(r, 1).setValue(b[1])
        self.steps_table.cellWidget(t, 0).setValue(a[0])
        self.steps_table.cellWidget(t, 1).setValue(a[1])
        self.steps_table.selectRow(t)

    def _refresh_pattern_combo(self, select=None):
        patterns = mb.load_config().get("custom_patterns") or {}
        self.pattern_combo.clear()
        for name in patterns:
            self.pattern_combo.addItem(name)
        if select:
            idx = self.pattern_combo.findText(select)
            if idx >= 0:
                self.pattern_combo.setCurrentIndex(idx)
        has_any = self.pattern_combo.count() > 0
        self.load_pattern_btn.setEnabled(has_any)
        self.delete_pattern_btn.setEnabled(has_any)

    def on_load_pattern(self):
        name = self.pattern_combo.currentText()
        if not name:
            return
        item = (mb.load_config().get("custom_patterns") or {}).get(name)
        if not item:
            self.log(f"未找到方案：{name}")
            return
        steps = [(int(s[0]), int(s[1])) for s in item.get("steps", []) if len(s) >= 2]
        if not steps:
            self.log(f"方案“{name}”没有可用步骤")
            return
        self._set_steps(steps, item.get("repeat", 1))
        self.log(f"已载入自定义方案：{name}")

    def on_save_pattern(self):
        steps = self._read_steps()
        if not steps:
            self.log("没有可保存的步骤")
            return
        name, ok = QInputDialog.getText(
            self,
            "保存自定义方案",
            "方案名称：",
            QLineEdit.EchoMode.Normal,
            self.pattern_combo.currentText(),
        )
        if not ok:
            return
        name = name.strip()
        if not name:
            self.log("方案名称不能为空")
            return
        cfg = mb.load_config()
        patterns = cfg.setdefault("custom_patterns", {})
        if name in patterns:
            ret = QMessageBox.question(self, "覆盖确认", f"方案“{name}”已存在，是否覆盖？")
            if ret != QMessageBox.StandardButton.Yes:
                return
        patterns[name] = {
            "steps": [[on, off] for on, off in steps],
            "repeat": self.repeat_spin.value(),
        }
        try:
            mb.save_config(cfg)
        except Exception as e:
            self.log(f"保存方案失败: {e}")
            return
        self._refresh_pattern_combo(select=name)
        self.log(f"已保存自定义方案：{name}")

    def on_delete_pattern(self):
        name = self.pattern_combo.currentText()
        if not name:
            return
        ret = QMessageBox.question(self, "删除确认", f"确定删除自定义方案“{name}”？")
        if ret != QMessageBox.StandardButton.Yes:
            return
        cfg = mb.load_config()
        patterns = cfg.get("custom_patterns") or {}
        if patterns.pop(name, None) is not None:
            cfg["custom_patterns"] = patterns
            try:
                mb.save_config(cfg)
            except Exception as e:
                self.log(f"删除方案失败: {e}")
                return
        self._refresh_pattern_combo()
        self.log(f"已删除自定义方案：{name}")

    def on_intensity_changed(self, _index):
        cfg = mb.load_config()
        cfg["intensity"] = self.intensity_combo.currentData()
        try:
            mb.save_config(cfg)
        except Exception as e:
            self.log(f"保存设置失败: {e}")

    # ---------- 登录 / 获取密钥 ----------

    def on_login(self):
        if self._login_dialog is not None:
            self._login_dialog.raise_()
            self._login_dialog.activateWindow()
            return
        cfg = mb.load_config()
        dlg = LoginDialog(self, cfg.get("account", ""), cfg.get("region", "cn"))
        dlg.start_requested.connect(self._start_login)
        dlg.finished.connect(self._on_login_dialog_finished)
        self._login_dialog = dlg
        dlg.show()

    def _on_login_dialog_finished(self, _result):
        self._login_dialog = None

    def _start_login(self, account, password, region):
        if self._login_running:
            return
        self._login_running = True
        if self._login_dialog is not None:
            self._login_dialog.set_running(True)
        self.log(f"开始登录小米账号：{account}")
        asyncio.create_task(self._run_login(account, password, region))

    async def _run_login(self, account, password, region):
        cfg = mb.load_config()
        want_mac = (cfg.get("address") or "").upper()
        try:
            key, name, mac = await asyncio.to_thread(
                fetch_key.login_and_fetch_key,
                account,
                password,
                region,
                want_mac,
                self.login_progress.emit,
            )
            fetch_key.save_auth_key(key, account=account, region=region)
            msg = f"登录成功：已保存 {name}（{mac}）的 auth key"
            if self.band is not None:
                msg += "（下次连接生效）"
            self.log(msg)
            self._finish_login(True, msg)
        except Exception as e:
            msg = f"登录失败: {e}"
            self.log(msg)
            self._finish_login(False, msg)

    def _finish_login(self, ok, msg):
        self._login_running = False
        if self._login_dialog is not None:
            self._login_dialog.set_running(False)
            self._login_dialog.set_status(msg, ok=ok)
        self._update_status()

    def _on_login_progress(self, text):
        self.log(text)
        if self._login_dialog is not None:
            self._login_dialog.set_status(text)

    # ---------- 连接管理 ----------

    def on_connect(self):
        if self._busy or self.band is not None:
            return
        asyncio.create_task(self._connect())

    async def _connect(self):
        cfg = mb.load_config()
        key = mb.parse_key(cfg.get("auth_key"))
        if key is None:
            self.log("config.json 缺少 auth_key，请点击右上角“登录 / 获取密钥”")
            return
        self._busy = True
        self._update_controls()
        self.log("正在连接手环...")
        client = None
        try:
            dev = await mb.find_device(cfg.get("address"))
            client = BleakClient(dev, timeout=25.0, disconnected_callback=self._on_disconnected)
            await client.connect()
            band = mb.Band(client, key)
            await band.start()
            self.client = client
            self.band = band
            self._battery = None
            self.log("已连接并认证")
            self._update_status()
            await self._read_battery()
        except Exception as e:
            self.log(f"连接失败: {type(e).__name__}: {e}")
            if client is not None:
                try:
                    await client.disconnect()
                except Exception:
                    pass
        finally:
            self._busy = False
            self._update_status()
            self._update_controls()

    def _on_disconnected(self, _client):
        if self._closing:
            return
        self.client = None
        self.band = None
        self._battery = None
        self.log("连接已断开")
        if self._audio_active or self._audio_capture is not None or self._audio_task is not None:
            try:
                asyncio.create_task(self._stop_audio_vibe(send_stop=False, message=False))
            except RuntimeError:
                pass
        self._update_status()
        self._update_controls()

    # ---------- 功能操作 ----------

    def on_refresh_battery(self):
        if self.band is None:
            self.log("未连接手环")
            return
        asyncio.create_task(self._read_battery())

    async def _read_battery(self):
        if self.band is None:
            return
        async with self._lock:
            try:
                self._battery = await self.band.read_battery()
                self.log(f"电量: {self._battery}%")
                self._update_status()
            except Exception as e:
                self.log(f"读电量失败: {type(e).__name__}: {e}")

    def on_preset(self, name):
        on_ms, off_ms, repeat = mb.PRESETS[name]
        self._start_pattern([(on_ms, off_ms)] * repeat, f"预设 {PRESET_LABELS[name]}")

    def on_custom(self):
        steps = self._read_steps()
        if not steps:
            self.log("请先添加至少一步节奏")
            return
        repeat = self.repeat_spin.value()
        self._start_pattern(steps * repeat, f"自定义 {len(steps)} 步 × {repeat} 次")

    def _start_pattern(self, pairs, desc):
        if self.band is None:
            self.log("未连接手环")
            return
        if self._audio_active:
            self.log("音频律动进行中，请先停止音频律动")
            return
        if self._vibrate_task is not None and not self._vibrate_task.done():
            self.log("上一次震动尚未结束")
            return
        self._vibrating = True
        self._update_controls()
        self._vibrate_task = asyncio.create_task(self._run_pattern(pairs, desc))
        self._vibrate_task.add_done_callback(self._on_vibrate_done)

    def _on_vibrate_done(self, _task):
        self._vibrating = False
        self._update_controls()

    async def _run_pattern(self, pairs, desc):
        level = self.intensity_combo.currentData()
        label, duty = mb.INTENSITY_LEVELS.get(level, mb.INTENSITY_LEVELS["strong"])
        total_ms = sum(on + off for on, off in pairs)
        try:
            expanded = mb.expand_intensity(pairs, duty)
            chunks = mb.split_pattern(expanded)
            if not chunks:
                self.log("震动节奏为空")
                return
            extra = "" if duty >= 1.0 else f"，强度 {label}"
            self.log(f"发送震动: {desc}（约 {total_ms / 1000:.1f}s{extra}）")
            for idx, (chunk, delay_ms) in enumerate(chunks):
                if delay_ms > 0:
                    await asyncio.sleep(delay_ms / 1000.0)
                async with self._lock:
                    if self.band is None:
                        return
                    await self.band.send_pattern_pairs(chunk)
                if idx < len(chunks) - 1:
                    chunk_ms = sum(on + off for on, off in chunk)
                    await asyncio.sleep(chunk_ms / 1000.0)
            self.log("震动指令已发送完毕")
        except asyncio.CancelledError:
            pass
        except Exception as e:
            self.log(f"震动失败: {type(e).__name__}: {e}")

    def on_stop(self):
        if self.band is None:
            self.log("未连接手环")
            return
        if self._audio_active or self._audio_capture is not None or self._audio_task is not None:
            asyncio.create_task(self._stop_audio_vibe(send_stop=True))
            return
        if self._vibrate_task is not None and not self._vibrate_task.done():
            self._vibrate_task.cancel()
        asyncio.create_task(self._run_stop())

    async def _run_stop(self):
        async with self._lock:
            if self.band is None:
                return
            try:
                await self.band.stop_vibration()
                self.log("已发送停止震动")
            except Exception as e:
                self.log(f"停止失败: {type(e).__name__}: {e}")

    # ---------- 关闭 ----------

    def closeEvent(self, event):
        if self._login_running:
            event.ignore()
            self.log("登录进行中，请先完成浏览器验证或关闭验证窗口")
            return
        if self.band is None or self._closing:
            cap = self._audio_capture
            if cap is not None:
                try:
                    cap.stop()
                except Exception:
                    pass
                self._audio_capture = None
                self._audio_active = False
            event.accept()
            return
        event.ignore()
        self._closing = True
        asyncio.create_task(self._shutdown())

    async def _shutdown(self):
        if self._audio_task is not None or self._audio_capture is not None:
            try:
                await self._stop_audio_vibe(send_stop=False, message=False)
            except Exception:
                pass
        if self._vibrate_task is not None and not self._vibrate_task.done():
            self._vibrate_task.cancel()
        try:
            if self.client is not None:
                await self.client.disconnect()
        except Exception:
            pass
        self.client = None
        self.band = None
        self.close()


def main():
    app = QApplication(sys.argv)
    loop = qasync.QEventLoop(app)
    asyncio.set_event_loop(loop)
    win = MainWindow()
    win.show()
    with loop:
        loop.run_forever()


if __name__ == "__main__":
    main()
