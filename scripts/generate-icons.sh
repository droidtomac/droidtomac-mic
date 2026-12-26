#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MASTER_PNG="${1:-$ROOT_DIR/assets/AppIcon-1024.png}"
MACOS_ICNS_OUT="$ROOT_DIR/macos/Resources/AppIcon.icns"
ANDROID_RES_DIR="$ROOT_DIR/android/app/src/main/res"

if [[ ! -f "$MASTER_PNG" ]]; then
    echo "ERROR: Master icon not found: $MASTER_PNG" >&2
    exit 1
fi

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/droidmic-icons.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

ICONSET_DIR="$TMP_DIR/AppIcon.iconset"
mkdir -p "$ICONSET_DIR" "$(dirname "$MACOS_ICNS_OUT")"

echo "==> Generating macOS HIG squircle iconset and Android launcher icons from $MASTER_PNG..."

swift - "$MASTER_PNG" "$ICONSET_DIR" "$ANDROID_RES_DIR" <<'SWIFT'
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let args = CommandLine.arguments
guard args.count == 4 else {
    fputs("Usage: swift - <master_png> <iconset_dir> <android_res_dir>\n", stderr)
    exit(1)
}

let masterPath = args[1]
let iconsetDir = args[2]
let androidResDir = args[3]

guard let src = CGImageSourceCreateWithURL(URL(fileURLWithPath: masterPath) as CFURL, nil),
      let masterImage = CGImageSourceCreateImageAtIndex(src, 0, nil) else {
    fputs("ERROR: Failed to load master PNG: \(masterPath)\n", stderr)
    exit(1)
}

let srgbSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

func makeContext(width: Int, height: Int) -> CGContext {
    guard let ctx = CGContext(
        data: nil,
        width: width,
        height: height,
        bitsPerComponent: 8,
        bytesPerRow: width * 4,
        space: srgbSpace,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else {
        fputs("ERROR: Failed to create \(width)x\(height) CGContext\n", stderr)
        exit(1)
    }
    ctx.interpolationQuality = .high
    ctx.setAllowsAntialiasing(true)
    ctx.setShouldAntialias(true)
    return ctx
}

func savePNG(_ image: CGImage, to path: String) {
    let url = URL(fileURLWithPath: path)
    try? FileManager.default.createDirectory(
        at: url.deletingLastPathComponent(),
        withIntermediateDirectories: true
    )
    guard let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil) else {
        fputs("ERROR: Failed to create PNG destination: \(path)\n", stderr)
        exit(1)
    }
    CGImageDestinationAddImage(dest, image, nil)
    if !CGImageDestinationFinalize(dest) {
        fputs("ERROR: Failed to write PNG: \(path)\n", stderr)
        exit(1)
    }
}

func resizeImage(_ image: CGImage, size: Int) -> CGImage {
    let ctx = makeContext(width: size, height: size)
    ctx.draw(image, in: CGRect(x: 0, y: 0, width: size, height: size))
    guard let out = ctx.makeImage() else {
        fputs("ERROR: Failed to resize image to \(size)x\(size)\n", stderr)
        exit(1)
    }
    return out
}

/// Apple continuous rounded rectangle (squircle) matching CALayer.cornerCurve = .continuous.
/// Uses the standard G2-continuous 3-cubic-Bezier corner geometry (corner reach = 1.52866483 * r).
func continuousSquirclePath(in rect: CGRect, cornerRadius: CGFloat) -> CGPath {
    let maxR = min(rect.width, rect.height) / (2.0 * 1.52866483)
    let r = min(cornerRadius, maxR)

    let kReach: CGFloat = 1.52866483 * r
    let kC1: CGFloat = 1.08849323 * r
    let kC2: CGFloat = 0.86840689 * r
    let kP1A: CGFloat = 0.63149399 * r
    let kP1B: CGFloat = 0.07491176 * r
    let kC3A: CGFloat = 0.37282392 * r
    let kC3B: CGFloat = 0.16906013 * r

    let minX = rect.minX
    let maxX = rect.maxX
    let minY = rect.minY
    let maxY = rect.maxY

    let path = CGMutablePath()

    // Start on bottom edge moving right toward bottom-right corner
    path.move(to: CGPoint(x: minX + kReach, y: minY))
    path.addLine(to: CGPoint(x: maxX - kReach, y: minY))

    // Bottom-right corner
    path.addCurve(
        to: CGPoint(x: maxX - kP1A, y: minY + kP1B),
        control1: CGPoint(x: maxX - kC1, y: minY),
        control2: CGPoint(x: maxX - kC2, y: minY)
    )
    path.addCurve(
        to: CGPoint(x: maxX - kP1B, y: minY + kP1A),
        control1: CGPoint(x: maxX - kC3A, y: minY + kC3B),
        control2: CGPoint(x: maxX - kC3B, y: minY + kC3A)
    )
    path.addCurve(
        to: CGPoint(x: maxX, y: minY + kReach),
        control1: CGPoint(x: maxX, y: minY + kC2),
        control2: CGPoint(x: maxX, y: minY + kC1)
    )

    // Right edge up to top-right corner
    path.addLine(to: CGPoint(x: maxX, y: maxY - kReach))

    // Top-right corner
    path.addCurve(
        to: CGPoint(x: maxX - kP1B, y: maxY - kP1A),
        control1: CGPoint(x: maxX, y: maxY - kC1),
        control2: CGPoint(x: maxX, y: maxY - kC2)
    )
    path.addCurve(
        to: CGPoint(x: maxX - kP1A, y: maxY - kP1B),
        control1: CGPoint(x: maxX - kC3B, y: maxY - kC3A),
        control2: CGPoint(x: maxX - kC3A, y: maxY - kC3B)
    )
    path.addCurve(
        to: CGPoint(x: maxX - kReach, y: maxY),
        control1: CGPoint(x: maxX - kC2, y: maxY),
        control2: CGPoint(x: maxX - kC1, y: maxY)
    )

    // Top edge left to top-left corner
    path.addLine(to: CGPoint(x: minX + kReach, y: maxY))

    // Top-left corner
    path.addCurve(
        to: CGPoint(x: minX + kP1A, y: maxY - kP1B),
        control1: CGPoint(x: minX + kC1, y: maxY),
        control2: CGPoint(x: minX + kC2, y: maxY)
    )
    path.addCurve(
        to: CGPoint(x: minX + kP1B, y: maxY - kP1A),
        control1: CGPoint(x: minX + kC3A, y: maxY - kC3B),
        control2: CGPoint(x: minX + kC3B, y: maxY - kC3A)
    )
    path.addCurve(
        to: CGPoint(x: minX, y: maxY - kReach),
        control1: CGPoint(x: minX, y: maxY - kC2),
        control2: CGPoint(x: minX, y: maxY - kC1)
    )

    // Left edge down to bottom-left corner
    path.addLine(to: CGPoint(x: minX, y: minY + kReach))

    // Bottom-left corner
    path.addCurve(
        to: CGPoint(x: minX + kP1B, y: minY + kP1A),
        control1: CGPoint(x: minX, y: minY + kC1),
        control2: CGPoint(x: minX, y: minY + kC2)
    )
    path.addCurve(
        to: CGPoint(x: minX + kP1A, y: minY + kP1B),
        control1: CGPoint(x: minX + kC3B, y: minY + kC3A),
        control2: CGPoint(x: minX + kC3A, y: minY + kC3B)
    )
    path.addCurve(
        to: CGPoint(x: minX + kReach, y: minY),
        control1: CGPoint(x: minX + kC2, y: minY),
        control2: CGPoint(x: minX + kC1, y: minY)
    )

    path.closeSubpath()
    return path
}

// ============================================================================
// 1. macOS HIG 1024x1024 Squircle Master & .iconset
// ============================================================================
func renderMacOSIcon1024(master: CGImage) -> CGImage {
    let canvasSize: CGFloat = 1024
    let plateSize: CGFloat = 824
    let inset: CGFloat = (canvasSize - plateSize) / 2.0 // 100px
    let plateRect = CGRect(x: inset, y: inset, width: plateSize, height: plateSize)
    let squircle = continuousSquirclePath(in: plateRect, cornerRadius: 185.4)

    let ctx = makeContext(width: 1024, height: 1024)

    // Layer 1: Soft downward ambient drop shadow (Big Sur / Sonoma / Sequoia HIG)
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -14),
        blur: 28,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.32])!
    )
    ctx.addPath(squircle)
    ctx.setFillColor(CGColor(colorSpace: srgbSpace, components: [0.059, 0.090, 0.165, 1.0])!)
    ctx.fillPath()
    ctx.restoreGState()

    // Layer 2: Tighter contact shadow directly under the bottom edge
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -3),
        blur: 6,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.22])!
    )
    ctx.addPath(squircle)
    ctx.setFillColor(CGColor(colorSpace: srgbSpace, components: [0.059, 0.090, 0.165, 1.0])!)
    ctx.fillPath()
    ctx.restoreGState()

    // Layer 3: Clipped master artwork inside the 824x824 squircle
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.clip()
    ctx.draw(master, in: plateRect)

    // Layer 4: Delicate inner rim + subtle top specular highlight for dark/light Finder separation
    // Stroke path clipped to interior so half the stroke width (1.5px at 1024) sits crisply inside the edge.
    let innerBorderPath = squircle.copy(strokingWithWidth: 3.0, lineCap: .round, lineJoin: .round, miterLimit: 4)
    ctx.saveGState()
    ctx.addPath(innerBorderPath)
    ctx.clip()
    let borderColors = [
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.30])!, // top highlight
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.12])!, // upper-mid
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.07])!, // lower-mid
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.05])!, // bottom rim
    ] as CFArray
    let borderLocations: [CGFloat] = [0.0, 0.18, 0.65, 1.0]
    if let borderGradient = CGGradient(colorsSpace: srgbSpace, colors: borderColors, locations: borderLocations) {
        ctx.drawLinearGradient(
            borderGradient,
            start: CGPoint(x: canvasSize / 2, y: plateRect.maxY),
            end: CGPoint(x: canvasSize / 2, y: plateRect.minY),
            options: []
        )
    }
    ctx.restoreGState()
    ctx.restoreGState()

    guard let out = ctx.makeImage() else {
        fputs("ERROR: Failed to create macOS 1024 icon image\n", stderr)
        exit(1)
    }
    return out
}

let macMaster = renderMacOSIcon1024(master: masterImage)
let macIconSpecs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

for (filename, px) in macIconSpecs {
    let img = (px == 1024) ? macMaster : resizeImage(macMaster, size: px)
    savePNG(img, to: "\(iconsetDir)/\(filename)")
}

// ============================================================================
// 2. Android Adaptive Icon Foreground (108dp canvas, 72dp visible, 66dp safe zone)
//    & Legacy Mipmap Icons (ic_launcher.png & ic_launcher_round.png)
// ============================================================================
/// Renders a 432x432 (xxxhdpi = 4x 108dp) adaptive icon foreground PNG with transparent outer
/// area so it blends seamlessly over #0F172A without any visible square edge, while keeping
/// the microphone and wave arcs well inside the 66dp/72dp safe zone.
func renderAndroidAdaptiveForeground432(master: CGImage) -> CGImage {
    let size = 432
    let fSize = CGFloat(size)

    // Draw scaled master artwork centered optically on the 432x432 canvas.
    // Subject in 1024x1024 spans max radius 76% of half-width.
    // Scaling master to 74% of 432 (= 319.7px, ~80dp) puts max subject radius at:
    //   0.76 * (80 / 2) = 30.4dp (comfortably inside the 33dp/66dp safe zone and 36dp/72dp mask!).
    let drawSize = fSize * 0.74
    let originX = (fSize - drawSize) / 2.0
    let originY = (fSize - drawSize) / 2.0

    // First draw into a raw RGBA buffer so we can apply a smooth radial alpha feather outside the subject.
    var pixels = [UInt8](repeating: 0, count: size * size * 4)
    guard let rawCtx = CGContext(
        data: &pixels,
        width: size,
        height: size,
        bitsPerComponent: 8,
        bytesPerRow: size * 4,
        space: srgbSpace,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else {
        fputs("ERROR: Failed to create adaptive foreground buffer\n", stderr)
        exit(1)
    }
    rawCtx.interpolationQuality = .high
    rawCtx.draw(master, in: CGRect(x: originX, y: originY, width: drawSize, height: drawSize))

    // Apply smooth radial alpha falloff from innerRadius (31.0dp = 124px) to outerRadius (39.5dp = 158px).
    // Note drawSize/2 = 159.8px, so alpha hits 0 smoothly before reaching the square boundary of drawRect!
    let center = Double(size) / 2.0
    let innerR = 124.0 // 31.0dp: entire mic + wave arcs stay 100% opaque
    let outerR = 158.0 // 39.5dp: fades smoothly to transparent before the 40dp box edge

    for y in 0..<size {
        for x in 0..<size {
            let dx = (Double(x) + 0.5) - center
            let dy = (Double(y) + 0.5) - center
            let dist = hypot(dx, dy)
            if dist <= innerR {
                continue
            }
            let idx = (y * size + x) * 4
            if dist >= outerR {
                pixels[idx] = 0
                pixels[idx + 1] = 0
                pixels[idx + 2] = 0
                pixels[idx + 3] = 0
            } else {
                // Smoothstep falloff: 1 at innerR -> 0 at outerR
                let t = (dist - innerR) / (outerR - innerR)
                let factor = 1.0 - (t * t * (3.0 - 2.0 * t))
                // Premultiplied RGBA: scale all 4 channels by factor
                pixels[idx] = UInt8(max(0, min(255, Int((Double(pixels[idx]) * factor).rounded()))))
                pixels[idx + 1] = UInt8(max(0, min(255, Int((Double(pixels[idx + 1]) * factor).rounded()))))
                pixels[idx + 2] = UInt8(max(0, min(255, Int((Double(pixels[idx + 2]) * factor).rounded()))))
                pixels[idx + 3] = UInt8(max(0, min(255, Int((Double(pixels[idx + 3]) * factor).rounded()))))
            }
        }
    }

    guard let out = rawCtx.makeImage() else {
        fputs("ERROR: Failed to finalize adaptive foreground image\n", stderr)
        exit(1)
    }
    return out
}

/// Renders legacy rounded-square ic_launcher master at 512x512 (transparent canvas with subtle shadow).
func renderAndroidLegacySquare512(master: CGImage) -> CGImage {
    let canvas: CGFloat = 512
    let plate: CGFloat = 464
    let inset: CGFloat = (canvas - plate) / 2.0 // 24px
    let plateRect = CGRect(x: inset, y: inset, width: plate, height: plate)
    let squircle = continuousSquirclePath(in: plateRect, cornerRadius: 96)

    let ctx = makeContext(width: 512, height: 512)

    // Subtle elevation shadow
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -5),
        blur: 10,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.28])!
    )
    ctx.addPath(squircle)
    ctx.setFillColor(CGColor(colorSpace: srgbSpace, components: [0.059, 0.090, 0.165, 1.0])!)
    ctx.fillPath()
    ctx.restoreGState()

    // Clipped artwork
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.clip()
    ctx.draw(master, in: plateRect)
    ctx.restoreGState()

    guard let out = ctx.makeImage() else {
        fputs("ERROR: Failed to create Android legacy square icon\n", stderr)
        exit(1)
    }
    return out
}

/// Renders legacy circular ic_launcher_round master at 512x512 (transparent canvas with subtle shadow).
func renderAndroidLegacyRound512(master: CGImage) -> CGImage {
    let canvas: CGFloat = 512
    let diameter: CGFloat = 468
    let inset: CGFloat = (canvas - diameter) / 2.0 // 22px
    let circleRect = CGRect(x: inset, y: inset, width: diameter, height: diameter)
    let circlePath = CGPath(ellipseIn: circleRect, transform: nil)

    let ctx = makeContext(width: 512, height: 512)

    // Subtle elevation shadow
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -5),
        blur: 10,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.28])!
    )
    ctx.addPath(circlePath)
    ctx.setFillColor(CGColor(colorSpace: srgbSpace, components: [0.059, 0.090, 0.165, 1.0])!)
    ctx.fillPath()
    ctx.restoreGState()

    // Clipped dark navy base + artwork slightly inset so mic & wave arcs sit comfortably inside circle
    ctx.saveGState()
    ctx.addPath(circlePath)
    ctx.clip()
    ctx.setFillColor(CGColor(colorSpace: srgbSpace, components: [0.059, 0.090, 0.165, 1.0])!)
    ctx.fill(circleRect)
    ctx.draw(master, in: circleRect)
    ctx.restoreGState()

    guard let out = ctx.makeImage() else {
        fputs("ERROR: Failed to create Android legacy round icon\n", stderr)
        exit(1)
    }
    return out
}

let androidFg432 = renderAndroidAdaptiveForeground432(master: masterImage)
let androidSquare512 = renderAndroidLegacySquare512(master: masterImage)
let androidRound512 = renderAndroidLegacyRound512(master: masterImage)

let androidBuckets: [(dir: String, legacyPx: Int, adaptivePx: Int)] = [
    ("mipmap-mdpi", 48, 108),
    ("mipmap-hdpi", 72, 162),
    ("mipmap-xhdpi", 96, 216),
    ("mipmap-xxhdpi", 144, 324),
    ("mipmap-xxxhdpi", 192, 432),
]

for bucket in androidBuckets {
    let dir = "\(androidResDir)/\(bucket.dir)"
    savePNG(resizeImage(androidSquare512, size: bucket.legacyPx), to: "\(dir)/ic_launcher.png")
    savePNG(resizeImage(androidRound512, size: bucket.legacyPx), to: "\(dir)/ic_launcher_round.png")
    let fgImg = (bucket.adaptivePx == 432) ? androidFg432 : resizeImage(androidFg432, size: bucket.adaptivePx)
    savePNG(fgImg, to: "\(dir)/ic_launcher_foreground.png")
}

print("Generated macOS iconset PNGs and Android mipmap assets.")
SWIFT

echo "==> Packaging macOS AppIcon.icns via iconutil..."
iconutil -c icns "$ICONSET_DIR" -o "$MACOS_ICNS_OUT"
ls -lh "$MACOS_ICNS_OUT"
file "$MACOS_ICNS_OUT"
echo "==> Icon generation complete."
