<p align="center">
  <a href="../../README.md">English</a> · <strong>한국어</strong> · <a href="README.ja.md">日本語</a> · <a href="README.zh-CN.md">简体中文</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="../../assets/logo-dark.svg" />
    <source media="(prefers-color-scheme: light)" srcset="../../assets/logo-light.svg" />
    <img src="../../assets/logo-light.svg" alt="DroidToMac Mic" width="440" />
  </picture>
</p>

<p align="center">
  <a href="https://github.com/droidtomac/droidtomac-mic/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/droidtomac/droidtomac-mic/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <a href="https://github.com/droidtomac/droidtomac-mic/releases"><img src="https://img.shields.io/github/v/release/droidtomac/droidtomac-mic?include_prereleases&style=flat-square&label=Release" alt="Release" /></a>
  <a href="../../LICENSE"><img src="https://img.shields.io/badge/License-MIT-3B82F6?style=flat-square" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Rust-1.88%2B-111827?style=flat-square&logo=rust&logoColor=white" alt="Rust 1.88+" />
  <img src="https://img.shields.io/badge/macOS-Intel%20%2B%20Apple%20Silicon-111827?style=flat-square&logo=apple&logoColor=white" alt="macOS Intel + Apple Silicon" />
  <img src="https://img.shields.io/badge/Android-arm64--v8a%20%7C%2016KB-111827?style=flat-square&logo=android&logoColor=3DDC84" alt="Android arm64-v8a 16KB" />
</p>

**DroidToMac Mic**은 로컬 Wi-Fi를 통해 Android 스마트폰을 Mac의 저지연 무선 마이크로 사용할 수 있게 해주는 오픈소스 앱입니다. 공유 제로 할당(zero-allocation) Rust 오디오 코어, 네이티브 Swift 메뉴 막대 앱(Intel + Apple Silicon 유니버설 바이너리), 그리고 제로 GC Kotlin Foreground Service Android 앱으로 구성되어 있습니다.

## 공식 다운로드

[최신 공식 GitHub 릴리스](https://github.com/droidtomac/droidtomac-mic/releases/latest)의 **Assets**에서 아래 파일을 받을 수 있습니다.

- **Android** — 서명된 `DroidToMac-Mic-<version>-android-arm64-v8a.apk`. Android 앱 ID는 `com.droidtomac.mic`입니다.
- **macOS** — Intel 및 Apple Silicon Mac용 `DroidToMac-Mic-<version>-macOS-Universal.zip`. 설치 방법은 [Mac 설정 안내](https://droidtomac.github.io/droidtomac-mic/)를 참고하세요.
- **체크섬** — `SHA256SUMS.txt`에서 두 다운로드 파일의 SHA-256 체크섬을 확인할 수 있습니다.

## 주요 특징

- **Intel + Apple Silicon 유니버설 바이너리 (`x86_64` + `arm64`):** macOS 13.0+ 환경에서 외부 dylib 의존성 없이 동작하는 단일 `DroidToMac Mic.app`.
- **제로 할당 Rust 오디오 코어:** 락프리 SPSC 링 버퍼(`rtrb`), 패킷 재정렬 및 부드러운 PLC를 갖춘 적응형 지터 버퍼(20–80 ms), EMA + PI 클럭 드리프트 보정 및 3차 Hermite 리샘플링, 클릭 없는 5 ms 게인/음소거 램프, 소프트 클리핑.
- **4자리 PIN 신뢰 페어링 & 엄격한 패킷 게이트:** 최초 연결 시 AirPlay 방식의 4자리 PIN 인증(유효시간 60초, 최대 5회 시도, 상수 시간 검증), 재연결용 128비트 인증 토큰, CoreAudio 전달 전 Rust 레벨의 `(소스 IP, session_id)` 엄격 검증.
- **즉각적인 연결 끊김 감지 & 자동 재연결:** 양방향 `Heartbeat`/`ControlAck` 생존 확인, 정상 `Disconnect` 즉시 해제(< 200 ms), 일시적 Wi-Fi 끊김 자동 복구, 스트리밍 중 신뢰 해제 지원.
- **최신 Android 대응 (API 26–36):** Android 14–17 16KB 페이지 기기를 위한 **16KB ELF 정렬**(`0x4000`) 및 `zipalign -P 16` 검증 완료, 지속 Foreground Service 알림, Android 16+ Live Updates 및 Samsung Now Bar 지원.
- **한국어 / 영어 기본 지원:** macOS와 Android 앱 모두 한국어/영어 완전 로컬라이징과 실시간 설정 준비 상태 점검 제공.

## 아키텍처

```mermaid
flowchart LR
    A["Android 앱 (Kotlin + Foreground Service)<br/>NsdManager (_droidtomac._udp.) · AudioRecord 48 kHz PCM16"] --> B["droidtomac-android-ffi (.so)<br/>16 KB 정렬 JNI · Zero-GC 10 ms 프레이밍"]
    B -->|"로컬 Wi-Fi UDP (DTMM v1)<br/>4자리 PIN + 세션 게이트"| C["droidtomac-macos-ffi (.a)<br/>적응형 지터 · PLC · 드리프트 리샘플러 · DSP"]
    C --> D["macOS 메뉴 막대 앱 (Swift/SwiftUI)<br/>유니버설 바이너리 (x86_64 + arm64) · Bonjour"]
    C -->|"CoreAudio HAL<br/>(BlackHole 전용 가드)"| E["BlackHole 2ch 드라이버<br/>Zoom / Meet / OBS / macOS 가상 마이크 입력"]
```

## 요구 사항

- **macOS:** macOS 13.0+ (Intel `x86_64` 또는 Apple Silicon `arm64`) 및 `/Library/Audio/Plug-Ins/HAL/BlackHole2ch.driver`에 설치된 [BlackHole 2ch](https://existential.audio/blackhole/).
- **Android:** Mac과 같은 로컬 Wi-Fi 네트워크에 연결된 Android 8.0+ (API 26+), `arm64-v8a` 기기.

## 빠른 시작

### 1. macOS에 BlackHole 2ch 설치

```sh
brew install blackhole-2ch
```

*(또는 [existential.audio/blackhole](https://existential.audio/blackhole/)에서 공식 설치 프로그램을 다운로드하세요.)*

### 2. macOS 앱 설치 및 실행

1. [공식 다운로드](#공식-다운로드)에서 macOS 유니버설 ZIP을 받아 압축을 풀고 `DroidToMac Mic.app`을 `/Applications/`로 이동합니다.
2. **Gatekeeper 안내 (ad-hoc 서명 빌드):** 유료 Apple Developer ID 공증이 적용되지 않아 macOS가 앱을 확인할 수 없다고 표시하면 터미널에서 격리 속성을 한 번 해제하세요:
   ```sh
   xattr -cr "/Applications/DroidToMac Mic.app"
   ```
3. `/Applications/`에서 **DroidToMac Mic**을 실행하고 메뉴 막대 팝오버에서 **BlackHole 2ch** 준비 및 수신 대기(`_droidtomac._udp.`) 상태를 확인합니다.

### 3. Android 앱 설치 및 4자리 PIN 페어링

1. [공식 다운로드](#공식-다운로드)에서 서명된 Android APK를 받아 설치합니다(또는 `adb install -r`).
2. Android에서 **DroidToMac Mic**을 열고 마이크 및 알림 권한을 허용한 뒤 검색된 Mac을 선택합니다(또는 LAN `IP:포트` 직접 입력).
3. **마이크 시작**을 누르면 최초 연결 시 Mac 화면에 **4자리 PIN**이 표시됩니다. Android에 PIN을 입력하면 신뢰 기기로 등록되어 이후에는 PIN 없이 자동 재연결됩니다.
4. macOS **시스템 설정 → 사운드 → 입력** 또는 Zoom, Google Meet, Discord, OBS 등에서 입력 장치로 **BlackHole 2ch**를 선택합니다.

## 보안 및 개인정보

- **100% 로컬 LAN 동작:** 오디오와 제어 패킷은 로컬 Wi-Fi 외부로 전송되지 않습니다. 클라우드 서버, 계정, 텔레메트리가 전혀 없습니다.
- **신뢰 세션 게이트:** 모든 오디오 패킷은 4자리 PIN 또는 128비트 `auth_token`으로 인가된 `(IP, session_id)`와 일치해야 합니다. 단, LAN UDP 오디오는 TLS/DTLS 암호화가 적용되지 않으므로 신뢰할 수 있는 로컬 네트워크에서 사용하세요. 자세한 내용은 [SECURITY.md](../../SECURITY.md)를 참고하세요.
- **BlackHole 2ch 라이선스 안내:** BlackHole 2ch는 **GPL-3.0** 라이선스의 별도 서드파티 가상 오디오 드라이버입니다. DroidToMac Mic은 BlackHole을 번들링하거나 링크·재배포하지 않으며, 사용자가 설치한 장치로 표준 macOS CoreAudio API를 통해서만 오디오를 라우팅합니다.

## 소스에서 빌드하기

```sh
# 1. Rust 포맷, 린트 및 테스트
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. macOS 유니버설 바이너리 빌드 (Intel / Apple Silicon Mac 모두 동일)
./scripts/build-macos.sh

# 3. Android arm64-v8a APK 빌드 + JVM 단위 테스트 + 16KB 정렬 검증 (macOS / Linux)
./scripts/build-android.sh
./scripts/build-android.sh --release
```

자세한 프로토콜 및 기여 가이드는 [docs/PROTOCOL.md](../PROTOCOL.md), [docs/JNI_CONTRACT.md](../JNI_CONTRACT.md), [CONTRIBUTING.md](../../CONTRIBUTING.md)를 참고하세요.

## 라이선스

[MIT License](../../LICENSE)로 배포됩니다. Copyright (c) 2026 KimSungBeen.

프로젝트 이름을 언급하거나 비공식 빌드를 표시하는 방법은 [앱 이름과 로고 사용 정책](../../BRAND_POLICY.md#앱-이름과-로고-사용-정책)을 참고하세요.
