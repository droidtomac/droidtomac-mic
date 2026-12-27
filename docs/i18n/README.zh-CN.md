<p align="center">
  <a href="../../README.md">English</a> · <a href="README.ko.md">한국어</a> · <a href="README.ja.md">日本語</a> · <strong>简体中文</strong>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="../../assets/logo-dark.svg" />
    <source media="(prefers-color-scheme: light)" srcset="../../assets/logo-light.svg" />
    <img src="../../assets/logo-light.svg" alt="DroidToMac Mic" width="440" />
  </picture>
</p>

<p align="center">
  <a href="https://github.com/KimSungBeen/droidtomac-mic/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/KimSungBeen/droidtomac-mic/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <a href="https://github.com/KimSungBeen/droidtomac-mic/releases"><img src="https://img.shields.io/github/v/release/KimSungBeen/droidtomac-mic?include_prereleases&style=flat-square&label=Release" alt="Release" /></a>
  <a href="../../LICENSE"><img src="https://img.shields.io/badge/License-MIT-3B82F6?style=flat-square" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Rust-1.88%2B-111827?style=flat-square&logo=rust&logoColor=white" alt="Rust 1.88+" />
  <img src="https://img.shields.io/badge/macOS-Intel%20%2B%20Apple%20Silicon-111827?style=flat-square&logo=apple&logoColor=white" alt="macOS Intel + Apple Silicon" />
  <img src="https://img.shields.io/badge/Android-arm64--v8a%20%7C%2016KB-111827?style=flat-square&logo=android&logoColor=3DDC84" alt="Android arm64-v8a 16KB" />
</p>

**DroidToMac Mic** 通过局域网 Wi-Fi 将你的 Android 手机变成 Mac 的低延迟无线麦克风。项目由共享零分配 Rust 音频核心、原生 Swift 菜单栏应用（Intel + Apple Silicon 通用二进制）以及零 GC Kotlin 前台服务 Android 应用构成。

## 核心特性

- **Intel + Apple Silicon 通用二进制 (`x86_64` + `arm64`)：** 面向 macOS 13.0+ 的单一原生 `DroidToMac Mic.app`，零外部 dylib 依赖。
- **零分配 Rust 音频核心：** 无锁 SPSC 环形缓冲区（`rtrb`）、支持乱序重排与平滑 PLC 的自适应抖动缓冲（20–80 ms）、EMA + PI 时钟漂移补偿与三次 Hermite 重采样、无爆音 5 ms 增益/静音斜坡及软削波保护。
- **4 位 PIN 可信配对与严格数据包闸门：** 首次连接采用类似 AirPlay 的 4 位随机 PIN 校验（60 秒有效、最多 5 次尝试、常量时间比对），配对后颁发 128 位重连令牌；音频到达 CoreAudio 之前在 Rust 层严格校验 `(源 IP, session_id)`。
- **即时断连检测与自动重连：** 双向 `Heartbeat`/`ControlAck` 存活检测、正常停止时快速 `Disconnect`（< 200 ms）、短暂 Wi-Fi 抖动自动恢复，以及推流中即时撤销设备信任。
- **现代 Android 适配 (API 26–36)：** 面向 Android 14–17 16 KB 页大小设备，已验证 **16 KB ELF 对齐**（`0x4000`）与 `zipalign -P 16`，支持常驻前台服务通知及 Android 16+ Live Updates / Samsung Now Bar。
- **原生双语界面：** macOS 与 Android 均完整支持英文与韩文（`en` / `ko`），并提供实时就绪状态检查。

## 系统架构

```mermaid
flowchart LR
    A["Android 应用 (Kotlin + Foreground Service)<br/>NsdManager (_droidtomac._udp.) · AudioRecord 48 kHz PCM16"] --> B["droidtomac-android-ffi (.so)<br/>16 KB 对齐 JNI · Zero-GC 10 ms 分帧"]
    B -->|"局域网 Wi-Fi UDP (DTMM v1)<br/>4 位 PIN + 会话闸门"| C["droidtomac-macos-ffi (.a)<br/>自适应抖动 · PLC · 漂移重采样 · DSP"]
    C --> D["macOS 菜单栏应用 (Swift/SwiftUI)<br/>通用二进制 (x86_64 + arm64) · Bonjour"]
    C -->|"CoreAudio HAL<br/>(严格 BlackHole 保护)"| E["BlackHole 2ch 驱动<br/>Zoom / Meet / OBS / macOS 虚拟麦克风输入"]
```

## 运行要求

- **macOS：** macOS 13.0+（Intel `x86_64` 或 Apple Silicon `arm64`），并已安装 [BlackHole 2ch](https://existential.audio/blackhole/)（`/Library/Audio/Plug-Ins/HAL/BlackHole2ch.driver`）。
- **Android：** 与 Mac 处于同一局域网 Wi-Fi 的 Android 8.0+（API 26+）、`arm64-v8a` 设备。

## 快速开始

### 1. 在 macOS 上安装 BlackHole 2ch

```sh
brew install blackhole-2ch
```

*（也可从 [existential.audio/blackhole](https://existential.audio/blackhole/) 下载官方安装包。）*

### 2. 安装并运行 macOS 应用

1. 从 [GitHub Releases](https://github.com/KimSungBeen/droidtomac-mic/releases) 下载 `DroidToMac-Mic-<version>-macOS-Universal.zip`，解压后将 `DroidToMac Mic.app` 拖入 `/Applications/`。
2. **Gatekeeper 说明（ad-hoc 签名构建）：** 若因未经过付费 Apple Developer ID 公证而被 macOS 拦截，请执行一次以下命令移除隔离属性：
   ```sh
   xattr -cr "/Applications/DroidToMac Mic.app"
   ```
3. 启动 `/Applications/` 中的 **DroidToMac Mic**，在菜单栏确认 **BlackHole 2ch** 已就绪并处于监听状态（`_droidtomac._udp.`）。

### 3. 安装 Android 应用并完成 4 位 PIN 配对

1. 从 [GitHub Releases](https://github.com/KimSungBeen/droidtomac-mic/releases) 下载 `DroidToMac-Mic-<version>-android-arm64-v8a.apk` 并安装（或使用 `adb install -r`）。
2. 在手机上打开 **DroidToMac Mic**，授予麦克风与通知权限，选择自动发现的 Mac（或手动输入局域网 `IP:端口`）。
3. 点击 **Start Mic**。首次连接时 Mac 屏幕会显示 **4 位 PIN**，在 Android 输入即可建立信任；后续连接将自动免 PIN 重连。
4. 在 macOS **系统设置 → 声音 → 输入**，或在 Zoom、Google Meet、Discord、OBS 等软件中选择 **BlackHole 2ch** 作为麦克风输入。

## 安全与隐私

- **纯本地局域网运行：** 音频与控制数据包绝不离开本地 Wi-Fi；无云端服务器、无账号体系、无任何遥测上报。
- **可信会话闸门：** 所有音频包必须匹配通过 4 位 PIN 或 128 位 `auth_token` 授权的 `(IP, session_id)`。请注意局域网 UDP 音频未启用 TLS/DTLS 加密，请在可信本地网络中使用。详见 [SECURITY.md](../../SECURITY.md)。
- **BlackHole 2ch 许可说明：** BlackHole 2ch 是采用 **GPL-3.0** 许可的独立第三方虚拟音频驱动。DroidToMac Mic 不打包、不链接、也不再分发 BlackHole，仅通过标准 macOS CoreAudio API 向用户自行安装的驱动输出音频。

## 从源码构建

```sh
# 1. Rust 格式化、Lint 与测试
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. 构建 macOS 通用二进制（Intel 与 Apple Silicon Mac 通用）
./scripts/build-macos.sh

# 3. 构建 Android arm64-v8a APK + JVM 单元测试 + 16 KB 对齐检查（macOS / Linux）
./scripts/build-android.sh
./scripts/build-android.sh --release
```

更多技术细节请参阅 [docs/PROTOCOL.md](../PROTOCOL.md)、[docs/JNI_CONTRACT.md](../JNI_CONTRACT.md) 与 [CONTRIBUTING.md](../../CONTRIBUTING.md)。

## 开源协议

基于 [MIT License](../../LICENSE) 开源。Copyright (c) 2026 KimSungBeen.
