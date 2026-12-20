"""Mi Smart Band 6 震动控制 CLI（Windows + bleak）。

用法示例：
    python miband6.py battery
    python miband6.py vibrate --preset heartbeat
    python miband6.py vibrate --on 300 --off 300 --repeat 3
    python miband6.py stop

协议依据 Gadgetbridge（Mi Band 6 固件 V1.0.6.20 需启用新认证协议 force_new_protocol）：
  1. 2021 分块协议 + ECDH B-163 认证（写特征 0x16 / 通知特征 0x17）
  2. 认证后同步时间、读取设备信息
  3. 震动：经 2021 COMPAT 端点(0x0090，加密) 发送振动模式指令（0x20 <type> <flag> <on/off...>，test 位=1 触发震动）
"""

import argparse
import asyncio
import json
import os
import struct
import sys
import zlib
from datetime import datetime
from pathlib import Path

from bleak import BleakClient, BleakScanner
from bleak.backends.device import BLEDevice
from Crypto.Cipher import AES

import ecdh_b163

CONFIG_PATH = Path(__file__).with_name("config.json")

DEVICE_NAME = "Mi Smart Band 6"
CHAR_ALERT = "00002a06-0000-1000-8000-00805f9b34fb"
CHAR_BATTERY = "00002a19-0000-1000-8000-00805f9b34fb"
CHAR_CURRENT_TIME = "00002a2b-0000-1000-8000-00805f9b34fb"
CHAR_BATTERY_INFO = "00000006-0000-3512-2118-0009af100700"
CHAR_CHUNKED_WRITE = "00000016-0000-3512-2118-0009af100700"
CHAR_CHUNKED_READ = "00000017-0000-3512-2118-0009af100700"
CHAR_DEVICE_EVENT = "00000010-0000-3512-2118-0009af100700"

# 与 Gadgetbridge 对齐：认证前 / 认证后开启通知的特征
NOTIFY_PRE_AUTH = (CHAR_DEVICE_EVENT,)
NOTIFY_POST_AUTH = (
    "00000003-0000-3512-2118-0009af100700",
    "00000006-0000-3512-2118-0009af100700",
    "0000000f-0000-3512-2118-0009af100700",
    "00000020-0000-3512-2118-0009af100700",
)

DEVICE_INFO_CHARS = (
    "00002a25-0000-1000-8000-00805f9b34fb",  # Serial Number
    "00002a27-0000-1000-8000-00805f9b34fb",  # Hardware Revision
    "00002a28-0000-1000-8000-00805f9b34fb",  # Software Revision
    "00002a50-0000-1000-8000-00805f9b34fb",  # PnP ID
)

ENDPOINT_AUTH = 0x0082
ENDPOINT_COMPAT = 0x0090
RESPONSE = 0x10
SUCCESS = 0x01

# 振动模式通知类型（HuamiVibrationPatternNotificationType）
NOTIFY_TYPE_FIND_BAND = 0x09

# 预设节奏：(震动毫秒, 停顿毫秒, 重复次数)
PRESETS = {
    "short": (200, 200, 1),
    "medium": (300, 600, 1),
    "long": (1000, 500, 1),
    "staccato": (100, 100, 5),
    "heartbeat": (80, 120, 8),
    "alarm": (500, 500, 5),
}

# 震动强度档位：(显示名称, 占空比)。
# 手环6 固件不支持直接调节马达振幅，中/弱通过把单次通电拆成快速通断脉冲（占空比）近似。
INTENSITY_LEVELS = {
    "strong": ("强（100%）", 1.0),
    "medium": ("中（约 65%）", 0.65),
    "weak": ("弱（约 35%）", 0.35),
}
INTENSITY_PERIOD_MS = 50
MAX_PATTERN_PAIRS = 63
MAX_PATTERN_MS = 10000


class BandError(Exception):
    pass


def load_config():
    if CONFIG_PATH.exists():
        return json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    return {}


def save_config(cfg):
    CONFIG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def parse_key(text):
    if not text:
        return None
    t = text.strip()
    if t.lower().startswith("0x"):
        t = t[2:]
    try:
        key = bytes.fromhex(t)
    except ValueError:
        raise BandError("auth key 必须是十六进制字符串（32 位）")
    if len(key) != 16:
        raise BandError(f"auth key 应为 16 字节（32 位十六进制），实际 {len(key)} 字节")
    return key


async def find_device(address):
    if address:
        # 直接构造 BLEDevice 可跳过扫描：手环与 Windows 保持连接时不会广播
        return BLEDevice(address, DEVICE_NAME, None)
    found = await BleakScanner.discover(timeout=8.0, return_adv=True)
    for _, (dev, _adv) in sorted(found.items()):
        if DEVICE_NAME.lower() in (dev.name or "").lower():
            return dev
    raise BandError("未找到 Mi Smart Band 6：确认手环未被手机占用且靠近电脑，或在 config.json 填写 address")


def aes_encrypt(data: bytes, key: bytes) -> bytes:
    return AES.new(key, AES.MODE_ECB).encrypt(data)


def aes_decrypt(data: bytes, key: bytes) -> bytes:
    return AES.new(key, AES.MODE_ECB).decrypt(data)


class Chunked2021Encoder:
    """Huami 2021 分块协议编码器（移植自 Gadgetbridge Huami2021ChunkedEncoder）。"""

    def __init__(self, mtu):
        self.max_chunk = max(20, mtu - 3)
        self.write_handle = 0
        self.seq = 0
        self.session_key = None

    def set_encryption(self, seq, session_key):
        self.seq = seq
        self.session_key = session_key

    def encode(self, type_, data, extended_flags=True, encrypt=False):
        if encrypt and self.session_key is None:
            raise BandError("缺少会话密钥，无法加密")
        self.write_handle = (self.write_handle + 1) & 0xFF
        length = len(data)
        header_size = 11 if extended_flags else 10

        if extended_flags and encrypt:
            message_key = bytes(b ^ self.write_handle for b in self.session_key[:16])
            enc_len = length + 8
            if enc_len % 16:
                enc_len += 16 - enc_len % 16
            buf = bytearray(enc_len)
            buf[:length] = data
            struct.pack_into("<I", buf, length, self.seq)
            self.seq = (self.seq + 1) & 0xFFFFFFFF
            crc = zlib.crc32(bytes(buf[: length + 4])) & 0xFFFFFFFF
            struct.pack_into("<I", buf, length + 4, crc)
            data_to_send = aes_encrypt(bytes(buf), message_key)
        else:
            data_to_send = bytes(data)

        chunks = []
        remaining = len(data_to_send)
        count = 0
        while remaining > 0:
            max_chunk_len = self.max_chunk - header_size
            copy_bytes = min(remaining, max_chunk_len)
            chunk = bytearray(copy_bytes + header_size)
            flags = 0
            if encrypt:
                flags |= 0x08
            if count == 0:
                flags |= 0x01
                i = 5 if extended_flags else 4
                struct.pack_into("<I", chunk, i, length)
                struct.pack_into("<H", chunk, i + 4, type_)
            if remaining <= max_chunk_len:
                flags |= 0x02 | 0x04
            chunk[0] = 0x03
            chunk[1] = flags
            if extended_flags:
                chunk[2] = 0
                chunk[3] = self.write_handle
                chunk[4] = count
            else:
                chunk[2] = self.write_handle
                chunk[3] = count
            start = len(data_to_send) - remaining
            chunk[header_size : header_size + copy_bytes] = data_to_send[start : start + copy_bytes]
            chunks.append(bytes(chunk))
            remaining -= copy_bytes
            header_size = 5 if extended_flags else 4
            count += 1
        return chunks


class Chunked2021Decoder:
    """Huami 2021 分块协议解码器（移植自 Gadgetbridge Huami2021ChunkedDecoder）。"""

    def __init__(self):
        self.current_handle = None
        self.current_type = 0
        self.current_length = 0
        self.buf = bytearray()
        self.last_handle = 0
        self.last_count = 0
        self.session_key = None

    def set_session_key(self, session_key):
        self.session_key = session_key

    def decode(self, data):
        """返回 (needs_ack, [(type, payload), ...])。"""
        i = 0
        if data[i] != 0x03:
            return False, []
        i += 1
        flags = data[i]
        i += 1
        i += 1  # 跳过扩展头保留字节（本固件响应带扩展头）
        encrypted = bool(flags & 0x08)
        first = bool(flags & 0x01)
        last = bool(flags & 0x02)
        needs_ack = bool(flags & 0x04)
        handle = data[i]
        i += 1
        if self.current_handle is not None and self.current_handle != handle:
            return False, []
        self.last_handle = handle
        self.last_count = data[i]
        i += 1
        if first:
            full_length = struct.unpack_from("<I", data, i)[0]
            i += 4
            self.current_length = full_length
            if encrypted:
                enc_len = full_length + 8
                if enc_len % 16:
                    enc_len += 16 - enc_len % 16
                full_length = enc_len
            self.buf = bytearray()
            self.current_type = struct.unpack_from("<H", data, i)[0]
            i += 2
            self.current_handle = handle
        self.buf.extend(data[i:])
        payloads = []
        if last:
            buf = bytes(self.buf)
            if encrypted:
                if self.session_key is None:
                    self.reset()
                    return needs_ack, []
                message_key = bytes(b ^ handle for b in self.session_key[:16])
                buf = aes_decrypt(buf, message_key)[: self.current_length]
            payloads.append((self.current_type, buf))
            self.reset()
        return needs_ack, payloads

    def reset(self):
        self.current_handle = None
        self.current_type = 0
        self.buf = bytearray()


def expand_intensity(pairs, duty, period_ms=INTENSITY_PERIOD_MS):
    """按占空比把 (on_ms, off_ms) 节奏展开为快速通断脉冲，近似降低震动强度。

    duty >= 1 时原样返回；单次震动短于 period_ms 时无法拆分，保持原样。
    """
    if duty >= 1.0:
        return [(int(on), int(off)) for on, off in pairs]
    result = []
    for on_ms, off_ms in pairs:
        on_ms = int(on_ms)
        off_ms = int(off_ms)
        if on_ms < period_ms:
            result.append((on_ms, off_ms))
            continue
        count = max(1, round(on_ms / period_ms))
        cycle = on_ms / count
        pulse_on = max(1, round(cycle * duty))
        pulse_gap = max(0, round(cycle) - pulse_on)
        for i in range(count - 1):
            result.append((pulse_on, pulse_gap))
        # 最后一脉冲的停顿补齐剩余通电窗口，再叠加原本的 off_ms，保证总时长不变
        used = (count - 1) * (pulse_on + pulse_gap) + pulse_on
        result.append((pulse_on, max(0, on_ms - used) + off_ms))
    return result


def split_pattern(pairs, max_pairs=MAX_PATTERN_PAIRS, max_ms=MAX_PATTERN_MS):
    """把节奏切分为可依次下发的分段，返回 [(分段节奏, 发送前等待毫秒), ...]。

    每条振动模式指令最多 63 对、总时长不超过 10 秒；超出的部分在下一段接续发送。
    """
    chunks = []
    cur = []
    cur_ms = 0
    delay_before = 0

    def flush():
        nonlocal cur, cur_ms, delay_before
        if cur:
            chunks.append((cur, delay_before))
            cur = []
            cur_ms = 0
            delay_before = 0

    for on_ms, off_ms in pairs:
        on_ms = int(on_ms)
        off_ms = int(off_ms)
        if on_ms <= 0:
            delay_before += max(0, off_ms)
            continue
        while on_ms > 0 or off_ms > 0:
            if on_ms <= 0:
                delay_before += off_ms
                off_ms = 0
                continue
            room = max_ms - cur_ms
            if len(cur) >= max_pairs or room <= 0:
                flush()
                room = max_ms
            take_on = min(on_ms, room)
            take_off = min(off_ms, room - take_on)
            cur.append((take_on, take_off))
            cur_ms += take_on + take_off
            on_ms -= take_on
            off_ms -= take_off
            if on_ms > 0 or off_ms > 0:
                flush()
    flush()
    return chunks


def time_bytes(now=None):
    """Current Time 特征(2a2b)的时间字节格式：年(LE) 月 日 时 分 秒 星期 0 0 时区(刻)"""
    now = now or datetime.now().astimezone()
    year = now.year
    tz = int(now.utcoffset().total_seconds() // (15 * 60))
    return bytes(
        [
            year & 0xFF,
            year >> 8,
            now.month,
            now.day,
            now.hour,
            now.minute,
            now.second,
            now.isoweekday(),
            0,
            0,
            tz & 0xFF,
        ]
    )


class Band:
    """一条已连接并完成认证的手环会话。"""

    def __init__(self, client, key):
        self.client = client
        self.key = key
        self.encoder = Chunked2021Encoder(client.mtu_size)
        self.decoder = Chunked2021Decoder()
        self.payloads = asyncio.Queue()
        self._loop = asyncio.get_running_loop()

    # ---------- 底层收发 ----------

    def _on_notify(self, _char, data):
        data = bytes(data)
        if len(data) < 2 or data[0] != 0x03:
            return
        needs_ack, items = self.decoder.decode(data)
        if needs_ack:
            ack = bytes([0x04, 0x00, self.decoder.last_handle, 0x01, self.decoder.last_count])
            self._loop.create_task(self.client.write_gatt_char(CHAR_CHUNKED_READ, ack, response=False))
        for item in items:
            self.payloads.put_nowait(item)

    async def _wait_payload(self, endpoint, desc, timeout=8.0):
        deadline = self._loop.time() + timeout
        while True:
            remaining = deadline - self._loop.time()
            if remaining <= 0:
                raise BandError(f"等待手环响应超时（{desc}）")
            typ, payload = await asyncio.wait_for(self.payloads.get(), remaining)
            if typ == endpoint:
                return payload

    async def write_chunked(self, endpoint, data, encrypt=True):
        for chunk in self.encoder.encode(endpoint, data, extended_flags=True, encrypt=encrypt):
            await self.client.write_gatt_char(CHAR_CHUNKED_WRITE, chunk, response=False)

    async def _enable_notify(self, uuids):
        for uuid in uuids:
            try:
                await self.client.start_notify(uuid, lambda _c, _d: None)
            except Exception:
                pass

    # ---------- 认证与初始化 ----------

    async def start(self):
        await self.client.start_notify(CHAR_CHUNKED_READ, self._on_notify)
        await self._enable_notify(NOTIFY_PRE_AUTH)
        await self._authenticate()
        await self._post_auth_init()

    async def _authenticate(self):
        """Mi Band 6 新认证协议（2021 分块 + ECDH B-163）。"""
        while True:
            private_ec = os.urandom(24)
            public_ec = ecdh_b163.generate_public(private_ec)
            if public_ec:
                break

        # 步骤 1：发送公钥
        await self.write_chunked(ENDPOINT_AUTH, bytes([0x04, 0x02, 0x00, 0x02]) + public_ec, encrypt=False)
        payload = await self._wait_payload(ENDPOINT_AUTH, "远端随机数与公钥")
        if len(payload) < 67 or payload[0] != RESPONSE or payload[1] != 0x04 or payload[2] != SUCCESS:
            raise BandError(f"认证失败（公钥交换响应异常: {payload.hex()}）")

        remote_random = payload[3:19]
        remote_public = payload[19:67]
        shared = ecdh_b163.generate_shared(private_ec, remote_public)
        if shared is None:
            raise BandError("ECDH 协商失败（手环公钥无效）")
        enc_seq = shared[0] | (shared[1] << 8) | (shared[2] << 16) | (shared[3] << 24)
        session_key = bytes(shared[i + 8] ^ self.key[i] for i in range(16))
        self.encoder.set_encryption(enc_seq, session_key)
        self.decoder.set_session_key(session_key)

        # 步骤 2：发送双重加密的随机数（auth key 与会话密钥各加密一次）
        await self.write_chunked(
            ENDPOINT_AUTH,
            bytes([0x05]) + aes_encrypt(remote_random, self.key) + aes_encrypt(remote_random, session_key),
            encrypt=False,
        )
        payload = await self._wait_payload(ENDPOINT_AUTH, "认证结果")
        if not (payload[0] == RESPONSE and payload[1] == 0x05 and payload[2] == SUCCESS):
            raise BandError(f"认证失败（auth key 不正确？响应 {payload.hex()}）")

    async def _post_auth_init(self):
        """认证后初始化：开启通知、同步时间、读设备信息与电量信息（对齐 Gadgetbridge InitOperation2021）。"""
        await self._enable_notify(NOTIFY_POST_AUTH)
        await self.client.write_gatt_char(CHAR_CURRENT_TIME, time_bytes(), response=True)
        for uuid in DEVICE_INFO_CHARS:
            try:
                await self.client.read_gatt_char(uuid)
            except Exception:
                pass
        try:
            await self.client.read_gatt_char(CHAR_BATTERY_INFO)
        except Exception:
            pass

    # ---------- 业务功能 ----------

    async def send_pattern_pairs(self, pairs, notif_type=NOTIFY_TYPE_FIND_BAND):
        """发送单条振动模式指令（test 位=1：只震动不保存为配置）。

        pairs 为 [(震动毫秒, 停顿毫秒), ...]，最多 63 对、总时长不超过 10 秒。
        """
        if not pairs:
            raise BandError("震动节奏为空")
        if len(pairs) > MAX_PATTERN_PAIRS:
            raise BandError(f"单条振动模式最多 {MAX_PATTERN_PAIRS} 对节奏，请先分段")
        on_off = []
        for on_ms, off_ms in pairs:
            on_ms = int(on_ms)
            off_ms = int(off_ms)
            if not (1 <= on_ms <= 65535 and 0 <= off_ms <= 65535):
                raise BandError(f"节奏参数超出范围: 震动 {on_ms}ms / 停顿 {off_ms}ms")
            on_off.extend((on_ms, off_ms))
        flag = (len(pairs) & 0xFF) | 0x40 | 0x80
        data = bytes([0x20, notif_type, flag]) + b"".join(struct.pack("<H", t) for t in on_off)
        # 旧分块命令包装 [0x00, 0x00, 0xC0|type=2, 0x00] 后经 2021 COMPAT 端点加密发送
        command = bytes([0x00, 0x00, 0xC0 | 0x02, 0x00]) + data
        await self.write_chunked(ENDPOINT_COMPAT, command, encrypt=True)

    async def send_pattern(self, on_ms, off_ms, pairs, notif_type=NOTIFY_TYPE_FIND_BAND):
        """发送等间隔振动模式指令，pairs 为震动-停顿对数。"""
        await self.send_pattern_pairs([(on_ms, off_ms)] * pairs, notif_type)

    async def vibrate(self, on_ms, off_ms, repeat, notif_type=NOTIFY_TYPE_FIND_BAND):
        """按 on/off/repeat 发送振动模式指令。

        单条指令最长 10 秒（与官方 App 一致），超出则分段依次发送。
        """
        pair = on_ms + off_ms
        remaining = repeat
        while remaining > 0:
            max_pairs = min(63, max(1, 10000 // pair))
            n = min(remaining, max_pairs)
            await self.send_pattern(on_ms, off_ms, n, notif_type)
            remaining -= n
            if remaining > 0:
                await asyncio.sleep(n * pair / 1000.0)

    async def stop_vibration(self):
        # 先下发极短的测试模式指令抢占当前震动（单次连续长脉冲下写 2a06 无效），再写 2a06 归零兼容旧行为
        await self.send_pattern_pairs([(1, 0)])
        try:
            await self.client.write_gatt_char(CHAR_ALERT, bytes([0]), response=False)
        except Exception:
            pass

    async def read_battery(self):
        raw = await self.client.read_gatt_char(CHAR_BATTERY)
        return raw[0]


async def with_band(args, action):
    cfg = load_config()
    key = parse_key(args.key or cfg.get("auth_key"))
    if key is None:
        raise BandError(
            "未配置 auth key：运行 fetch_key.py 获取后会自动写入 config.json，"
            "也可手动填写 auth_key 或用 --key 传入"
        )
    address = args.address or cfg.get("address")
    dev = await find_device(address)
    async with BleakClient(dev, timeout=25.0) as client:
        band = Band(client, key)
        await band.start()
        return await action(band)


async def cmd_battery(args):
    async def action(band):
        print(f"电量: {await band.read_battery()}%")

    await with_band(args, action)


async def cmd_vibrate(args):
    if args.preset:
        if args.preset not in PRESETS:
            raise BandError(f"未知预设 {args.preset}，可选: {', '.join(PRESETS)}")
        on_ms, off_ms, repeat = PRESETS[args.preset]
    else:
        if args.on is None:
            raise BandError("请指定 --on/--off/--repeat，或使用 --preset")
        on_ms = args.on
        off_ms = args.off if args.off is not None else 200
        repeat = args.repeat
    if not (1 <= on_ms <= 65535 and 0 <= off_ms <= 65535 and 1 <= repeat <= 255):
        raise BandError("参数范围：on 1-65535，off 0-65535，repeat 1-255")

    async def action(band):
        total = (on_ms + off_ms) * repeat / 1000.0
        print(f"已下发震动：震 {on_ms}ms / 停 {off_ms}ms × {repeat}（约 {total:.1f}s）")
        await band.vibrate(on_ms, off_ms, repeat)
        await asyncio.sleep(total + 0.3)

    await with_band(args, action)


async def cmd_stop(args):
    async def action(band):
        await band.stop_vibration()
        print("已发送停止震动")

    await with_band(args, action)


async def cmd_auth_test(args):
    async def action(band):
        print("认证成功")

    await with_band(args, action)


def build_parser():
    parser = argparse.ArgumentParser(description="Mi Smart Band 6 震动控制")
    parser.add_argument("--key", help="auth key（32 位十六进制），覆盖 config.json")
    parser.add_argument("--address", help="手环 BLE 地址，覆盖 config.json")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("battery", help="读取电量").set_defaults(func=cmd_battery)
    sub.add_parser("auth-test", help="测试认证是否通过").set_defaults(func=cmd_auth_test)
    sub.add_parser("stop", help="停止震动").set_defaults(func=cmd_stop)

    p = sub.add_parser("vibrate", help="震动")
    p.add_argument("--preset", help=f"预设模式: {', '.join(PRESETS)}")
    p.add_argument("--on", type=int, help="每次震动时长（毫秒）")
    p.add_argument("--off", type=int, help="每次间隔（毫秒），默认 200")
    p.add_argument("--repeat", type=int, default=1, help="重复次数，默认 1")
    p.set_defaults(func=cmd_vibrate)
    return parser


def main():
    args = build_parser().parse_args()
    try:
        asyncio.run(args.func(args))
    except BandError as e:
        print(f"错误: {e}", file=sys.stderr)
        return 1
    except Exception as e:
        print(f"失败: {type(e).__name__}: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
