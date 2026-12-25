# 小米手环6 震动控制器（Mi Band 6 Vibrator）

在 PC 与 Android 上通过蓝牙连接小米手环6，自定义控制震动节奏与时长。

> 仅支持小米手环6（固件 2021 新协议：ECDH B-163 认证 + 2021 分块传输）。其他代际手环协议不同，暂不支持。

## 功能

- 查询电量
- 预设震动模式（短震 / 中震 / 长震 / 断续 / 心跳 / 闹钟）
- 自定义节奏（多段「震动 ms / 停顿 ms」+ 整体重复次数，可保存为命名方案）
- 强度档位（强 / 中 / 弱，通过脉冲占空比近似实现；手环6 固件本身无振幅调节）
- 立即停止震动
- 音频律动（PC / Android）：捕获当前正在播放的声音驱动手环震动，支持「节拍模式」与「音量律动」两种方式；PC 使用 WASAPI 环回，Android 使用系统音频捕获（Android 10+，仅捕获应用播放声音）
- PC 端：CLI + PySide6 图形界面，支持小米账号登录自动获取 auth key
- Android 端：Kotlin + Jetpack Compose 原生 App，支持扫描附近小米手环6、选择连接、多手环配置保存、小米账号登录取 auth key、音频律动

## 目录结构

- `miband6.py`：核心协议与 CLI
- `ecdh_b163.py`：ECDH B-163 密钥协商
- `gui.py`：PySide6 桌面界面
- `audio_vibe.py`：电脑系统音频环回捕获与节拍/响度分析
- `fetch_key.py`：小米账号登录取 auth key
- `config.example.json`：PC 配置示例
- `android/`：Android 工程

## 使用前准备

1. 获取手环的蓝牙地址与 16 字节 auth key：使用 `fetch_key.py` 或 GUI 的「登录 / 获取密钥」登录小米账号获取，或从其他可信工具获取后手动填写。
2. 手环同一时间只能被一个中心设备连接：连接前请断开手机「小米运动健康」及电脑蓝牙对手环的占用，并点亮手环屏幕使其广播。
3. 复制 `config.example.json` 为 `config.json` 并填写 `address`、`auth_key`。`config.json` 已加入 `.gitignore`，不会被提交。

## PC 端

```powershell
python -m venv .venv
.\.venv\Scripts\pip install bleak PySide6 qasync requests huami-token playwright pyaudiowpatch numpy
.\.venv\Scripts\python gui.py
```

音频律动：连接手环后，在界面「音频律动（跟随电脑正在播放的声音）」中选择输出设备的系统声音环回、模式（节拍模式 / 音量律动）与灵敏度，点击「开始律动」；播放任意声音即可带动手环震动，点击「停止律动」或「停止震动」结束。

CLI 示例：

```powershell
.\.venv\Scripts\python miband6.py battery
.\.venv\Scripts\python miband6.py vibrate --preset heartbeat
.\.venv\Scripts\python miband6.py vibrate --on 300 --off 300 --repeat 3
.\.venv\Scripts\python miband6.py stop
```

登录小米账号触发二次验证时，`fetch_key.py` 会用系统 Edge 浏览器打开验证页面（需安装 Edge）。

## Android 端

使用 Android Studio 打开 `android/` 目录，或命令行构建（需要 JDK 17+ 与 Android SDK，compileSdk 36）：

```powershell
cd android
gradle assembleDebug
```

APK 输出在 `android/app/build/outputs/apk/debug/app-debug.apk`。也可直接从 [Releases](https://github.com/wwwwhoami97/miband6-vibrator/releases) 下载已构建的 APK（当前 v1.2.0）。

Android App 使用方式：
1. 打开手机蓝牙并点亮手环屏幕，确保「小米运动健康」与电脑蓝牙未占用手环。
2. 点击「扫描附近的小米手环6」，授予「附近设备」权限（Android 11 及以下还需定位权限并开启系统定位），约 10 秒后从列表中点选目标手环。
3. 已保存过 auth key 的手环会直接连接；首次连接的新手环会弹窗要求填写 auth key，连接成功后自动保存为手环档案，之后可一键选择连接。
4. 可在「手环配置」中点「小米账号登录获取密钥」：登录小米账号（可能需要二次验证），从账号下已绑定设备中直接选择，自动填充地址与 auth key 并保存档案；在扫描新设备的弹窗中也可选择「从小米账号自动获取 auth key」，按 MAC 自动匹配并连接。登录密码不会保存。
5. 也可手动输入蓝牙地址与 auth key，连接成功后同样会保存档案。仓库不含任何真实密钥。
6. 音频律动（Android 10 及以上）：连接手环并播放手机声音，在「音频律动」卡片选择节拍模式或音量律动、调整灵敏度后点「开始律动」，按系统提示同意录屏/投射授权（仅用于捕获应用播放的声音，不采集屏幕内容也不使用麦克风）。运行时显示常驻通知、音量条跳动并驱动手环震动，可实时切换模式与灵敏度；点「停止律动」「停止震动」或断开连接结束。部分受 DRM 保护或禁止内录的应用声音无法被捕获。

## 协议参考

认证与分块编解码逻辑参考了 Gadgetbridge 的开源实现（HuamiSupport / InitOperation2021 / ECDH_B163 等）。本项目与小米 / 华米官方无关，仅供学习与个人使用。

## 免责声明

使用本工具产生的任何后果由使用者自行承担；请仅操作自己拥有或已获授权的手环。
