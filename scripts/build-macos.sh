#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT_DIR/dist"
BUILD_TMP_DIR="$DIST_DIR/.build-macos"
APP_BUNDLE="$DIST_DIR/DroidToMac Mic.app"
APP_BIN="$APP_BUNDLE/Contents/MacOS/DroidToMacMic"
INFO_PLIST_SRC="$ROOT_DIR/macos/Info.plist"
RESOURCES_SRC="$ROOT_DIR/macos/Resources"
APP_ICON_SRC="$RESOURCES_SRC/AppIcon.icns"
INCLUDE_DIR="$ROOT_DIR/include"
SWIFT_SOURCES=("$ROOT_DIR"/macos/Sources/*.swift)

# Match LSMinimumSystemVersion in macos/Info.plist across Rust and Swift for both x86_64 & arm64.
MACOS_DEPLOYMENT_TARGET="${MACOS_DEPLOYMENT_TARGET:-13.0}"
export MACOSX_DEPLOYMENT_TARGET="$MACOS_DEPLOYMENT_TARGET"

# Signing identity: defaults to ad-hoc ("-"); set CODESIGN_IDENTITY to a Developer ID
# Application certificate to produce a hardened-runtime signed bundle.
CODESIGN_IDENTITY="${CODESIGN_IDENTITY:--}"

SDK_PATH="$(xcrun --show-sdk-path --sdk macosx)"
PLIST_MIN_VER="$(/usr/libexec/PlistBuddy -c 'Print :LSMinimumSystemVersion' "$INFO_PLIST_SRC")"
if [[ "$PLIST_MIN_VER" != "$MACOS_DEPLOYMENT_TARGET" ]]; then
    echo "ERROR: MACOS_DEPLOYMENT_TARGET ($MACOS_DEPLOYMENT_TARGET) != Info.plist LSMinimumSystemVersion ($PLIST_MIN_VER)" >&2
    exit 1
fi

echo "==> [1/6] Building Rust static library (droidtomac-macos-ffi) for x86_64 and aarch64 (macOS ${MACOS_DEPLOYMENT_TARGET}+)..."
(
    cd "$ROOT_DIR"
    cargo build --release -p droidtomac-macos-ffi --target x86_64-apple-darwin
    cargo build --release -p droidtomac-macos-ffi --target aarch64-apple-darwin
)

RUST_LIB_X86_64="$ROOT_DIR/target/x86_64-apple-darwin/release/libdroidtomac_macos_ffi.a"
RUST_LIB_ARM64="$ROOT_DIR/target/aarch64-apple-darwin/release/libdroidtomac_macos_ffi.a"

for lib in "$RUST_LIB_X86_64" "$RUST_LIB_ARM64"; do
    if [[ ! -f "$lib" ]]; then
        echo "ERROR: Missing expected static library: $lib" >&2
        exit 1
    fi
done

mkdir -p "$BUILD_TMP_DIR"

COMMON_SWIFT_FLAGS=(
    -O
    -sdk "$SDK_PATH"
    -I "$INCLUDE_DIR"
    -framework CoreAudio
    -framework CoreFoundation
    -framework AudioUnit
    -framework AudioToolbox
    -framework Cocoa
    -framework AppKit
    -framework SwiftUI
    -framework Combine
    -framework SystemConfiguration
)

echo "==> [2/6] Compiling Swift macOS app for x86_64-apple-macos${MACOS_DEPLOYMENT_TARGET}..."
swiftc \
    -target "x86_64-apple-macos${MACOS_DEPLOYMENT_TARGET}" \
    "${COMMON_SWIFT_FLAGS[@]}" \
    "${SWIFT_SOURCES[@]}" \
    "$RUST_LIB_X86_64" \
    -o "$BUILD_TMP_DIR/DroidToMacMic-x86_64"

echo "==> [3/6] Compiling Swift macOS app for arm64-apple-macos${MACOS_DEPLOYMENT_TARGET}..."
swiftc \
    -target "arm64-apple-macos${MACOS_DEPLOYMENT_TARGET}" \
    "${COMMON_SWIFT_FLAGS[@]}" \
    "${SWIFT_SOURCES[@]}" \
    "$RUST_LIB_ARM64" \
    -o "$BUILD_TMP_DIR/DroidToMacMic-arm64"

echo "==> [4/6] Creating Universal Binary and assembling dist/DroidToMac Mic.app..."
rm -rf "$APP_BUNDLE"
mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"

lipo -create \
    "$BUILD_TMP_DIR/DroidToMacMic-x86_64" \
    "$BUILD_TMP_DIR/DroidToMacMic-arm64" \
    -output "$APP_BIN"

chmod +x "$APP_BIN"
cp "$INFO_PLIST_SRC" "$APP_BUNDLE/Contents/Info.plist"
cp "$APP_ICON_SRC" "$APP_BUNDLE/Contents/Resources/AppIcon.icns"
printf 'APPL????' > "$APP_BUNDLE/Contents/PkgInfo"

if [[ -d "$RESOURCES_SRC" ]]; then
    for lproj in "$RESOURCES_SRC"/*.lproj; do
        if [[ -d "$lproj" ]]; then
            cp -R "$lproj" "$APP_BUNDLE/Contents/Resources/"
        fi
    done
fi

for required_locale in en ko; do
    if [[ ! -f "$APP_BUNDLE/Contents/Resources/${required_locale}.lproj/Localizable.strings" ]]; then
        echo "ERROR: Missing expected localization bundle: ${required_locale}.lproj/Localizable.strings" >&2
        exit 1
    fi
done

# Clean intermediate single-arch binaries
rm -rf "$BUILD_TMP_DIR"

if [[ "$CODESIGN_IDENTITY" == "-" ]]; then
    echo "==> [5/6] Ad-hoc signing dist/DroidToMac Mic.app..."
    codesign --force --deep --sign - "$APP_BUNDLE"
else
    echo "==> [5/6] Signing dist/DroidToMac Mic.app with Developer ID (${CODESIGN_IDENTITY})..."
    codesign --force --deep --options runtime --timestamp --sign "$CODESIGN_IDENTITY" "$APP_BUNDLE"
fi

echo "==> [6/6] Verifying Universal Binary (x86_64 + arm64), deployment targets, dylibs, signature, and smoke test..."
ARCHS="$(lipo -archs "$APP_BIN")"
echo "    Architectures: $ARCHS"
if [[ "$ARCHS" != *"x86_64"* ]] || [[ "$ARCHS" != *"arm64"* ]]; then
    echo "ERROR: Expected both x86_64 and arm64 architectures in $APP_BIN (got: $ARCHS)" >&2
    exit 1
fi

for arch in x86_64 arm64; do
    MINOS="$(otool -arch "$arch" -l "$APP_BIN" | awk '/LC_BUILD_VERSION/{f=1} f && /minos/{print $2; exit}')"
    echo "    [${arch}] LC_BUILD_VERSION minos=${MINOS}"
    if [[ "$MINOS" != "$MACOS_DEPLOYMENT_TARGET" ]]; then
        echo "ERROR: Expected minos=${MACOS_DEPLOYMENT_TARGET} for ${arch}, got '${MINOS}'" >&2
        exit 1
    fi

    NON_SYSTEM_DYLIBS="$(otool -arch "$arch" -L "$APP_BIN" | tail -n +2 | awk '{print $1}' | grep -Ev '^(/System/Library/|/usr/lib/)' || true)"
    if [[ -n "$NON_SYSTEM_DYLIBS" ]]; then
        echo "ERROR: Non-system dylib dependency detected in ${arch} slice:" >&2
        printf '%s\n' "$NON_SYSTEM_DYLIBS" >&2
        exit 1
    fi
    echo "    [${arch}] Dynamic libraries: Apple system frameworks/libraries only"
done

codesign --verify --deep --strict --verbose=2 "$APP_BUNDLE"
"$APP_BIN" --smoke-test

echo "==> Built Universal Binary app successfully: $APP_BUNDLE"
