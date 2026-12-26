import AppKit
import DroidToMacMacOS
import Foundation

@MainActor
private func runSmokeTest() -> Int32 {
    print("[DroidToMac Mic smoke-test] Starting headless FFI & bridge verification...")

    // 1. Verify Bonjour TXT record encoding matches docs/PROTOCOL.md
    let txtData = BonjourAdvertiser.encodeTXTRecord(displayName: "DroidToMac-Test-Mac")
    let decoded = NetService.dictionary(fromTXTRecord: txtData)
    let expected: [String: String] = [
        "v": "1",
        "sr": "48000",
        "ch": "1",
        "frame": "480",
        "proto": "pcm16le",
        "name": "DroidToMac-Test-Mac",
    ]
    for (key, value) in expected {
        guard let raw = decoded[key], String(data: raw, encoding: .utf8) == value else {
            fputs("[DroidToMac Mic smoke-test] FAIL: TXT record mismatch for key '\(key)'\n", stderr)
            return 1
        }
    }
    print("[DroidToMac Mic smoke-test] Bonjour TXT record verified: \(expected.keys.sorted().joined(separator: ", "))")

    // 2. Initialize DroidToMacBridge (wraps droidtomac_create, device listing, stats polling)
    let bridge = DroidToMacBridge()
    print("[DroidToMac Mic smoke-test] Enumerated \(bridge.outputDevices.count) CoreAudio output device(s); hasBlackHole=\(bridge.hasBlackHoleDevice)")
    print("[DroidToMac Mic smoke-test] Default selectedDeviceName='\(bridge.selectedDeviceName)' (isNonBlackHoleSelected=\(bridge.isNonBlackHoleSelected))")

    // Strictly verify we NEVER auto-select a non-BlackHole device
    guard !bridge.isNonBlackHoleSelected else {
        fputs("[DroidToMac Mic smoke-test] FAIL: Default selection picked a non-BlackHole device: \(bridge.selectedDeviceName)\n", stderr)
        return 2
    }

    // 3. Exercise gain & mute FFI controls
    bridge.setGain(1.35)
    bridge.setMuted(true)
    bridge.pollStatsOnce()
    guard bridge.stats.muted else {
        fputs("[DroidToMac Mic smoke-test] FAIL: Expected muted=true in telemetry\n", stderr)
        return 3
    }
    guard abs(bridge.stats.gain - 1.35) < 0.01 else {
        fputs("[DroidToMac Mic smoke-test] FAIL: Expected gain ~1.35, got \(bridge.stats.gain)\n", stderr)
        return 4
    }
    bridge.setMuted(false)
    bridge.setGain(1.0)

    // 4. Exercise startListening & graceful BlackHole handling
    bridge.startListening(port: 0)
    if bridge.isBlackHoleMissing {
        print("[DroidToMac Mic smoke-test] BlackHole 2ch not installed — gracefully surfaced DROIDTOMAC_ERR_NO_BLACKHOLE without speaker fallback")
    } else if bridge.isRunning {
        print("[DroidToMac Mic smoke-test] Listening on \(bridge.listeningEndpoint) -> activeDevice='\(bridge.stats.activeDevice)'")
        guard bridge.stats.boundPort > 0 else {
            fputs("[DroidToMac Mic smoke-test] FAIL: Running state reported boundPort == 0\n", stderr)
            return 5
        }
        bridge.stopListening()
        guard !bridge.isRunning, bridge.stats.boundPort == 0 else {
            fputs("[DroidToMac Mic smoke-test] FAIL: stopListening did not reset state/port\n", stderr)
            return 6
        }
    } else {
        fputs("[DroidToMac Mic smoke-test] FAIL: Unexpected error on startListening: \(bridge.errorMessage ?? "unknown")\n", stderr)
        return 7
    }

    // 5. Verify CoreAudio default input monitoring (read-only — never mutate audio settings in smoke-test)
    let inputMonitor = SystemAudioInputMonitor()
    print("[DroidToMac Mic smoke-test] Default input device='\(inputMonitor.currentDefaultInputName)' (isDefaultInputBlackHole=\(inputMonitor.isDefaultInputBlackHole), blackHoleInputAvailable=\(inputMonitor.blackHoleInputDeviceID != nil))")

    // 6. Verify bundled en & ko localizations load cleanly when run inside DroidToMac Mic.app
    if let enBundle = LocalizationManager.bundle(forCode: "en"),
       let koBundle = LocalizationManager.bundle(forCode: "ko") {
        let enTitle = enBundle.localizedString(forKey: "action.open_sound_settings", value: "", table: nil)
        let koTitle = koBundle.localizedString(forKey: "action.open_sound_settings", value: "", table: nil)
        guard enTitle == "Sound Settings", koTitle == "사운드 설정" else {
            fputs("[DroidToMac Mic smoke-test] FAIL: Localization lookup mismatch (en='\(enTitle)', ko='\(koTitle)')\n", stderr)
            return 8
        }
        print("[DroidToMac Mic smoke-test] Localizations verified: en='\(enTitle)', ko='\(koTitle)'")
    }

    print("[DroidToMac Mic smoke-test] PASS")
    return 0
}

if CommandLine.arguments.contains("--smoke-test") {
    let code = MainActor.assumeIsolated {
        runSmokeTest()
    }
    exit(code)
}

MainActor.assumeIsolated {
    let app = NSApplication.shared
    app.setActivationPolicy(.accessory)
    let delegate = AppDelegate()
    app.delegate = delegate
    withExtendedLifetime(delegate) {
        app.run()
    }
}
