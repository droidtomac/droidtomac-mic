import SwiftUI

struct AudioLevelMeterView: View {
    let rms: Float
    let peak: Float
    let phase: Double
    let isMuted: Bool
    let isConnected: Bool

    private static let barCount = 18

    private static let envelopes: [Double] = (0..<barCount).map { (i: Int) -> Double in
        let u = Double(i) / Double(barCount - 1)
        let centered = (u - 0.5) * 2.0
        let bell = max(cos(centered * Double.pi * 0.44), 0.22)
        let stereoTilt = 1.0 + 0.06 * sin(u * Double.pi * 3.0)
        return min(max(pow(bell, 1.25) * stereoTilt, 0.28), 1.0)
    }

    private static let phasesA: [Double] = (0..<barCount).map { (i: Int) -> Double in
        let a = Double(i) * 0.72
        let b = Double(i % 3) * 0.45
        return a + b
    }

    private static let phasesB: [Double] = (0..<barCount).map { (i: Int) -> Double in
        let a = Double(i) * 1.37
        return a + 1.1
    }

    private static let freqsA: [Double] = (0..<barCount).map { (i: Int) -> Double in
        let b = Double(i % 5) * 0.65
        return 4.2 + b
    }

    private static let freqsB: [Double] = (0..<barCount).map { (i: Int) -> Double in
        let b = Double((barCount - i) % 4) * 0.85
        return 7.4 + b
    }

    // Studio-grade spectrum colors (identical to Android Concept C equalizer)
    private static let mintRGB: (Double, Double, Double) = (0x2D / 255.0, 0xD4 / 255.0, 0xBF / 255.0)
    private static let skyRGB: (Double, Double, Double) = (0x38 / 255.0, 0xBD / 255.0, 0xF8 / 255.0)
    private static let indigoRGB: (Double, Double, Double) = (0x81 / 255.0, 0x8C / 255.0, 0xF8 / 255.0)
    private static let amberColor = Color(red: 0xFB / 255.0, green: 0x92 / 255.0, blue: 0x3C / 255.0)
    private static let coralColor = Color(red: 0xFF / 255.0, green: 0x45 / 255.0, blue: 0x3A / 255.0)

    private static let barGradients: [Gradient] = (0..<barCount).map { (i: Int) -> Gradient in
        let u = Double(i) / Double(barCount - 1)
        let centerBias = 1.0 - abs(u * 2.0 - 1.0)
        let core = lerpColor(mintRGB, skyRGB, t: centerBias * 0.75)
        let mid = lerpColor(skyRGB, indigoRGB, t: centerBias * 0.85)
        return Gradient(stops: [
            .init(color: coralColor, location: 0.00),
            .init(color: amberColor, location: 0.14),
            .init(color: mid, location: 0.30),
            .init(color: core, location: 0.50),
            .init(color: mid, location: 0.70),
            .init(color: amberColor, location: 0.86),
            .init(color: coralColor, location: 1.00),
        ])
    }

    var body: some View {
        Canvas { context, size in
            let w = max(size.width, 1)
            let h = max(size.height, 1)
            // Safe horizontal & vertical inset so outer bars and peak tips never clip canvas bounds.
            let horizontalInset: CGFloat = 2.0
            let verticalInset: CGFloat = 3.0
            let usableWidth = max(w - horizontalInset * 2.0, 1)
            let slotWidth = usableWidth / CGFloat(Self.barCount)
            let barWidth = min(max(slotWidth * 0.44, 3.0), 5.0)
            let radius = barWidth * 0.5
            let minBarHeight: CGFloat = 4.0
            let maxBarHeight = max(h - verticalInset * 2.0, minBarHeight)
            let centerY = h * 0.5

            let activeLive = isConnected && !isMuted
            let perceptualRms = activeLive ? Double(sqrt(max(0, min(1, rms)))) : 0.0
            let perceptualPeak = activeLive ? Double(sqrt(max(0, min(1, peak)))) : 0.0
            let energy = min(max(perceptualRms * 0.82 + perceptualPeak * 0.34, 0.0), 1.05)

            let idleShading = GraphicsContext.Shading.color(
                Color.white.opacity(isMuted ? 0.11 : 0.14)
            )

            for i in 0..<Self.barCount {
                let normalized: Double
                if activeLive {
                    if energy < 0.012 {
                        let breath = 0.05 + 0.025 * sin(phase * 2.1 + Self.phasesA[i])
                        normalized = min(max(breath * Self.envelopes[i], 0.03), 0.10)
                    } else {
                        let waveA = 0.5 + 0.5 * sin(phase * Self.freqsA[i] + Self.phasesA[i])
                        let waveB = 0.5 + 0.5 * sin(phase * Self.freqsB[i] + Self.phasesB[i])
                        let modulation = 0.58 + 0.42 * (waveA * 0.62 + waveB * 0.38)
                        let peakBoost = perceptualPeak > 0.72
                            ? (perceptualPeak - 0.72) * 0.55 * Self.envelopes[i]
                            : 0.0
                        normalized = min(max(energy * Self.envelopes[i] * modulation + peakBoost, 0.04), 1.0)
                    }
                } else {
                    normalized = 0.0
                }

                let barHeight = minBarHeight + (maxBarHeight - minBarHeight) * CGFloat(normalized)
                let centerX = horizontalInset + (CGFloat(i) + 0.5) * slotWidth
                let rect = CGRect(
                    x: centerX - radius,
                    y: centerY - barHeight * 0.5,
                    width: barWidth,
                    height: barHeight
                )
                let path = Path(roundedRect: rect, cornerRadius: radius, style: .continuous)

                if activeLive {
                    let shading = GraphicsContext.Shading.linearGradient(
                        Self.barGradients[i],
                        startPoint: CGPoint(x: centerX, y: verticalInset),
                        endPoint: CGPoint(x: centerX, y: h - verticalInset)
                    )
                    context.fill(path, with: shading)
                } else {
                    context.fill(path, with: idleShading)
                }
            }
        }
        .frame(height: 44)
        .accessibilityLabel("Audio Equalizer")
    }

    private static func lerpColor(
        _ a: (Double, Double, Double),
        _ b: (Double, Double, Double),
        t: Double
    ) -> Color {
        let clamped = min(max(t, 0.0), 1.0)
        return Color(
            red: a.0 + (b.0 - a.0) * clamped,
            green: a.1 + (b.1 - a.1) * clamped,
            blue: a.2 + (b.2 - a.2) * clamped
        )
    }
}
