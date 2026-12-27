<p align="center">
  <a href="../../README.md">English</a> · <a href="README.ko.md">한국어</a> · <strong>日本語</strong> · <a href="README.zh-CN.md">简体中文</a>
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

**DroidToMac Mic** は、ローカル Wi-Fi 経由で Android スマートフォンを Mac の低遅延ワイヤレスマイクとして使えるオープンソースアプリです。共通のゼロアロケーション Rust オーディオコア、ネイティブ Swift メニューバーアプリ（Intel + Apple Silicon ユニバーサルバイナリ）、ゼロ GC Kotlin Foreground Service Android アプリで構成されています。

## 主な特徴

- **Intel + Apple Silicon ユニバーサルバイナリ (`x86_64` + `arm64`):** macOS 13.0+ 向けの単一 `DroidToMac Mic.app`。外部 dylib 依存ゼロ。
- **ゼロアロケーション Rust オーディオコア:** ロックフリー SPSC リングバッファ（`rtrb`）、パケット並び替えと滑らかな PLC を備えた適応ジッタバッファ（20–80 ms）、EMA + PI クロックドリフト補正と 3 次 Hermite リサンプリング、クリックノイズのない 5 ms ゲイン/ミュートランプ、ソフトクリッピング。
- **4 桁 PIN ペアリング & 厳格なパケットゲート:** 初回接続時の AirPlay スタイル 4 桁 PIN 認証（有効期限 60 秒・最大 5 回・定数時間検証）、再接続用 128 ビット認証トークン、CoreAudio へ渡す前に Rust 側で `(送信元 IP, session_id)` を厳格チェック。
- **即時切断検知 & 自動再接続:** 双方向 `Heartbeat`/`ControlAck` 死活監視、正常終了時の即時 `Disconnect`（< 200 ms）、一時的な Wi-Fi 瞬断からの自動復帰、配信中の信頼取り消しに対応。
- **最新 Android 対応 (API 26–36):** Android 14–17 の 16 KB ページサイズ端末向けに **16 KB ELF アラインメント**（`0x4000`）および `zipalign -P 16` 検証済み。常駐 Foreground Service 通知、Android 16+ Live Updates / Samsung Now Bar に対応。
- **ネイティブ多言語 UI:** macOS / Android ともに英語・韓国語（`en` / `ko`）に完全対応し、セットアップ準備チェックをリアルタイム表示。

## アーキテクチャ

```mermaid
flowchart LR
    A["Android アプリ (Kotlin + Foreground Service)<br/>NsdManager (_droidtomac._udp.) · AudioRecord 48 kHz PCM16"] --> B["droidtomac-android-ffi (.so)<br/>16 KB アライン JNI · Zero-GC 10 ms フレーミング"]
    B -->|"ローカル Wi-Fi UDP (DTMM v1)<br/>4 桁 PIN + セッションゲート"| C["droidtomac-macos-ffi (.a)<br/>適応ジッタ · PLC · ドリフトリサンプラ · DSP"]
    C --> D["macOS メニューバーアプリ (Swift/SwiftUI)<br/>ユニバーサルバイナリ (x86_64 + arm64) · Bonjour"]
    C -->|"CoreAudio HAL<br/>(BlackHole 専用ガード)"| E["BlackHole 2ch ドライバ<br/>Zoom / Meet / OBS / macOS 仮想マイク入力"]
```

## 動作要件

- **macOS:** macOS 13.0+（Intel `x86_64` または Apple Silicon `arm64`）、および `/Library/Audio/Plug-Ins/HAL/BlackHole2ch.driver` にインストールされた [BlackHole 2ch](https://existential.audio/blackhole/)。
- **Android:** Mac と同じローカル Wi-Fi ネットワーク上にある Android 8.0+（API 26+）、`arm64-v8a` 端末。

## クイックスタート

### 1. macOS に BlackHole 2ch をインストール

```sh
brew install blackhole-2ch
```

*（または [existential.audio/blackhole](https://existential.audio/blackhole/) から公式インストーラを入手できます。）*

### 2. macOS アプリのインストールと起動

1. [GitHub Releases](https://github.com/KimSungBeen/droidtomac-mic/releases) から `DroidToMac-Mic-<version>-macOS-Universal.zip` をダウンロードして展開し、`DroidToMac Mic.app` を `/Applications/` に配置します。
2. **Gatekeeper に関する注意（ad-hoc 署名ビルド）:** Apple Developer ID による公証がないため検証できない旨の警告が出る場合は、一度だけ隔離属性を解除してください:
   ```sh
   xattr -cr "/Applications/DroidToMac Mic.app"
   ```
3. `/Applications/` から **DroidToMac Mic** を起動し、メニューバーで **BlackHole 2ch** が準備完了・待機中（`_droidtomac._udp.`）であることを確認します。

### 3. Android アプリのインストールと 4 桁 PIN ペアリング

1. [GitHub Releases](https://github.com/KimSungBeen/droidtomac-mic/releases) から `DroidToMac-Mic-<version>-android-arm64-v8a.apk` をダウンロードしてインストールします（または `adb install -r`）。
2. Android で **DroidToMac Mic** を開き、マイクおよび通知権限を許可して検出された Mac を選択します（または `IP:ポート` を手動入力）。
3. **Start Mic** をタップします。初回接続時は Mac に **4 桁の PIN** が表示されるため、Android 側で入力してください。次回以降は PIN なしで自動再接続されます。
4. macOS の **システム設定 → サウンド → 入力**、または Zoom / Google Meet / Discord / OBS などのマイク入力として **BlackHole 2ch** を選択します。

## セキュリティとプライバシー

- **100% ローカル LAN 動作:** 音声・制御パケットはローカル Wi-Fi 外へ一切送信されません。クラウドサーバー・アカウント・テレメトリはゼロです。
- **信頼セッションゲート:** すべての音声パケットは 4 桁 PIN または 128 ビット `auth_token` により認可された `(IP, session_id)` と一致する必要があります。なお LAN UDP 音声は TLS/DTLS 暗号化されていないため、信頼できるローカルネットワーク上でご利用ください。詳細は [SECURITY.md](../../SECURITY.md) を参照してください。
- **BlackHole 2ch ライセンスについて:** BlackHole 2ch は **GPL-3.0** ライセンスの独立したサードパーティ製仮想オーディオドライバです。DroidToMac Mic は BlackHole を同梱・リンク・再配布せず、ユーザーが別途インストールしたデバイスへ標準 CoreAudio API 経由でのみ出力します。

## ソースからのビルド

```sh
# 1. Rust フォーマット・Lint・テスト
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. macOS ユニバーサルバイナリビルド（Intel / Apple Silicon 両対応）
./scripts/build-macos.sh

# 3. Android arm64-v8a APK ビルド + JVM 単体テスト + 16 KB アラインメント検証（macOS / Linux）
./scripts/build-android.sh
./scripts/build-android.sh --release
```

詳細は [docs/PROTOCOL.md](../PROTOCOL.md)、[docs/JNI_CONTRACT.md](../JNI_CONTRACT.md)、[CONTRIBUTING.md](../../CONTRIBUTING.md) を参照してください。

## ライセンス

[MIT License](../../LICENSE) の下で公開されています。Copyright (c) 2026 KimSungBeen.
