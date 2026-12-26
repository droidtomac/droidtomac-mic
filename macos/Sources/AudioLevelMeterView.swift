import SwiftUI

struct AudioLevelMeterView: View {
    let rms: Float
    let peak: Float
    let rmsDbfs: Float
    let isMuted: Bool
    let isConnected: Bool

    @ObservedObject private var l10n = LocalizationManager.shared

    private static let minDb: Float = -60.0
    private static let maxDb: Float = 0.0

    private var normalizedRms: CGFloat {
        guard isConnected, !isMuted else { return 0 }
        return Self.linearToMeterPosition(rms)
    }

    private var normalizedPeak: CGFloat {
        guard isConnected, !isMuted else { return 0 }
        return Self.linearToMeterPosition(peak)
    }

    private var formattedDb: String {
        if isMuted {
            return l10n.string("audio.level_muted")
        }
        guard isConnected, rms > 0.0002 else {
            return l10n.string("audio.level_silence")
        }
        let clamped = max(Self.minDb, min(Self.maxDb, rmsDbfs))
        return String(format: "%.1f dB", clamped)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Label(l10n.string("audio.input_level"), systemImage: isMuted ? "waveform.slash" : "waveform")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Text(formattedDb)
                    .font(.caption.monospacedDigit().weight(.medium))
                    .foregroundStyle(isMuted ? .orange : (normalizedPeak > 0.9 ? .red : .secondary))
            }

            GeometryReader { geo in
                let width = max(geo.size.width, 1)
                let rmsWidth = width * normalizedRms
                let peakX = min(max(width * normalizedPeak - 1.5, 0), max(width - 3, 0))

                ZStack(alignment: .leading) {
                    RoundedRectangle(cornerRadius: 4, style: .continuous)
                        .fill(Color.primary.opacity(0.08))

                    // Subtle dB tick marks (-36, -18, -6 dBFS)
                    HStack(spacing: 0) {
                        Spacer()
                        Rectangle().fill(Color.primary.opacity(0.08)).frame(width: 1)
                        Spacer()
                        Rectangle().fill(Color.primary.opacity(0.08)).frame(width: 1)
                        Spacer()
                        Rectangle().fill(Color.primary.opacity(0.10)).frame(width: 1)
                        Spacer().frame(width: width * 0.12)
                    }

                    // Active RMS fill bar
                    RoundedRectangle(cornerRadius: 4, style: .continuous)
                        .fill(
                            LinearGradient(
                                stops: [
                                    .init(color: .green, location: 0.0),
                                    .init(color: .green, location: 0.65),
                                    .init(color: .yellow, location: 0.85),
                                    .init(color: .red, location: 1.0),
                                ],
                                startPoint: .leading,
                                endPoint: .trailing
                            )
                        )
                        .frame(width: width)
                        .mask(
                            HStack(spacing: 0) {
                                RoundedRectangle(cornerRadius: 4, style: .continuous)
                                    .frame(width: max(rmsWidth, 0))
                                Spacer(minLength: 0)
                            }
                        )
                        .opacity(isMuted ? 0.25 : 1.0)
                        .animation(.linear(duration: 0.04), value: normalizedRms)

                    // Peak-hold indicator tick
                    if normalizedPeak > 0.015 {
                        RoundedRectangle(cornerRadius: 1, style: .continuous)
                            .fill(normalizedPeak > 0.9 ? Color.red : Color.primary.opacity(0.85))
                            .frame(width: 2.5, height: geo.size.height)
                            .offset(x: peakX)
                            .animation(.linear(duration: 0.04), value: normalizedPeak)
                    }
                }
            }
            .frame(height: 10)
        }
    }

    private static func linearToMeterPosition(_ linear: Float) -> CGFloat {
        guard linear > 0.0001 else { return 0 }
        let db = 20.0 * log10(linear)
        let clamped = max(minDb, min(maxDb, db))
        return CGFloat((clamped - minDb) / (maxDb - minDb))
    }
}
