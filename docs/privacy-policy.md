# Privacy Policy — DroidToMac Mic

**App:** DroidToMac Mic (`com.droidtomac.mic`)
**Effective Date:** December 28, 2026
**Live URL (GitHub Pages):** `https://droidtomac.github.io/droidtomac-mic/privacy-policy.html`

---

## English

### 1. Overview
**DroidToMac Mic** operates strictly over your local Wi-Fi network. We do not collect, store on external servers, sell, or share any personal data, audio recordings, usage analytics, advertising identifiers, or telemetry.

### 2. Permissions & How They Are Used
- **Microphone (`RECORD_AUDIO`):** Used strictly to capture live PCM16 audio while you actively stream to your paired Mac over your local Wi-Fi network (LAN). Audio is streamed in real time and is never recorded to storage, never logged, and never transmitted to any cloud or third-party server.
- **Local Wi-Fi & mDNS Discovery (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`):** Used exclusively to detect Wi-Fi connectivity, discover your Mac running DroidToMac Mic on the same local network via mDNS/DNS-SD (`_droidtomac._udp.`), and exchange pairing/audio UDP packets directly with your Mac. The app does not request location or `NEARBY_WIFI_DEVICES` tracking permissions and makes no connections to external servers.
- **Notifications & Microphone Foreground Service (`POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`):** Used solely to keep live microphone streaming active while the app is in the background or the screen is locked, and to display a persistent status notification with Mute and End controls.

### 3. Local-Only Data Storage
To support one-time 4-digit PIN pairing and user preferences, the app stores only the following information locally in private on-device storage:
- A randomly generated device installation ID and trusted Mac pairing tokens (used solely for local reconnect authentication with your Mac).
- Last selected Mac IP/port (if manually entered) and in-app language preference.

Android cloud/auto backup is explicitly disabled (`android:allowBackup="false"`). You can remove any trusted Mac inside the app ("Forget"), or clear app data / uninstall the app to permanently delete all locally stored data.

### 4. Analytics, Ads & Third-Party Sharing
DroidToMac Mic contains no ads, no analytics SDKs, no crash-reporting trackers, and no third-party data processors. No user data is collected or shared with any third party.

### 5. Children's Privacy
Because DroidToMac Mic does not collect any personal information from anyone, it does not knowingly collect personal information from children under 13 (or the applicable age in your jurisdiction).

### 6. Changes & Contact
If this Privacy Policy is updated, the revised version will be posted with an updated effective date. For privacy questions or support requests, contact the maintainer via GitHub Issues:
- https://github.com/droidtomac/droidtomac-mic/issues

---

## 한국어 (개인정보처리방침)

### 1. 개요
**DroidToMac Mic**은 사용자의 로컬 Wi-Fi 네트워크 안에서만 동작하도록 설계되었습니다. 개발자는 어떠한 개인정보, 음성 녹음, 사용 분석 데이터, 광고 식별자 또는 텔레메트리도 수집하거나 외부 서버에 저장·전송·제3자 공유하지 않습니다.

### 2. 권한 및 사용 목적
- **마이크 (`RECORD_AUDIO`):** 사용자가 직접 연결한 로컬 Wi-Fi(LAN) 상의 Mac으로 실시간 PCM16 마이크 오디오를 전송할 때만 사용합니다. 오디오는 실시간 스트리밍 전용이며, 기기에 녹음·저장되거나 외부·클라우드 서버로 전송되지 않습니다.
- **로컬 Wi-Fi 및 mDNS 기기 탐색 (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`):** Wi-Fi 연결 상태 확인, 같은 로컬 네트워크에서 실행 중인 Mac용 DroidToMac Mic 앱 자동 탐색(mDNS/DNS-SD `_droidtomac._udp.`), 그리고 Mac과의 직접 UDP 페어링·오디오 전송에만 사용합니다. 위치 권한이나 `NEARBY_WIFI_DEVICES` 추적 권한을 요청하지 않으며 외부 서버에 접속하지 않습니다.
- **알림 및 마이크 포그라운드 서비스 (`POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`):** 화면이 꺼지거나 앱이 백그라운드에 있을 때도 실시간 마이크 전송을 유지하고, 음소거/종료 버튼이 포함된 상시 상태 알림을 표시하는 용도로만 사용합니다.

### 3. 기기 내 로컬 저장 정보
최초 1회 4자리 PIN 연결 및 사용자 설정 유지를 위해 아래 정보만 기기 내부 전용 저장소에 로컬 저장됩니다.
- 무작위 생성된 기기 설치 ID 및 신뢰된 Mac 페어링 토큰 (로컬 재연결 인증 전용)
- 직접 입력한 Mac IP·포트 및 앱 언어 설정

Android 자동 클라우드 백업은 명시적으로 비활성화되어 있습니다(`android:allowBackup="false"`). 앱 내에서 신뢰된 Mac을 해제하거나 앱 데이터 삭제·앱 제거를 통해 모든 로컬 정보를 즉시 영구 삭제할 수 있습니다.

### 4. 분석, 광고 및 제3자 제공
DroidToMac Mic에는 광고, 분석 SDK, 크래시 추적기 및 제3자 데이터 처리 모듈이 포함되어 있지 않습니다. 어떠한 사용자 데이터도 수집하거나 제3자에게 제공하지 않습니다.

### 5. 아동의 개인정보 보호
DroidToMac Mic은 모든 사용자로부터 어떠한 개인정보도 수집하지 않으므로, 만 14세 미만(또는 각 국가 법령상 아동 기준) 아동의 개인정보 역시 수집하지 않습니다.

### 6. 변경 사항 및 문의
본 개인정보처리방침이 변경되는 경우 시행일과 함께 게시합니다. 개인정보 관련 문의는 GitHub Issues를 통해 개발자에게 연락해 주세요:
- https://github.com/droidtomac/droidtomac-mic/issues
