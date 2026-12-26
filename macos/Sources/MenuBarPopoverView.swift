import AppKit
import SwiftUI

struct MenuBarPopoverView: View {
    @ObservedObject var bridge: DroidMicBridge
    let onQuit: () -> Void

    @State private var copiedEndpoint = false
    @State private var copiedBrewCommand = false

    private var statusTint: Color {
        if bridge.isBlackHoleMissing || bridge.stats.state == .error {
            return .red
        }
        if bridge.isRunning && bridge.isMuted {
            return .orange
        }
        switch bridge.stats.state {
        case .connected:
            return .green
        case .listening:
            return .blue
        case .idle:
            return .secondary
        case .error:
            return .red
        }
    }

    private var gainPercentText: String {
        "\(Int((bridge.gain * 100.0).rounded()))%"
    }

    private var gainDbText: String {
        if bridge.gain <= 0.0005 {
            return "-∞ dB"
        }
        let db = 20.0 * log10(bridge.gain)
        return String(format: "%+.1f dB", db)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            headerSection

            if bridge.isBlackHoleMissing {
                blackHoleMissingCard
            } else if let error = bridge.errorMessage, !error.isEmpty {
                genericErrorCard(message: error)
            }

            connectionSection
            audioControlsSection
            outputDeviceSection

            Divider()

            footerSection
        }
        .padding(14)
        .frame(width: 336)
    }

    // MARK: - Header

    private var headerSection: some View {
        HStack(spacing: 10) {
            Image(systemName: headerSymbolName)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(statusTint)
                .frame(width: 28, height: 28)
                .background(statusTint.opacity(0.14), in: RoundedRectangle(cornerRadius: 7, style: .continuous))

            VStack(alignment: .leading, spacing: 1) {
                Text("DroidMic")
                    .font(.headline)
                Text("Wi-Fi Microphone Receiver")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }

            Spacer()

            HStack(spacing: 5) {
                Circle()
                    .fill(statusTint)
                    .frame(width: 7, height: 7)
                Text(bridge.statusLabel)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(statusTint)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(statusTint.opacity(0.12), in: Capsule())
        }
    }

    private var headerSymbolName: String {
        if bridge.isBlackHoleMissing || bridge.stats.state == .error {
            return "exclamationmark.triangle.fill"
        }
        if bridge.isMuted {
            return "mic.slash.fill"
        }
        return bridge.isConnected ? "mic.fill" : "mic"
    }

    // MARK: - Error / BlackHole Recovery

    private var blackHoleMissingCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .foregroundStyle(.red)
                    .font(.subheadline)
                VStack(alignment: .leading, spacing: 3) {
                    Text("BlackHole 2ch Required")
                        .font(.subheadline.weight(.semibold))
                    Text("DroidMic routes audio to BlackHole 2ch so apps see it as a microphone, and never auto-falls back to speakers.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            HStack(spacing: 6) {
                Text("brew install blackhole-2ch")
                    .font(.system(.caption2, design: .monospaced))
                    .lineLimit(1)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 4)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 5, style: .continuous))

                Button(copiedBrewCommand ? "Copied" : "Copy") {
                    copyToPasteboard("brew install blackhole-2ch")
                    copiedBrewCommand = true
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                        copiedBrewCommand = false
                    }
                }
                .controlSize(.small)
            }

            HStack(spacing: 8) {
                Button {
                    bridge.retryBlackHoleAndStart()
                } label: {
                    Label("Retry", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.small)

                if let url = URL(string: "https://existential.audio/blackhole/") {
                    Link("Download BlackHole", destination: url)
                        .font(.caption)
                }
            }
        }
        .padding(10)
        .background(Color.red.opacity(0.09), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .stroke(Color.red.opacity(0.28), lineWidth: 1)
        )
    }

    private func genericErrorCard(message: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "exclamationmark.circle.fill")
                .foregroundStyle(.red)
            VStack(alignment: .leading, spacing: 6) {
                Text(message)
                    .font(.caption)
                    .fixedSize(horizontal: false, vertical: true)
                Button("Retry") {
                    bridge.startListening()
                }
                .controlSize(.small)
            }
            Spacer(minLength: 0)
        }
        .padding(9)
        .background(Color.red.opacity(0.09), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .stroke(Color.red.opacity(0.25), lineWidth: 1)
        )
    }

    // MARK: - Connection & Telemetry

    private var connectionSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(bridge.isConnected ? "Connected Device" : "Receiver Status")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    if bridge.isConnected && !bridge.stats.peerAddr.isEmpty {
                        Text(bridge.stats.peerAddr)
                            .font(.subheadline.monospacedDigit().weight(.medium))
                    } else if bridge.isRunning {
                        Text("Waiting for Android device…")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    } else {
                        Text("Stopped")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer()
                if bridge.isRunning {
                    HStack(spacing: 4) {
                        Circle()
                            .fill(bridge.bonjourPublished ? Color.green : Color.orange)
                            .frame(width: 6, height: 6)
                        Text(bridge.bonjourPublished ? "Bonjour Ready" : "Advertising…")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
            }

            // Local listening endpoint for manual Android fallback
            HStack(spacing: 6) {
                Image(systemName: "network")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text("Local:")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text(bridge.listeningEndpoint)
                    .font(.caption.monospacedDigit().weight(.medium))
                    .textSelection(.enabled)
                Spacer()
                if bridge.stats.boundPort > 0 {
                    Button {
                        copyToPasteboard(bridge.listeningEndpoint)
                        copiedEndpoint = true
                        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                            copiedEndpoint = false
                        }
                    } label: {
                        Image(systemName: copiedEndpoint ? "checkmark" : "doc.on.doc")
                            .font(.caption)
                    }
                    .buttonStyle(.borderless)
                    .help("Copy IP:Port for manual Android connection")
                }
            }

            if bridge.isRunning {
                Divider()
                HStack(spacing: 0) {
                    telemetryMetric(
                        title: "Packets",
                        value: "\(bridge.stats.packetsReceived)",
                        detail: bridge.stats.packetsLost > 0 ? "\(bridge.stats.packetsLost) lost" : "0 lost",
                        detailColor: bridge.stats.packetsLost > 0 ? .orange : .secondary
                    )
                    Spacer()
                    telemetryMetric(
                        title: "Jitter",
                        value: String(format: "%.1f ms", bridge.stats.jitterMs),
                        detail: bridge.stats.driftPpm != 0 ? "\(bridge.stats.driftPpm) ppm" : "steady"
                    )
                    Spacer()
                    telemetryMetric(
                        title: "Buffer",
                        value: String(format: "%.1f ms", bridge.stats.bufferMs),
                        detail: bridge.stats.targetBufferMs > 0
                            ? String(format: "tgt %.0f ms", bridge.stats.targetBufferMs)
                            : (bridge.stats.outputSampleRate > 0 ? "\(bridge.stats.outputSampleRate / 1000) kHz" : "—")
                    )
                }
            }
        }
        .padding(10)
        .background(Color.primary.opacity(0.045), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
    }

    private func telemetryMetric(
        title: String,
        value: String,
        detail: String,
        detailColor: Color = .secondary
    ) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            Text(title)
                .font(.caption2)
                .foregroundStyle(.secondary)
            Text(value)
                .font(.caption.monospacedDigit().weight(.semibold))
            Text(detail)
                .font(.caption2.monospacedDigit())
                .foregroundStyle(detailColor)
        }
    }

    // MARK: - Audio Controls

    private var audioControlsSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            AudioLevelMeterView(
                rms: bridge.smoothedRms,
                peak: bridge.heldPeak,
                rmsDbfs: bridge.stats.rmsDbfs,
                isMuted: bridge.isMuted,
                isConnected: bridge.isConnected
            )

            HStack(spacing: 10) {
                Button {
                    bridge.toggleMute()
                } label: {
                    Label(
                        bridge.isMuted ? "Unmute" : "Mute",
                        systemImage: bridge.isMuted ? "mic.slash.fill" : "mic.fill"
                    )
                    .frame(minWidth: 74)
                }
                .buttonStyle(.bordered)
                .tint(bridge.isMuted ? .orange : nil)
                .controlSize(.small)

                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text("Gain")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        Spacer()
                        Text("\(gainPercentText) (\(gainDbText))")
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                        if abs(bridge.gain - 1.0) > 0.01 {
                            Button("Reset") {
                                bridge.setGain(1.0)
                            }
                            .buttonStyle(.link)
                            .font(.caption2)
                        }
                    }

                    Slider(
                        value: Binding(
                            get: { bridge.gain },
                            set: { bridge.setGain($0) }
                        ),
                        in: 0.0...2.0,
                        step: 0.02
                    )
                    .controlSize(.small)
                }
            }
        }
        .padding(10)
        .background(Color.primary.opacity(0.045), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
    }

    // MARK: - Output Device Picker

    private var outputDeviceSection: some View {
        VStack(alignment: .leading, spacing: 7) {
            HStack {
                Text("Output Device")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Button {
                    bridge.refreshOutputDevices(preserveExplicitSelection: true)
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.caption)
                }
                .buttonStyle(.borderless)
                .help("Refresh CoreAudio output devices")
            }

            Picker(
                "Output Device",
                selection: Binding(
                    get: { bridge.selectedDeviceName },
                    set: { bridge.selectOutputDevice($0) }
                )
            ) {
                if !bridge.hasBlackHoleDevice {
                    Text("BlackHole 2ch (Not Installed)")
                        .tag(DroidMicBridge.blackHoleDefaultSelection)
                }
                ForEach(bridge.outputDevices) { device in
                    Text(device.isBlackHole ? "\(device.name) (Virtual Mic)" : device.name)
                        .tag(device.name)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)

            if bridge.isNonBlackHoleSelected {
                HStack(alignment: .top, spacing: 7) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                        .font(.caption)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Non-BlackHole output selected. Audio will play to \"\(bridge.selectedDeviceName)\" instead of a virtual microphone and may cause speaker feedback.")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                        if let bh = bridge.outputDevices.first(where: { $0.isBlackHole }) {
                            Button("Switch to \(bh.name)") {
                                bridge.selectOutputDevice(bh.name)
                            }
                            .buttonStyle(.link)
                            .font(.caption2)
                        }
                    }
                }
                .padding(8)
                .background(Color.orange.opacity(0.11), in: RoundedRectangle(cornerRadius: 7, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                        .stroke(Color.orange.opacity(0.32), lineWidth: 1)
                )
            }
        }
    }

    // MARK: - Footer

    private var footerSection: some View {
        HStack {
            Button {
                bridge.toggleListening()
            } label: {
                Label(
                    bridge.isRunning ? "Stop Listening" : "Start Listening",
                    systemImage: bridge.isRunning ? "stop.circle.fill" : "play.circle.fill"
                )
            }
            .buttonStyle(.borderedProminent)
            .tint(bridge.isRunning ? .red : .accentColor)
            .controlSize(.regular)

            Spacer()

            Button("Quit") {
                onQuit()
            }
            .keyboardShortcut("q", modifiers: .command)
            .controlSize(.regular)
        }
    }

    private func copyToPasteboard(_ text: String) {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
    }
}
