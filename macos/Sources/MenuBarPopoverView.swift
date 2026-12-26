import AppKit
import SwiftUI

struct MenuBarPopoverView: View {
    @ObservedObject var bridge: DroidMicBridge
    @ObservedObject var l10n: LocalizationManager = .shared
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
            return l10n.string("audio.level_silence")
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
            languageSection

            Divider()

            footerSection
        }
        .padding(14)
        .frame(width: 344)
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
                Text(l10n.string("app.name"))
                    .font(.headline)
                Text(l10n.string("header.subtitle"))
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
                    Text(l10n.string("blackhole.missing.title"))
                        .font(.subheadline.weight(.semibold))
                    Text(l10n.string("blackhole.missing.description"))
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

                Button(copiedBrewCommand ? l10n.string("common.copied") : l10n.string("common.copy")) {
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
                    Label(l10n.string("common.retry"), systemImage: "arrow.clockwise")
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.small)

                if let url = URL(string: "https://existential.audio/blackhole/") {
                    Link(l10n.string("blackhole.download"), destination: url)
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
                Button(l10n.string("common.retry")) {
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
                    Text(bridge.isConnected ? l10n.string("connection.connected_device") : l10n.string("connection.receiver_status"))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    if bridge.isConnected && !bridge.stats.peerAddr.isEmpty {
                        Text(bridge.stats.peerAddr)
                            .font(.subheadline.monospacedDigit().weight(.medium))
                    } else if bridge.isRunning {
                        Text(l10n.string("connection.waiting_android"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    } else {
                        Text(l10n.string("status.stopped"))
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
                        Text(bridge.bonjourPublished ? l10n.string("bonjour.ready") : l10n.string("bonjour.advertising"))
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
                Text(l10n.string("connection.local_address"))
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
                        HStack(spacing: 3) {
                            Image(systemName: copiedEndpoint ? "checkmark" : "doc.on.doc")
                                .font(.caption)
                            Text(copiedEndpoint ? l10n.string("common.copied") : l10n.string("common.copy"))
                                .font(.caption2)
                        }
                    }
                    .buttonStyle(.borderless)
                    .help(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                    .accessibilityLabel(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                }
            }

            if bridge.isRunning {
                Divider()
                HStack(spacing: 0) {
                    telemetryMetric(
                        title: l10n.string("telemetry.packets"),
                        value: "\(bridge.stats.packetsReceived)",
                        detail: l10n.format("telemetry.packets_lost_fmt", bridge.stats.packetsLost),
                        detailColor: bridge.stats.packetsLost > 0 ? .orange : .secondary
                    )
                    Spacer()
                    telemetryMetric(
                        title: l10n.string("telemetry.jitter"),
                        value: String(format: "%.1f ms", bridge.stats.jitterMs),
                        detail: bridge.stats.driftPpm != 0
                            ? l10n.format("telemetry.drift_ppm_fmt", bridge.stats.driftPpm)
                            : l10n.string("telemetry.steady")
                    )
                    Spacer()
                    telemetryMetric(
                        title: l10n.string("telemetry.buffer"),
                        value: String(format: "%.1f ms", bridge.stats.bufferMs),
                        detail: bridge.stats.targetBufferMs > 0
                            ? l10n.format("telemetry.target_ms_fmt", bridge.stats.targetBufferMs)
                            : (bridge.stats.outputSampleRate > 0
                                ? l10n.format("telemetry.sample_rate_khz_fmt", bridge.stats.outputSampleRate / 1000)
                                : "—")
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
                        bridge.isMuted ? l10n.string("audio.unmute") : l10n.string("audio.mute"),
                        systemImage: bridge.isMuted ? "mic.slash.fill" : "mic.fill"
                    )
                    .frame(minWidth: 74)
                }
                .buttonStyle(.bordered)
                .tint(bridge.isMuted ? .orange : nil)
                .controlSize(.small)

                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text(l10n.string("audio.gain"))
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        Spacer()
                        Text("\(gainPercentText) (\(gainDbText))")
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                        if abs(bridge.gain - 1.0) > 0.01 {
                            Button(l10n.string("audio.gain_reset")) {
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
                Text(l10n.string("output.device_title"))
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
                .help(l10n.string("output.refresh_help"))
                .accessibilityLabel(l10n.string("output.refresh_help"))
            }

            Picker(
                l10n.string("output.device_title"),
                selection: Binding(
                    get: { bridge.selectedDeviceName },
                    set: { bridge.selectOutputDevice($0) }
                )
            ) {
                if !bridge.hasBlackHoleDevice {
                    Text(l10n.string("output.blackhole_not_installed"))
                        .tag(DroidMicBridge.blackHoleDefaultSelection)
                }
                ForEach(bridge.outputDevices) { device in
                    Text(device.isBlackHole ? l10n.format("output.virtual_mic_fmt", device.name) : device.name)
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
                        Text(l10n.format("output.non_blackhole_warning_fmt", bridge.selectedDeviceName))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                        if let bh = bridge.outputDevices.first(where: { $0.isBlackHole }) {
                            Button(l10n.format("output.switch_to_fmt", bh.name)) {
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

    // MARK: - Language Switcher

    private var languageSection: some View {
        HStack(spacing: 8) {
            Label(l10n.string("language.title"), systemImage: "globe")
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
            Spacer()
            Picker(
                l10n.string("language.title"),
                selection: $l10n.language
            ) {
                ForEach(AppLanguage.allCases) { option in
                    Text(l10n.displayName(for: option))
                        .tag(option)
                }
            }
            .labelsHidden()
            .pickerStyle(.segmented)
            .controlSize(.small)
            .frame(maxWidth: 196)
        }
    }

    // MARK: - Footer

    private var footerSection: some View {
        HStack {
            Button {
                bridge.toggleListening()
            } label: {
                Label(
                    bridge.isRunning ? l10n.string("action.stop_listening") : l10n.string("action.start_listening"),
                    systemImage: bridge.isRunning ? "stop.circle.fill" : "play.circle.fill"
                )
            }
            .buttonStyle(.borderedProminent)
            .tint(bridge.isRunning ? .red : .accentColor)
            .controlSize(.regular)

            Spacer()

            Button(l10n.string("action.quit")) {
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
