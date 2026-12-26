#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MASTER_PNG_OUT="$ROOT_DIR/assets/AppIcon-1024.png"
MACOS_ICNS_OUT="$ROOT_DIR/macos/Resources/AppIcon.icns"
PREVIEW_512_OUT=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --preview)
            if [[ $# -lt 2 ]]; then
                echo "ERROR: --preview requires an output path" >&2
                exit 1
            fi
            PREVIEW_512_OUT="$2"
            shift 2
            ;;
        -h|--help)
            echo "Usage: $0 [--preview <path-to-512px-png>]"
            echo "Renders the DroidToMac Mic mobile vector icon into assets/AppIcon-1024.png and macos/Resources/AppIcon.icns."
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/droidtomac-icons.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

ICONSET_DIR="$TMP_DIR/AppIcon.iconset"
mkdir -p "$ICONSET_DIR" "$(dirname "$MASTER_PNG_OUT")" "$(dirname "$MACOS_ICNS_OUT")"

echo "==> Rendering DroidToMac Mic vector icon (matching Android ic_launcher_foreground/background)..."

swift - "$MASTER_PNG_OUT" "$ICONSET_DIR" "$PREVIEW_512_OUT" <<'SWIFT'
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let args = CommandLine.arguments
guard args.count == 4 else {
    fputs("Usage: swift - <master_png_out> <iconset_dir> <preview_512_out>\n", stderr)
    exit(1)
}

let masterPngOut = args[1]
let iconsetDir = args[2]
let preview512Out = args[3]

let srgbSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

// Exact colors from android/app/src/main/res/values/colors.xml & ic_launcher_foreground.xml:
//   launcher_bg:     #111827
//   launcher_accent: #3B82F6
//   cradle & stand:  #FFFFFF
let colorBg = CGColor(colorSpace: srgbSpace, components: [17.0 / 255.0, 24.0 / 255.0, 39.0 / 255.0, 1.0])!
let colorAccent = CGColor(colorSpace: srgbSpace, components: [59.0 / 255.0, 130.0 / 255.0, 246.0 / 255.0, 1.0])!
let colorWhite = CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 1.0])!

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

/// Draws the exact Android VectorDrawable from:
///   - android/app/src/main/res/drawable/ic_launcher_background.xml
///   - android/app/src/main/res/drawable/ic_launcher_foreground.xml
///
/// The Android foreground spans x in [32, 76] (width 44, center 54) and y in [28, 86]
/// (height 58, center 57) inside a 108x108 adaptive-icon viewport (72x72 visible mask).
/// Framing an 84x84 window centered at (54, 57) preserves the exact vector geometry and
/// proportions while giving optically balanced ~15.5% top/bottom padding inside the macOS plate.
func drawDroidToMacVector(in ctx: CGContext, rect: CGRect) {
    ctx.saveGState()

    // Solid background (#111827) matching ic_launcher_background.xml
    ctx.setFillColor(colorBg)
    ctx.fill(rect)

    let viewportSpan: CGFloat = 84.0
    let centerX: CGFloat = 54.0
    let centerY: CGFloat = 57.0
    let originX = centerX - viewportSpan / 2.0
    let originY = centerY - viewportSpan / 2.0
    let scale = rect.width / viewportSpan

    // Map Android Y-down viewport coordinates into CoreGraphics Y-up coordinates
    func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
        CGPoint(
            x: rect.minX + (x - originX) * scale,
            y: rect.maxY - (y - originY) * scale
        )
    }

    // Path 1: Blue microphone capsule (#3B82F6)
    // android:pathData="M54,28c5.52,0 10,4.48 10,10v18c0,5.52 -4.48,10 -10,10s-10,-4.48 -10,-10V38C44,32.48 48.48,28 54,28z"
    let capsule = CGMutablePath()
    capsule.move(to: pt(54, 28))
    capsule.addCurve(to: pt(64, 38), control1: pt(59.52, 28), control2: pt(64, 32.48))
    capsule.addLine(to: pt(64, 56))
    capsule.addCurve(to: pt(54, 66), control1: pt(64, 61.52), control2: pt(59.52, 66))
    capsule.addCurve(to: pt(44, 56), control1: pt(48.48, 66), control2: pt(44, 61.52))
    capsule.addLine(to: pt(44, 38))
    capsule.addCurve(to: pt(54, 28), control1: pt(44, 32.48), control2: pt(48.48, 28))
    capsule.closeSubpath()

    ctx.addPath(capsule)
    ctx.setFillColor(colorAccent)
    ctx.fillPath()

    // Path 2: White microphone cradle and stand (#FFFFFFFF)
    // android:pathData="M71,56c0,9.39 -7.61,17 -17,17s-17,-7.61 -17,-17h-5c0,11.33 8.58,20.66 19.5,21.86V86h5v-8.14C67.42,76.66 76,67.33 76,56H71z"
    let cradle = CGMutablePath()
    cradle.move(to: pt(71, 56))
    cradle.addCurve(to: pt(54, 73), control1: pt(71, 65.39), control2: pt(63.39, 73))
    cradle.addCurve(to: pt(37, 56), control1: pt(44.61, 73), control2: pt(37, 65.39))
    cradle.addLine(to: pt(32, 56))
    cradle.addCurve(to: pt(51.5, 77.86), control1: pt(32, 67.33), control2: pt(40.58, 76.66))
    cradle.addLine(to: pt(51.5, 86))
    cradle.addLine(to: pt(56.5, 86))
    cradle.addLine(to: pt(56.5, 77.86))
    cradle.addCurve(to: pt(76, 56), control1: pt(67.42, 76.66), control2: pt(76, 67.33))
    cradle.addLine(to: pt(71, 56))
    cradle.closeSubpath()

    ctx.addPath(cradle)
    ctx.setFillColor(colorWhite)
    ctx.fillPath()

    ctx.restoreGState()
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

    // Bottom edge -> bottom-right corner
    path.move(to: CGPoint(x: minX + kReach, y: minY))
    path.addLine(to: CGPoint(x: maxX - kReach, y: minY))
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

    // Right edge -> top-right corner
    path.addLine(to: CGPoint(x: maxX, y: maxY - kReach))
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

    // Top edge -> top-left corner
    path.addLine(to: CGPoint(x: minX + kReach, y: maxY))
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

    // Left edge -> bottom-left corner
    path.addLine(to: CGPoint(x: minX, y: minY + kReach))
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

// 1. Render lossless 1024x1024 full-bleed square vector master (assets/AppIcon-1024.png)
func renderFullBleedMaster1024() -> CGImage {
    let ctx = makeContext(width: 1024, height: 1024)
    drawDroidToMacVector(in: ctx, rect: CGRect(x: 0, y: 0, width: 1024, height: 1024))
    guard let out = ctx.makeImage() else {
        fputs("ERROR: Failed to render 1024x1024 master PNG\n", stderr)
        exit(1)
    }
    return out
}

// 2. Render macOS HIG 1024x1024 continuous-squircle icon (824x824 centered, r = 185.4)
func renderMacOSIcon1024() -> CGImage {
    let canvasSize: CGFloat = 1024
    let plateSize: CGFloat = 824
    let inset: CGFloat = (canvasSize - plateSize) / 2.0 // 100px
    let plateRect = CGRect(x: inset, y: inset, width: plateSize, height: plateSize)
    let squircle = continuousSquirclePath(in: plateRect, cornerRadius: 185.4)

    let ctx = makeContext(width: 1024, height: 1024)

    // Layer 1: Soft downward ambient drop shadow (macOS HIG)
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -14),
        blur: 28,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.30])!
    )
    ctx.addPath(squircle)
    ctx.setFillColor(colorBg)
    ctx.fillPath()
    ctx.restoreGState()

    // Layer 2: Tighter contact shadow directly beneath the bottom edge
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -3),
        blur: 6,
        color: CGColor(colorSpace: srgbSpace, components: [0, 0, 0, 0.20])!
    )
    ctx.addPath(squircle)
    ctx.setFillColor(colorBg)
    ctx.fillPath()
    ctx.restoreGState()

    // Layer 3: Crisp vector icon clipped inside the 824x824 continuous squircle
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.clip()
    drawDroidToMacVector(in: ctx, rect: plateRect)

    // Layer 4: Delicate inner rim + subtle top edge highlight for dark/light Finder separation
    let innerBorderPath = squircle.copy(strokingWithWidth: 3.0, lineCap: .round, lineJoin: .round, miterLimit: 4)
    ctx.saveGState()
    ctx.addPath(innerBorderPath)
    ctx.clip()
    let borderColors = [
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.26])!, // top highlight
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.11])!, // upper-mid
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.06])!, // lower-mid
        CGColor(colorSpace: srgbSpace, components: [1.0, 1.0, 1.0, 0.04])!, // bottom rim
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

let fullBleedMaster = renderFullBleedMaster1024()
savePNG(fullBleedMaster, to: masterPngOut)

let macMaster = renderMacOSIcon1024()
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

var preview512Image: CGImage? = nil
for (filename, px) in macIconSpecs {
    let img = (px == 1024) ? macMaster : resizeImage(macMaster, size: px)
    savePNG(img, to: "\(iconsetDir)/\(filename)")
    if px == 512 && preview512Image == nil {
        preview512Image = img
    }
}

if !preview512Out.isEmpty, let previewImg = preview512Image {
    savePNG(previewImg, to: preview512Out)
}

print("Generated 1024x1024 vector master PNG and 10 macOS iconset PNGs.")
SWIFT

echo "==> Packaging macOS AppIcon.icns via iconutil..."
iconutil -c icns "$ICONSET_DIR" -o "$MACOS_ICNS_OUT"
ls -lh "$MASTER_PNG_OUT" "$MACOS_ICNS_OUT"
file "$MASTER_PNG_OUT" "$MACOS_ICNS_OUT"
if [[ -n "$PREVIEW_512_OUT" ]]; then
    ls -lh "$PREVIEW_512_OUT"
    file "$PREVIEW_512_OUT"
fi
echo "==> Icon generation complete."
