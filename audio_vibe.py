"""电脑系统音频捕获与律动分析（Windows WASAPI 环回）。

通过 PyAudioWPatch 的 WASAPI loopback 采集“当前正在播放的声音”（默认扬声器或其他输出设备），
再提取响度与低频节拍特征，供界面层驱动手环震动。

依赖：pyaudiowpatch、numpy
"""

from __future__ import annotations

import math
import threading
import time
from collections import deque
from dataclasses import dataclass

try:
    import numpy as np
    import pyaudiowpatch as pa
    _IMPORT_ERROR = None
except Exception as _exc:  # pragma: no cover - 仅在缺少依赖时触发
    np = None
    pa = None
    _IMPORT_ERROR = _exc

FRAMES_PER_BUFFER = 1024
DEFAULT_SENSITIVITY = 0.6

# 响度归一化范围（dBFS）
RMS_FLOOR_DB = -55.0
RMS_CEIL_DB = -12.0
# 低频（震动/节拍感主要来自鼓点与贝斯）
BASS_LOW_HZ = 35.0
BASS_HIGH_HZ = 250.0


class AudioError(Exception):
    pass


@dataclass(frozen=True)
class LoopbackDevice:
    index: int
    name: str
    channels: int
    samplerate: int


@dataclass
class AudioUpdate:
    level: float = 0.0       # 综合响度 0..1
    onset: bool = False      # 本帧是否检测到节拍/瞬态
    rms_db: float = -100.0
    bass_db: float = -100.0


def is_available() -> bool:
    return np is not None and pa is not None


def import_error_text() -> str:
    return f"{type(_IMPORT_ERROR).__name__}: {_IMPORT_ERROR}" if _IMPORT_ERROR else ""


def list_loopback_devices() -> list[LoopbackDevice]:
    """列出可用的 WASAPI 环回设备，默认输出设备的环回排在最前。"""
    if not is_available():
        raise AudioError(f"缺少依赖 pyaudiowpatch / numpy（{import_error_text()}）")
    p = pa.PyAudio()
    try:
        default_index = None
        try:
            default_index = int(p.get_default_wasapi_loopback().get("index"))
        except Exception:
            pass
        devices: list[LoopbackDevice] = []
        for i in range(p.get_device_count()):
            try:
                info = p.get_device_info_by_index(i)
            except Exception:
                continue
            if not info.get("isLoopbackDevice"):
                continue
            channels = int(info.get("maxInputChannels", 0))
            if channels <= 0:
                continue
            devices.append(
                LoopbackDevice(
                    index=int(info["index"]),
                    name=str(info.get("name", "未知输出设备")),
                    channels=channels,
                    samplerate=int(info.get("defaultSampleRate", 48000)) or 48000,
                )
            )
        devices.sort(key=lambda d: (d.index != default_index, d.index))
        return devices
    finally:
        try:
            p.terminate()
        except Exception:
            pass


def display_name(name: str) -> str:
    """把 PyAudio 的 'xxx [Loopback]' 转成更简洁的中文显示名称。"""
    base = name.replace(" [Loopback]", "").strip()
    return f"{base}（系统声音）"


class OnsetDetector:
    """基于低频+整体能量突增的简易节拍/瞬态检测。"""

    def __init__(self, sensitivity: float = DEFAULT_SENSITIVITY):
        self._sensitivity = _clamp(sensitivity, 0.0, 1.0)
        self._history: deque[float] = deque(maxlen=24)  # 约 0.5 秒基线
        self._last_onset = -1e9

    def set_sensitivity(self, sensitivity: float) -> None:
        self._sensitivity = _clamp(sensitivity, 0.0, 1.0)

    def process(self, energy: float, now: float) -> bool:
        s = self._sensitivity
        # 灵敏度越高，触发倍率与绝对门限越低
        factor = 1.9 - 0.65 * s
        abs_floor = 0.0025 + (1.0 - s) * 0.008
        cooldown = 0.16 + (1.0 - s) * 0.08
        baseline = sum(self._history) / len(self._history) if self._history else 0.0
        energy = float(energy)
        if (
            now - self._last_onset >= cooldown
            and energy >= abs_floor
            and (baseline <= 1e-6 or energy >= baseline * factor)
        ):
            self._last_onset = now
            # 触发后立刻把基线提升到当前能量，避免同一段声音/鼓点被重复触发
            self._history.clear()
            self._history.append(energy)
            return True
        self._history.append(energy)
        return False


class SystemAudioCapture:
    """后台线程捕获系统正在播放的音频，并逐帧回调 AudioUpdate。"""

    def __init__(
        self,
        device_index: int | None = None,
        frames_per_buffer: int = FRAMES_PER_BUFFER,
        sensitivity: float = DEFAULT_SENSITIVITY,
    ):
        self.device_index = device_index
        self.frames_per_buffer = int(frames_per_buffer)
        self._sensitivity = _clamp(sensitivity, 0.0, 1.0)
        self._stop = threading.Event()
        self._ready = threading.Event()
        self._thread: threading.Thread | None = None
        self._error: str | None = None
        self._on_update = None
        self._stream = None
        self._py_audio = None
        self._channels = 2
        self._samplerate = 48000
        self._window = None
        self._bass_mask = None
        self._level = 0.0
        self._detector = OnsetDetector(self._sensitivity)

    # ---------- 生命周期 ----------

    def start(self, on_update, timeout: float = 3.0) -> None:
        if not is_available():
            raise AudioError(f"缺少依赖 pyaudiowpatch / numpy（{import_error_text()}）")
        if self._thread is not None and self._thread.is_alive():
            raise AudioError("音频捕获已在运行")
        self._on_update = on_update
        self._stop.clear()
        self._ready.clear()
        self._error = None
        self._thread = threading.Thread(
            target=self._run, name="MiBandAudioCapture", daemon=True
        )
        self._thread.start()
        if not self._ready.wait(timeout):
            self.stop()
            raise AudioError("启动系统音频捕获超时")
        if self._error:
            self.stop()
            raise AudioError(self._error)

    def stop(self) -> None:
        self._stop.set()
        thread = self._thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=1.5)
        self._thread = None

    @property
    def running(self) -> bool:
        t = self._thread
        return t is not None and t.is_alive()

    def set_sensitivity(self, sensitivity: float) -> None:
        self._sensitivity = _clamp(sensitivity, 0.0, 1.0)
        self._detector.set_sensitivity(self._sensitivity)

    # ---------- 后台线程 ----------

    def _run(self) -> None:
        p = None
        stream = None
        try:
            p = pa.PyAudio()
            self._py_audio = p
            if self.device_index is None:
                info = p.get_default_wasapi_loopback()
            else:
                info = p.get_device_info_by_index(int(self.device_index))
            if not info or not info.get("isLoopbackDevice"):
                raise AudioError("所选设备不是 WASAPI 环回设备")
            channels = int(info.get("maxInputChannels", 0))
            if channels <= 0:
                raise AudioError("所选环回设备没有输入声道")
            rate = int(float(info.get("defaultSampleRate", 48000))) or 48000
            self._channels = channels
            self._samplerate = rate
            n = self.frames_per_buffer
            self._window = np.hanning(n).astype(np.float32)
            freqs = np.fft.rfftfreq(n, 1.0 / rate)
            self._bass_mask = (freqs >= BASS_LOW_HZ) & (freqs <= BASS_HIGH_HZ)
            self._detector = OnsetDetector(self._sensitivity)
            self._level = 0.0

            def callback(in_data, frame_count, time_info, status):
                if in_data and not self._stop.is_set():
                    try:
                        self._handle_block(in_data, frame_count)
                    except Exception:
                        pass
                return (None, pa.paContinue)

            # WASAPI 环回在共享模式下需按设备原生声道数与采样率打开
            stream = p.open(
                format=pa.paFloat32,
                channels=channels,
                rate=rate,
                input=True,
                input_device_index=int(info["index"]),
                frames_per_buffer=n,
                stream_callback=callback,
            )
            self._stream = stream
            stream.start_stream()
            self._ready.set()
            self._stop.wait()
        except Exception as e:
            self._error = f"{type(e).__name__}: {e}"
            self._ready.set()
        finally:
            if stream is not None:
                try:
                    stream.stop_stream()
                except Exception:
                    pass
                try:
                    stream.close()
                except Exception:
                    pass
            self._stream = None
            if p is not None:
                try:
                    p.terminate()
                except Exception:
                    pass
            self._py_audio = None

    def _handle_block(self, in_data, frame_count: int) -> None:
        channels = self._channels
        arr = np.frombuffer(in_data, dtype=np.float32)
        if arr.size == 0:
            return
        if arr.size % channels != 0:
            return
        arr = arr.reshape(-1, channels)
        # 8 声道环回设备通常只有前置 2 声道有信号，选出活跃声道求平均，避免响度被静音声道稀释
        ch_rms = np.sqrt(np.mean(arr * arr, axis=0))
        peak = float(ch_rms.max()) if ch_rms.size else 0.0
        if peak > 1e-7:
            active = ch_rms >= peak * 0.1
            mono = arr[:, active].mean(axis=1)
        else:
            mono = arr.mean(axis=1)
        mono = mono - mono.mean()
        n = mono.size

        rms = float(np.sqrt(np.mean(mono * mono)))
        rms_db = 20.0 * math.log10(rms + 1e-9)

        window = self._window
        if window is None or window.size != n:
            window = np.hanning(n).astype(np.float32)
        spec = np.abs(np.fft.rfft(mono * window))
        mask = self._bass_mask
        if mask is not None and mask.size == spec.size and np.any(mask):
            # 汉宁窗能量归一化（均值 0.375），近似还原信号振幅 RMS
            bass_rms = float(np.sqrt(2.0 * np.sum(spec[mask] ** 2)) / (n * math.sqrt(0.375)))
        else:
            bass_rms = 0.0
        bass_db = 20.0 * math.log10(bass_rms + 1e-9)

        level_overall = _clamp((rms_db - RMS_FLOOR_DB) / (RMS_CEIL_DB - RMS_FLOOR_DB))
        level_bass = _clamp((bass_db - RMS_FLOOR_DB) / (RMS_CEIL_DB - RMS_FLOOR_DB))
        raw_level = _clamp(0.5 * level_overall + 0.5 * max(level_overall, level_bass))

        # 快速起振、缓慢回落，避免响度抖动
        if raw_level > self._level:
            self._level += 0.6 * (raw_level - self._level)
        else:
            self._level += 0.12 * (raw_level - self._level)
        level = _clamp(self._level)

        now = time.monotonic()
        energy = bass_rms + 0.5 * rms
        onset = self._detector.process(energy, now)
        update = AudioUpdate(level=level, onset=onset, rms_db=rms_db, bass_db=bass_db)
        cb = self._on_update
        if cb is not None:
            try:
                cb(update)
            except Exception:
                pass


def _clamp(value: float, low: float = 0.0, high: float = 1.0) -> float:
    return max(low, min(high, value))
