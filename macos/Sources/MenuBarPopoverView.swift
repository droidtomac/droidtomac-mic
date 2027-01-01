import AppKit
import SwiftUI

struct MenuBarPopoverView: View {
    @ObservedObject var bridge: DroidToMacBridge
    @ObservedObject var inputMonitor: SystemAudioInputMonitor
    @ObservedObject var l10n: LocalizationManager = .shared
    let onQuit: () -> Void

    @State private var isDetailsExpanded = false
    @State private var copiedEndpoint = false
    @State private var copiedBrewCommand = false
    @State private var refreshSpinDegrees = 0.0

    // Concept C: Obsidian Monochrome tokens
    private let obsidianSurface = Color(red: 0x0F / 255.0, green: 0x0F / 255.0, blue: 0x0F / 255.0)
    private let elevatedSurface = Color(red: 0x1E / 255.0, green: 0x1E / 255.0, blue: 0x22 / 255.0)
    private let inkPrimary = Color(red: 0xFA / 255.0, green: 0xFA / 255.0, blue: 0xFA / 255.0)
    private let inkSecondary = Color(red: 0xA1 / 255.0, green: 0xA1 / 255.0, blue: 0xAA / 255.0)
    private let inkTertiary = Color(red: 0x71 / 255.0, green: 0x71 / 255.0, blue: 0x7A / 255.0)
    private let inkOnLight = Color(red: 0x09 / 255.0, green: 0x09 / 255.0, blue: 0x09 / 255.0)
    private let hairlineColor = Color.white.opacity(0.10)
    private let liveRed = Color(red: 0xEF / 255.0, green: 0x44 / 255.0, blue: 0x44 / 255.0)
    private let readyGreen = Color(red: 0x22 / 255.0, green: 0xC5 / 255.0, blue: 0x5E / 255.0)
    private let warningAmber = Color(red: 0xF5 / 255.0, green: 0x9E / 255.0, blue: 0x0B / 255.0)
    private let errorCoral = Color(red: 0xFF / 255.0, green: 0x45 / 255.0, blue: 0x3A / 255.0)
    private let pairingAccent = Color(red: 0x38 / 255.0, green: 0xBD / 255.0, blue: 0xF8 / 255.0)

    private var isSetupReady: Bool {
        !bridge.isBlackHoleMissing
            && bridge.hasBlackHoleDevice
            && inputMonitor.isDefaultInputBlackHole
            && bridge.isRunning
    }

    private var shouldShowInputSwitchCue: Bool {
        !bridge.isBlackHoleMissing
            && bridge.hasBlackHoleDevice
            && bridge.isRunning
            && !inputMonitor.isDefaultInputBlackHole
    }

    private var shouldShowLocalNetworkWarning: Bool {
        bridge.isRunning
            && !bridge.bonjourPublished
            && bridge.bonjourError != nil
    }

    private var headlineText: String {
        if bridge.isBlackHoleMissing || bridge.stats.state == .error {
            return l10n.string("status.error")
        }
        if bridge.isRunning && bridge.isMuted {
            return l10n.string("status.muted")
        }
        switch bridge.stats.state {
        case .connected:
            return l10n.string("status.connected")
        case .listening:
            return l10n.string("status.listening")
        case .idle:
            return l10n.string("status.stopped")
        case .error:
            return l10n.string("status.error")
        }
    }

    private var peerLineText: String {
        let device = bridge.activeDeviceDisplayName
        if bridge.isConnected {
            let peer = bridge.connectedPeerDisplay
            return peer.isEmpty ? device : "\(peer) · \(device)"
        }
        return device
    }

    private var volumePercentText: String {
        "\(Int((bridge.gain * 100.0).rounded()))%"
    }

    private var isGainModified: Bool {
        abs(bridge.gain - 1.0) > 0.01
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            headerSection

            if let pendingPin = bridge.pendingPairPin {
                pendingPairPinSection(pendingPin)
            }

            AudioLevelMeterView(
                rms: bridge.smoothedRms,
                peak: bridge.heldPeak,
                phase: bridge.meterPhase,
                isMuted: bridge.isMuted,
                isConnected: bridge.isConnected
            )
            .padding(.vertical, 2)

            if bridge.isBlackHoleMissing {
                hairline
                blackHoleMissingSection
            } else if let error = bridge.errorMessage, !error.isEmpty {
                hairline
                genericErrorSection(message: error)
            } else if shouldShowLocalNetworkWarning {
                hairline
                localNetworkPermissionWarningSection
            } else if shouldShowInputSwitchCue {
                defaultInputSwitchCueSection
            }

            if bridge.isNonBlackHoleSelected {
                hairline
                nonBlackHoleWarningSection
            }

            hairline

            volumeAndMuteSection

            hairline

            footerSection

            // Strictly below footer so expanding Details grows only downward
            // and never shifts the header, equalizer, volume controls, or footer.
            if isDetailsExpanded {
                hairline
                detailsDrawerSection
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 16)
        .frame(width: 296, alignment: .top)
        .fixedSize(horizontal: true, vertical: true)
        .animation(nil, value: isDetailsExpanded)
        .animation(nil, value: bridge.pendingPairPin != nil)
        .animation(nil, value: bridge.trustedDevices.count)
        .animation(nil, value: bridge.isBlackHoleMissing)
        .animation(nil, value: bridge.isNonBlackHoleSelected)
        .animation(nil, value: bridge.errorMessage)
        .animation(nil, value: bridge.bonjourError)
        .animation(nil, value: bridge.isRunning)
        .animation(nil, value: shouldShowInputSwitchCue)
        // Pin content strictly to the top edge even during the transient layout
        // pass before NSPopover updates NSHostingView's bounds height (both when
        // expanding where boundsH < idealH and collapsing where boundsH > idealH).
        // Without minHeight: 0 + maxHeight: .infinity, NSHostingView centers the
        // fixed-size VStack vertically by (boundsH - idealH) / 2, making controls jump.
        .frame(minWidth: 296, maxWidth: 296, minHeight: 0, maxHeight: .infinity, alignment: .top)
        .background(obsidianSurface)
        .preferredColorScheme(.dark)
    }

    // MARK: - Hairline

    private var hairline: some View {
        Rectangle()
            .fill(hairlineColor)
            .frame(height: 1)
    }

    // MARK: - Top Editorial Header (Generous Unclipped Live Dot & Fixed Slot)

    private var headerSection: some View {
        HStack(alignment: .top, spacing: 8) {
            VStack(alignment: .leading, spacing: 3) {
                Text(headlineText)
                    .font(.system(size: 20, weight: .bold))
                    .tracking(-0.5)
                    .foregroundStyle(inkPrimary)
                    .lineLimit(1)
                    .frame(height: 24, alignment: .leading)

                Text(peerLineText)
                    .font(.system(size: 12, weight: .regular))
                    .foregroundStyle(inkSecondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .frame(height: 16, alignment: .leading)
            }

            Spacer(minLength: 4)

            HStack(spacing: 6) {
                HStack(spacing: 5) {
                    ZStack {
                        if bridge.isConnected && !bridge.isMuted {
                            Circle()
                                .fill(
                                    RadialGradient(
                                        colors: [liveRed.opacity(0.45), liveRed.opacity(0.0)],
                                        center: .center,
                                        startRadius: 2,
                                        endRadius: 8
                                    )
                                )
                                .frame(width: 16, height: 16)
                        }
                        Circle()
                            .fill(
                                bridge.isConnected
                                    ? (bridge.isMuted ? inkSecondary : liveRed)
                                    : readyGreen
                            )
                            .frame(width: 7, height: 7)
                    }
                    .frame(width: 16, height: 16)

                    if bridge.isConnected {
                        Text(bridge.formattedSessionDuration)
                            .font(.system(size: 12, weight: .medium).monospacedDigit())
                            .foregroundStyle(bridge.isMuted ? inkSecondary : inkPrimary)
                            .fixedSize(horizontal: true, vertical: false)
                    }
                }
                .frame(minWidth: 68, minHeight: 26, alignment: .trailing)
                .opacity((bridge.isConnected || isSetupReady) ? 1 : 0)
                .accessibilityHidden(!(bridge.isConnected || isSetupReady))

                Button {
                    toggleDetails()
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(isDetailsExpanded ? inkPrimary : inkSecondary)
                        .frame(width: 28, height: 28)
                        .background(
                            isDetailsExpanded ? elevatedSurface : Color.clear,
                            in: Circle()
                        )
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .circle))
                .help(l10n.string("action.details"))
                .accessibilityLabel(l10n.string("action.details"))
            }
        }
        .frame(height: 44, alignment: .top)
    }

    // MARK: - 4-Digit Pairing PIN (Minimal Concept C Surface)

    private func pendingPairPinSection(_ pending: PendingPairPin) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(l10n.string("pairing.code_title"))
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                        .lineLimit(1)

                    Text(pending.displayName)
                        .font(.system(size: 11, weight: .regular))
                        .foregroundStyle(inkSecondary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }

                Spacer(minLength: 4)

                Button {
                    bridge.cancelPendingPair()
                } label: {
                    Text(l10n.string("pairing.cancel"))
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(inkSecondary)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(6)))
                .padding(.trailing, -8)
            }

            Text(pending.spacedPinCode)
                .font(.system(size: 30, weight: .bold, design: .monospaced).monospacedDigit())
                .tracking(2.0)
                .foregroundStyle(pairingAccent)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 4)
                .textSelection(.enabled)
                .accessibilityLabel(pending.pinCode)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 11)
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(elevatedSurface)
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.08), lineWidth: 1)
                )
        )
    }

    // MARK: - Inline Safety Banners (Zero Card Boxes)

    private var blackHoleMissingSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 7) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.system(size: 12))
                    .foregroundStyle(errorCoral)
                    .padding(.top, 1)
                VStack(alignment: .leading, spacing: 3) {
                    Text(l10n.string("blackhole.missing.title"))
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                    Text(l10n.string("blackhole.missing.description"))
                        .font(.system(size: 11))
                        .foregroundStyle(inkSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            HStack(spacing: 8) {
                if let url = URL(string: "https://existential.audio/blackhole/") {
                    Link(destination: url) {
                        Text(l10n.string("blackhole.download"))
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(inkOnLight)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 5)
                            .background(inkPrimary, in: Capsule())
                    }
                    .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
                }

                Button {
                    bridge.retryBlackHoleAndStart()
                } label: {
                    Text(l10n.string("common.retry"))
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(inkPrimary)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(elevatedSurface, in: Capsule())
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
            }

            HStack(spacing: 6) {
                Text("brew install blackhole-2ch")
                    .font(.system(size: 10, design: .monospaced))
                    .foregroundStyle(inkTertiary)
                    .lineLimit(1)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(elevatedSurface, in: RoundedRectangle(cornerRadius: 6, style: .continuous))

                Button {
                    copyToPasteboard("brew install blackhole-2ch")
                    copiedBrewCommand = true
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                        copiedBrewCommand = false
                    }
                } label: {
                    Text(copiedBrewCommand ? l10n.string("common.copied") : l10n.string("common.copy"))
                        .font(.system(size: 10.5, weight: .medium))
                        .foregroundStyle(inkSecondary)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(elevatedSurface, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(6)))
            }
        }
    }

    private var localNetworkPermissionWarningSection: some View {
        HStack(alignment: .top, spacing: 7) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 12))
                .foregroundStyle(warningAmber)
                .padding(.top, 1)
            VStack(alignment: .leading, spacing: 5) {
                Text(l10n.string("local_network.blocked.title"))
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(inkPrimary)
                Text(l10n.string("local_network.blocked.detail"))
                    .font(.system(size: 11))
                    .foregroundStyle(inkSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button {
                    openLocalNetworkSettings()
                } label: {
                    Text(l10n.string("local_network.open_settings"))
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(inkOnLight)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(warningAmber, in: Capsule())
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
            }
            Spacer(minLength: 0)
        }
    }

    private func genericErrorSection(message: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "exclamationmark.circle.fill")
                .font(.system(size: 12))
                .foregroundStyle(errorCoral)
                .padding(.top, 1)
            VStack(alignment: .leading, spacing: 6) {
                Text(message)
                    .font(.system(size: 11.5))
                    .foregroundStyle(inkSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button {
                    bridge.startListening()
                } label: {
                    Text(l10n.string("common.retry"))
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(inkOnLight)
                        .padding(.horizontal, 11)
                        .padding(.vertical, 5)
                        .background(inkPrimary, in: Capsule())
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
            }
            Spacer(minLength: 0)
        }
    }

    private var defaultInputSwitchCueSection: some View {
        HStack(spacing: 8) {
            Circle()
                .fill(warningAmber)
                .frame(width: 6, height: 6)

            Text(l10n.string("setup.input_not_blackhole"))
                .font(.system(size: 11, weight: .medium))
                .foregroundStyle(inkPrimary)
                .lineLimit(1)
                .minimumScaleFactor(0.84)

            Spacer(minLength: 4)

            Button {
                switchDefaultInputOrOpenSettings()
            } label: {
                Text(l10n.string("setup.action_switch_now"))
                    .font(.system(size: 10.5, weight: .semibold))
                    .foregroundStyle(inkOnLight)
                    .lineLimit(1)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(warningAmber, in: Capsule())
            }
            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
            .fixedSize(horizontal: true, vertical: false)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(
            warningAmber.opacity(0.13),
            in: RoundedRectangle(cornerRadius: 10, style: .continuous)
        )
    }

    private var nonBlackHoleWarningSection: some View {
        HStack(alignment: .top, spacing: 7) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 11.5))
                .foregroundStyle(warningAmber)
                .padding(.top, 1)
            VStack(alignment: .leading, spacing: 5) {
                Text(l10n.format("output.non_blackhole_warning_fmt", bridge.selectedDeviceName))
                    .font(.system(size: 11))
                    .foregroundStyle(inkSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                if let bh = bridge.outputDevices.first(where: { $0.isBlackHole }) {
                    Button {
                        bridge.selectOutputDevice(bh.name)
                    } label: {
                        Text(l10n.format("output.switch_to_fmt", bh.name))
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(warningAmber)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3)
                    }
                    .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(6)))
                    .padding(.leading, -7)
                }
            }
            Spacer(minLength: 0)
        }
    }

    // MARK: - Mic Volume + Circular Mute Toggle (Zero Layout Shift on Reset Button)

    private var volumeAndMuteSection: some View {
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(alignment: .center, spacing: 6) {
                    Text(l10n.string("audio.volume"))
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(inkSecondary)

                    Spacer(minLength: 4)

                    // Always occupy layout space to prevent horizontal jump when gain leaves/returns to 100%.
                    Button {
                        bridge.setGain(1.0)
                    } label: {
                        Text(l10n.string("audio.volume_reset"))
                            .font(.system(size: 10.5, weight: .medium))
                            .foregroundStyle(inkTertiary)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3)
                    }
                    .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
                    .opacity(isGainModified ? 1 : 0)
                    .allowsHitTesting(isGainModified)
                    .accessibilityHidden(!isGainModified)

                    Text(volumePercentText)
                        .font(.system(size: 12, weight: .semibold).monospacedDigit())
                        .foregroundStyle(inkPrimary)
                        .frame(width: 38, alignment: .trailing)
                }

                MonochromeVolumeSlider(
                    value: Binding(
                        get: { bridge.gain },
                        set: { bridge.setGain($0) }
                    ),
                    range: 0.0...2.0,
                    onReset: { bridge.setGain(1.0) }
                )
            }

            Button {
                bridge.toggleMute()
            } label: {
                Image(systemName: bridge.isMuted ? "mic.slash.fill" : "mic.fill")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(bridge.isMuted ? inkOnLight : inkPrimary)
                    .frame(width: 36, height: 36)
                    .background(
                        bridge.isMuted ? inkPrimary : elevatedSurface,
                        in: Circle()
                    )
            }
            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .circle))
            .help(bridge.isMuted ? l10n.string("audio.unmute") : l10n.string("audio.mute"))
            .accessibilityLabel(bridge.isMuted ? l10n.string("audio.unmute") : l10n.string("audio.mute"))
        }
    }

    // MARK: - Clean Footer Row (Anchored Above Details Drawer, Unclipped Hover Pills)

    private var footerSection: some View {
        HStack(spacing: 4) {
            Button {
                openMacSoundSettings()
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "speaker.wave.2")
                        .font(.system(size: 11.5, weight: .medium))
                    Text(l10n.string("action.open_sound_settings"))
                        .font(.system(size: 12, weight: .medium))
                        .lineLimit(1)
                }
                .foregroundStyle(inkPrimary)
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
            }
            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(7)))
            .padding(.leading, -8)

            Spacer(minLength: 4)

            Button {
                toggleDetails()
            } label: {
                Text(l10n.string("action.details"))
                    .font(.system(size: 12, weight: .medium))
                    .lineLimit(1)
                    .foregroundStyle(isDetailsExpanded ? inkPrimary : inkSecondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 5)
            }
            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(7)))

            Text("·")
                .font(.system(size: 12))
                .foregroundStyle(inkTertiary)

            Button {
                onQuit()
            } label: {
                Text(l10n.string("action.quit"))
                    .font(.system(size: 12, weight: .medium))
                    .lineLimit(1)
                    .foregroundStyle(inkSecondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 5)
            }
            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(7)))
            .padding(.trailing, -8)
            .keyboardShortcut("q", modifiers: .command)
        }
    }

    // MARK: - Inline Details Drawer (Expands Strictly Downward Below Footer)

    private var detailsDrawerSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            // Setup Status 3-Row Checklist (pure typography + 6pt status dots, zero card border)
            setupChecklistSection

            // Trusted Devices
            trustedDevicesSection

            // Output Device Picker
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(l10n.string("output.device_title"))
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(inkTertiary)
                    Spacer()
                    Button {
                        withAnimation(.easeOut(duration: 0.32)) {
                            refreshSpinDegrees += 360.0
                        }
                        bridge.refreshOutputDevices(preserveExplicitSelection: true)
                    } label: {
                        Image(systemName: "arrow.clockwise")
                            .font(.system(size: 11, weight: .medium))
                            .foregroundStyle(inkSecondary)
                            .rotationEffect(.degrees(refreshSpinDegrees))
                            .frame(width: 26, height: 26)
                    }
                    .buttonStyle(ObsidianPressButtonStyle(hoverShape: .circle))
                    .padding(.trailing, -5)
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
                            .tag(DroidToMacBridge.blackHoleDefaultSelection)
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

            // Language Picker
            HStack {
                Text(l10n.string("language.title"))
                    .font(.system(size: 11, weight: .medium))
                    .foregroundStyle(inkTertiary)

                Spacer()

                HStack(spacing: 4) {
                    ForEach(AppLanguage.allCases) { option in
                        let selected = l10n.language == option
                        Button {
                            l10n.language = option
                        } label: {
                            Text(l10n.displayName(for: option))
                                .font(.system(size: 11, weight: selected ? .semibold : .medium))
                                .foregroundStyle(selected ? inkOnLight : inkSecondary)
                                .padding(.horizontal, 9)
                                .padding(.vertical, 4)
                                .background(
                                    selected ? inkPrimary : elevatedSurface,
                                    in: Capsule()
                                )
                        }
                        .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
                    }
                }
            }

            // Local IP:Port + Copy
            VStack(alignment: .leading, spacing: 5) {
                HStack {
                    Text(l10n.string("connection.direct_address"))
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(inkTertiary)
                    Spacer()
                    if bridge.isRunning {
                        HStack(spacing: 4) {
                            Circle()
                                .fill(
                                    bridge.bonjourPublished
                                        ? Color(red: 0x2D / 255.0, green: 0xD4 / 255.0, blue: 0xBF / 255.0)
                                        : (bridge.bonjourError != nil ? errorCoral : warningAmber)
                                )
                                .frame(width: 5, height: 5)
                            Text(
                                bridge.bonjourPublished
                                    ? l10n.string("discovery.ready")
                                    : (bridge.bonjourError != nil
                                        ? l10n.string("discovery.blocked")
                                        : l10n.string("discovery.starting"))
                            )
                            .font(.system(size: 10.5))
                            .foregroundStyle(bridge.bonjourError != nil ? warningAmber : inkTertiary)
                        }
                    }
                }

                HStack(spacing: 6) {
                    Text(bridge.listeningEndpoint)
                        .font(.system(size: 12, weight: .medium).monospacedDigit())
                        .foregroundStyle(inkPrimary)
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
                                    .font(.system(size: 10.5))
                                Text(copiedEndpoint ? l10n.string("common.copied") : l10n.string("common.copy"))
                                    .font(.system(size: 11, weight: .medium))
                            }
                            .foregroundStyle(copiedEndpoint ? inkPrimary : inkSecondary)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3)
                        }
                        .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(6)))
                        .padding(.trailing, -7)
                        .help(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                        .accessibilityLabel(copiedEndpoint ? l10n.string("common.copied") : l10n.string("connection.copy_endpoint_help"))
                    }
                }
            }

            // Pause / Resume Listening
            HStack {
                Text(l10n.string("receiver.title"))
                    .font(.system(size: 11, weight: .medium))
                    .foregroundStyle(inkTertiary)
                Spacer()
                Button {
                    bridge.toggleListening()
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: bridge.isRunning ? "pause.fill" : "play.fill")
                            .font(.system(size: 10))
                        Text(bridge.isRunning ? l10n.string("action.stop_listening") : l10n.string("action.start_listening"))
                            .font(.system(size: 11, weight: .semibold))
                    }
                    .foregroundStyle(bridge.isRunning ? inkPrimary : inkOnLight)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(
                        bridge.isRunning ? elevatedSurface : inkPrimary,
                        in: Capsule()
                    )
                }
                .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
            }

            // Telemetry
            if bridge.isRunning {
                HStack(spacing: 0) {
                    telemetryMetric(
                        title: l10n.string("telemetry.packets"),
                        value: "\(bridge.stats.packetsReceived)",
                        detail: l10n.format("telemetry.packets_lost_fmt", bridge.stats.packetsLost),
                        detailColor: bridge.stats.packetsLost > 0 ? warningAmber : inkTertiary
                    )
                    Spacer()
                    telemetryMetric(
                        title: l10n.string("telemetry.jitter"),
                        value: String(format: "%.1f ms", bridge.stats.jitterMs),
                        detail: bridge.stats.driftPpm != 0
                            ? l10n.format("telemetry.drift_ppm_fmt", bridge.stats.driftPpm)
                            : l10n.string("telemetry.steady"),
                        detailColor: inkTertiary
                    )
                    Spacer()
                    telemetryMetric(
                        title: l10n.string("telemetry.buffer"),
                        value: String(format: "%.1f ms", bridge.stats.bufferMs),
                        detail: bridge.stats.targetBufferMs > 0
                            ? l10n.format("telemetry.target_ms_fmt", bridge.stats.targetBufferMs)
                            : (bridge.stats.outputSampleRate > 0
                                ? l10n.format("telemetry.sample_rate_khz_fmt", bridge.stats.outputSampleRate / 1000)
                                : "—"),
                        detailColor: inkTertiary
                    )
                }
                .padding(.top, 2)
            }
        }
    }

    private var setupChecklistSection: some View {
        let blackHoleOk = !bridge.isBlackHoleMissing && bridge.hasBlackHoleDevice
        let inputOk = inputMonitor.isDefaultInputBlackHole
        let receiverOk = bridge.isRunning
        let inputValueText: String = {
            if inputOk {
                return inputMonitor.currentDefaultInputName.isEmpty
                    ? "BlackHole 2ch"
                    : inputMonitor.currentDefaultInputName
            }
            return inputMonitor.currentDefaultInputName.isEmpty
                ? l10n.string("setup.state_unknown_device")
                : inputMonitor.currentDefaultInputName
        }()

        return VStack(alignment: .leading, spacing: 6) {
            Text(l10n.string("setup.status_title"))
                .font(.system(size: 11, weight: .medium))
                .foregroundStyle(inkTertiary)

            VStack(alignment: .leading, spacing: 5) {
                setupChecklistRow(
                    label: l10n.string("setup.check_blackhole"),
                    statusText: blackHoleOk
                        ? l10n.string("setup.state_installed")
                        : l10n.string("setup.state_missing"),
                    isOk: blackHoleOk
                )

                HStack(spacing: 6) {
                    Circle()
                        .fill(inputOk ? readyGreen : warningAmber)
                        .frame(width: 6, height: 6)

                    Text(l10n.string("setup.check_default_input"))
                        .font(.system(size: 11.5))
                        .foregroundStyle(inkSecondary)
                        .lineLimit(1)

                    Spacer(minLength: 4)

                    Text(inputValueText)
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(inputOk ? inkPrimary : warningAmber)
                        .lineLimit(1)
                        .truncationMode(.tail)

                    if !inputOk && blackHoleOk {
                        Button {
                            switchDefaultInputOrOpenSettings()
                        } label: {
                            Text(l10n.string("setup.action_switch_inline"))
                                .font(.system(size: 10.5, weight: .semibold))
                                .foregroundStyle(warningAmber)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(warningAmber.opacity(0.14), in: Capsule())
                        }
                        .buttonStyle(ObsidianPressButtonStyle(hoverShape: .capsule))
                        .fixedSize(horizontal: true, vertical: false)
                    }
                }

                setupChecklistRow(
                    label: l10n.string("setup.check_receiver"),
                    statusText: receiverOk
                        ? l10n.string("setup.state_active")
                        : l10n.string("setup.state_paused"),
                    isOk: receiverOk
                )
            }
        }
    }

    private var trustedDevicesSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(l10n.string("pairing.trusted_devices_title"))
                    .font(.system(size: 11, weight: .medium))
                    .foregroundStyle(inkTertiary)
                Spacer()
                if bridge.trustedDevices.isEmpty {
                    Text(l10n.string("pairing.trusted_devices_empty"))
                        .font(.system(size: 11))
                        .foregroundStyle(inkTertiary)
                }
            }

            if !bridge.trustedDevices.isEmpty {
                VStack(alignment: .leading, spacing: 5) {
                    ForEach(bridge.trustedDevices) { device in
                        HStack(spacing: 6) {
                            Image(systemName: "checkmark")
                                .font(.system(size: 9.5, weight: .semibold))
                                .foregroundStyle(readyGreen)
                                .frame(width: 10)

                            Text(device.displayName)
                                .font(.system(size: 11.5, weight: .medium))
                                .foregroundStyle(inkPrimary)
                                .lineLimit(1)
                                .truncationMode(.tail)

                            Spacer(minLength: 6)

                            Button {
                                bridge.removeTrustedDevice(clientIdHex: device.clientIdHex)
                            } label: {
                                Text(l10n.string("pairing.remove_device"))
                                    .font(.system(size: 10.5, weight: .medium))
                                    .foregroundStyle(errorCoral.opacity(0.9))
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                            }
                            .buttonStyle(ObsidianPressButtonStyle(hoverShape: .roundedRect(5)))
                            .padding(.trailing, -6)
                            .fixedSize(horizontal: true, vertical: false)
                        }
                    }
                }
            }
        }
    }

    private func setupChecklistRow(
        label: String,
        statusText: String,
        isOk: Bool
    ) -> some View {
        HStack(spacing: 6) {
            Circle()
                .fill(isOk ? readyGreen : warningAmber)
                .frame(width: 6, height: 6)

            Text(label)
                .font(.system(size: 11.5))
                .foregroundStyle(inkSecondary)
                .lineLimit(1)

            Spacer(minLength: 6)

            Text(statusText)
                .font(.system(size: 11.5, weight: .medium))
                .foregroundStyle(isOk ? inkPrimary : warningAmber)
                .lineLimit(1)
                .truncationMode(.tail)
        }
    }

    private func telemetryMetric(
        title: String,
        value: String,
        detail: String,
        detailColor: Color
    ) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.system(size: 10.5))
                .foregroundStyle(inkTertiary)
            Text(value)
                .font(.system(size: 12, weight: .semibold).monospacedDigit())
                .foregroundStyle(inkPrimary)
            Text(detail)
                .font(.system(size: 10.5).monospacedDigit())
                .foregroundStyle(detailColor)
        }
    }

    // MARK: - Helpers

    private func switchDefaultInputOrOpenSettings() {
        if !inputMonitor.switchDefaultInputToBlackHole() {
            openMacSoundSettings()
        }
    }

    private func toggleDetails() {
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) {
            isDetailsExpanded.toggle()
        }
    }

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

    private func openLocalNetworkSettings() {
        let primary = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork")
        let fallback = URL(string: "x-apple.systempreferences:com.apple.preference.security")
        if let primary, NSWorkspace.shared.open(primary) {
            return
        }
        if let fallback {
            NSWorkspace.shared.open(fallback)
        }
    }

    private func copyToPasteboard(_ text: String) {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
    }
}

// MARK: - Restrained Native Press & Clipped Hover Button Style

private struct ObsidianPressButtonStyle: ButtonStyle {
    enum HoverShape {
        case circle
        case capsule
        case roundedRect(CGFloat)
    }

    let hoverShape: HoverShape

    func makeBody(configuration: Configuration) -> some View {
        ObsidianPressButtonBody(configuration: configuration, hoverShape: hoverShape)
    }

    private struct ObsidianPressButtonBody: View {
        let configuration: Configuration
        let hoverShape: HoverShape

        @State private var isHovering = false

        var body: some View {
            configuration.label
                .background(hoverBackground)
                .contentShape(hitShape)
                .opacity(configuration.isPressed ? 0.80 : 1.0)
                .scaleEffect(configuration.isPressed ? 0.985 : 1.0)
                .onHover { hovering in
                    isHovering = hovering
                }
        }

        private var tintColor: Color {
            if configuration.isPressed {
                return Color.white.opacity(0.11)
            }
            return isHovering ? Color.white.opacity(0.07) : Color.clear
        }

        @ViewBuilder
        private var hoverBackground: some View {
            switch hoverShape {
            case .circle:
                Circle().fill(tintColor)
            case .capsule:
                Capsule().fill(tintColor)
            case .roundedRect(let radius):
                RoundedRectangle(cornerRadius: radius, style: .continuous).fill(tintColor)
            }
        }

        private var hitShape: AnyShape {
            switch hoverShape {
            case .circle:
                return AnyShape(Circle())
            case .capsule:
                return AnyShape(Capsule())
            case .roundedRect(let radius):
                return AnyShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
            }
        }
    }
}

// MARK: - Sleek Monochrome Volume Slider

private struct MonochromeVolumeSlider: View {
    @Binding var value: Double
    let range: ClosedRange<Double>
    let onReset: () -> Void

    private let trackHeight: CGFloat = 4
    private let thumbSize: CGFloat = 14

    private var normalized: CGFloat {
        let span = max(range.upperBound - range.lowerBound, 0.0001)
        let clamped = min(max(value, range.lowerBound), range.upperBound)
        return CGFloat((clamped - range.lowerBound) / span)
    }

    var body: some View {
        GeometryReader { geo in
            let usableWidth = max(geo.size.width - thumbSize, 1)
            let thumbX = usableWidth * normalized

            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.16))
                    .frame(height: trackHeight)

                Capsule()
                    .fill(Color(red: 0xFA / 255.0, green: 0xFA / 255.0, blue: 0xFA / 255.0))
                    .frame(width: thumbX + thumbSize * 0.5, height: trackHeight)

                Circle()
                    .fill(Color(red: 0xFA / 255.0, green: 0xFA / 255.0, blue: 0xFA / 255.0))
                    .frame(width: thumbSize, height: thumbSize)
                    .shadow(color: .black.opacity(0.45), radius: 2, y: 1)
                    .offset(x: thumbX)
            }
            .frame(maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { gesture in
                        let fraction = min(max((gesture.location.x - thumbSize * 0.5) / usableWidth, 0), 1)
                        let raw = range.lowerBound + Double(fraction) * (range.upperBound - range.lowerBound)
                        let stepped = (raw / 0.02).rounded() * 0.02
                        value = min(max(stepped, range.lowerBound), range.upperBound)
                    }
            )
            .onTapGesture(count: 2) {
                onReset()
            }
        }
        .frame(height: 22)
    }
}
