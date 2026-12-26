import AppKit
import SwiftUI

struct MenuBarPopoverView: View {
    private static let quickGuideDismissedKey = "droidmic.quickGuideDismissed"

    @ObservedObject var bridge: DroidMicBridge
    @ObservedObject var l10n: LocalizationManager = .shared
    let onQuit: () -> Void

    @State private var showQuickGuide: Bool
    @State private var isAdvancedExpanded = false
    @State private var copiedEndpoint = false
    @State private var copiedBrewCommand = false

    init(bridge: DroidMicBridge, onQuit: @escaping () -> Void) {
        self.bridge = bridge
        self.onQuit = onQuit
        let dismissed = UserDefaults.standard.bool(forKey: Self.quickGuideDismissedKey)
        _showQuickGuide = State(initialValue: !dismissed)
    }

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

    private var headerSymbolName: String {
        if bridge.isBlackHoleMissing || bridge.stats.state == .error {
            return "exclamationmark.triangle.fill"
        }
        if bridge.isRunning && bridge.isMuted {
            return "mic.slash.fill"
        }
        return bridge.isConnected ? "mic.fill" : "mic"
    }

    private var volumePercentText: String {
        "\(Int((bridge.gain * 100.0).rounded()))%"
    }

    private var heroSubtitleText: String {
        if !bridge.isRunning {
            return l10n.string("hero.paused_subtitle")
        }
        if bridge.isMuted {
            return l10n.string("hero.muted_subtitle")
        }
        if bridge.isConnected {
            let peer = bridge.connectedPeerDisplay
            return peer.isEmpty
                ? l10n.string("hero.connected_phone")
                : l10n.format("hero.connected_device_fmt", peer)
        }
        return l10n.string("hero.waiting_subtitle")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 11) {
            headerSection

            if bridge.isBlackHoleMissing {
                blackHoleMissingCard
            } else if let error = bridge.errorMessage, !error.isEmpty {
                genericErrorCard(message: error)
            }

            if bridge.isNonBlackHoleSelected {
                nonBlackHoleWarningCard
            }

            if showQuickGuide {
                quickGuideCard
            }

            heroMicCard
            quickActionBar
            advancedDisclosureSection

            Divider()

            footerSection
        }
        .padding(14)
        .frame(width: 356)
    }

    // MARK: - Header

    private var headerSection: some View {
        HStack(spacing: 8) {
            Image(systemName: headerSymbolName)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(statusTint)
                .frame(width: 26, height: 26)
                .background(statusTint.opacity(0.14), in: RoundedRectangle(cornerRadius: 7, style: .continuous))

            Text(l10n.string("app.name"))
                .font(.headline)

            HStack(spacing: 4) {
                Circle()
                    .fill(statusTint)
                    .frame(width: 6, height: 6)
                Text(bridge.statusLabel)
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(statusTint)
                    .lineLimit(1)
            }
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(statusTint.opacity(0.12), in: Capsule())

            Spacer(minLength: 4)

            Button {
                withAnimation(.easeInOut(duration: 0.16)) {
                    showQuickGuide.toggle()
                }
                if !showQuickGuide {
                    UserDefaults.standard.set(true, forKey: Self.quickGuideDismissedKey)
                }
            } label: {
                Image(systemName: showQuickGuide ? "questionmark.circle.fill" : "questionmark.circle")
                    .font(.system(size: 14))
                    .foregroundStyle(showQuickGuide ? Color.accentColor : Color.secondary)
            }
            .buttonStyle(.borderless)
            .help(l10n.string("guide.toggle_help"))
            .accessibilityLabel(l10n.string("guide.toggle_help"))

            Menu {
                ForEach(AppLanguage.allCases) { option in
                    Button {
                        l10n.language = option
                    } label: {
                        HStack {
                            Text(l10n.displayName(for: option))
                            if l10n.language == option {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
            } label: {
                HStack(spacing: 3) {
                    Image(systemName: "globe")
                        .font(.caption2)
                    Text(l10n.shortDisplayName(for: l10n.language))
                        .font(.caption2.weight(.medium))
                }
                .foregroundStyle(.secondary)
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 6, style: .continuous))
            }
            .menuStyle(.borderlessButton)
            .menuIndicator(.hidden)
            .fixedSize()
            .help(l10n.string("language.title"))
            .accessibilityLabel(l10n.string("language.title"))
        }
    }

    // MARK: - Error & Safety Cards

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

    private var nonBlackHoleWarningCard: some View {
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
            Spacer(minLength: 0)
        }
        .padding(9)
        .background(Color.orange.opacity(0.11), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .stroke(Color.orange.opacity(0.32), lineWidth: 1)
        )
    }

    // MARK: - 3-Step Quick Guide

    private var quickGuideCard: some View {
        VStack(alignment: .leading, spacing: 7) {
            HStack {
                Label(l10n.string("guide.title"), systemImage: "sparkles")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.accentColor)
                Spacer()
                Button(l10n.string("guide.dismiss")) {
                    withAnimation(.easeInOut(duration: 0.16)) {
                        showQuickGuide = false
                    }
                    UserDefaults.standard.set(true, forKey: Self.quickGuideDismissedKey)
                }
                .buttonStyle(.borderless)
                .font(.caption2.weight(.medium))
                .foregroundStyle(.secondary)
            }

            guideStepRow(number: "1", text: l10n.string("guide.step1"))
            guideStepRow(number: "2", text: l10n.string("guide.step2"))
            guideStepRow(number: "3", text: l10n.string("guide.step3"))
        }
        .padding(10)
        .background(Color.accentColor.opacity(0.08), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .stroke(Color.accentColor.opacity(0.22), lineWidth: 1)
        )
    }

    private func guideStepRow(number: String, text: String) -> some View {
        HStack(alignment: .top, spacing: 7) {
            Text(number)
                .font(.system(size: 10, weight: .bold))
                .foregroundStyle(Color.accentColor)
                .frame(width: 16, height: 16)
                .background(Color.accentColor.opacity(0.15), in: Circle())
                .padding(.top, 1)

            markdownText(text)
                .font(.caption)
                .foregroundStyle(.primary.opacity(0.88))
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: - Hero Mic Card

    private var heroMicCard: some View {
        VStack(alignment: .leading, spacing: 11) {
            HStack(spacing: 6) {
                Circle()
                    .fill(statusTint)
                    .frame(width: 7, height: 7)
                Text(heroSubtitleText)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(bridge.isConnected ? .primary : .secondary)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
            }

            AudioLevelMeterView(
                rms: bridge.smoothedRms,
                peak: bridge.heldPeak,
                isMuted: bridge.isMuted,
                isConnected: bridge.isConnected
            )

            Button {
                bridge.toggleMute()
            } label: {
                Label(
                    bridge.isMuted ? l10n.string("audio.unmute") : l10n.string("audio.mute"),
                    systemImage: bridge.isMuted ? "mic.slash.fill" : "mic.fill"
                )
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(bridge.isMuted ? .orange : .accentColor)
            .controlSize(.regular)

            VStack(alignment: .leading, spacing: 3) {
                HStack {
                    Text(l10n.string("audio.volume"))
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                    Spacer()
                    Text(volumePercentText)
                        .font(.caption.monospacedDigit().weight(.medium))
                        .foregroundStyle(.secondary)
                    if abs(bridge.gain - 1.0) > 0.01 {
                        Button(l10n.string("audio.volume_reset")) {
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
        .padding(12)
        .background(Color.primary.opacity(0.045), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    // MARK: - Quick Action Bar

    private var quickActionBar: some View {
        HStack(spacing: 8) {
            Button {
                openMacSoundSettings()
            } label: {
                Label(l10n.string("action.open_sound_settings"), systemImage: "speaker.wave.2.fill")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .controlSize(.regular)

            Button {
                bridge.toggleListening()
            } label: {
                Label(
                    bridge.isRunning ? l10n.string("action.stop_listening") : l10n.string("action.start_listening"),
                    systemImage: bridge.isRunning ? "pause.circle.fill" : "play.circle.fill"
                )
            }
            .buttonStyle(.bordered)
            .tint(bridge.isRunning ? nil : .accentColor)
            .controlSize(.regular)
        }
    }

    // MARK: - Collapsible Advanced & Details

    private var advancedDisclosureSection: some View {
        DisclosureGroup(isExpanded: $isAdvancedExpanded) {
            VStack(alignment: .leading, spacing: 10) {
                // Output Device Picker
                VStack(alignment: .leading, spacing: 5) {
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
                    .controlSize(.small)
                }

                Divider()

                // Direct Connection Address (IP:Port) + Copy
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text(l10n.string("connection.direct_address"))
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        Spacer()
                        if bridge.isRunning {
                            HStack(spacing: 4) {
                                Circle()
                                    .fill(bridge.bonjourPublished ? Color.green : Color.orange)
                                    .frame(width: 5, height: 5)
                                Text(bridge.bonjourPublished ? l10n.string("discovery.ready") : l10n.string("discovery.starting"))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }

                    HStack(spacing: 6) {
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
                                        .font(.caption2)
                                    Text(copiedEndpoint ? l10n.string("common.copied") : l10n.string("common.copy"))
                                        .font(.caption2)
                                }
                            }
                            .buttonStyle(.borderless)
                            .help(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                            .accessibilityLabel(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                        }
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
            .padding(.top, 8)
        } label: {
            Text(l10n.string("advanced.title"))
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(Color.primary.opacity(0.035), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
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

    // MARK: - Footer

    private var footerSection: some View {
        HStack {
            Spacer()
            Button(l10n.string("action.quit")) {
                onQuit()
            }
            .keyboardShortcut("q", modifiers: .command)
            .controlSize(.regular)
        }
    }

    // MARK: - Helpers

    private func openMacSoundSettings() {
        let primary = URL(string: "x-apple.systempreferences:com.apple.Sound-Settings.extension")
        let fallback = URL(string: "x-apple.systempreferences:com.apple.preference.sound")
        if let primary, NSWorkspace.shared.open(primary) {
            return
        }
        if let fallback {
            NSWorkspace.shared.open(fallback)
        }
    }

    private func markdownText(_ source: String) -> Text {
        if let attributed = try? AttributedString(markdown: source) {
            return Text(attributed)
        }
        return Text(source)
    }

    private func copyToPasteboard(_ text: String) {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
    }
}
