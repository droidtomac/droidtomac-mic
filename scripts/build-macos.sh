#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT_DIR/dist"
BUILD_TMP_DIR="$DIST_DIR/.build-macos"
APP_BUNDLE="$DIST_DIR/DroidMic.app"
APP_BIN="$APP_BUNDLE/Contents/MacOS/DroidMic"
INFO_PLIST_SRC="$ROOT_DIR/macos/Info.plist"
RESOURCES_SRC="$ROOT_DIR/macos/Resources"
APP_ICON_SRC="$RESOURCES_SRC/AppIcon.icns"
INCLUDE_DIR="$ROOT_DIR/include"
SWIFT_SOURCES=("$ROOT_DIR"/macos/Sources/*.swift)

MACOS_DEPLOYMENT_TARGET="13.0"
SDK_PATH="$(xcrun --show-sdk-path --sdk macosx)"

echo "==> [1/6] Building Rust static library (droidmic-macos-ffi) for x86_64 and aarch64..."
(
    cd "$ROOT_DIR"
    cargo build --release -p droidmic-macos-ffi --target x86_64-apple-darwin
    cargo build --release -p droidmic-macos-ffi --target aarch64-apple-darwin
)

RUST_LIB_X86_64="$ROOT_DIR/target/x86_64-apple-darwin/release/libdroidmic_macos_ffi.a"
RUST_LIB_ARM64="$ROOT_DIR/target/aarch64-apple-darwin/release/libdroidmic_macos_ffi.a"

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
    -o "$BUILD_TMP_DIR/DroidMic-x86_64"

echo "==> [3/6] Compiling Swift macOS app for arm64-apple-macos${MACOS_DEPLOYMENT_TARGET}..."
swiftc \
    -target "arm64-apple-macos${MACOS_DEPLOYMENT_TARGET}" \
    "${COMMON_SWIFT_FLAGS[@]}" \
    "${SWIFT_SOURCES[@]}" \
    "$RUST_LIB_ARM64" \
    -o "$BUILD_TMP_DIR/DroidMic-arm64"

echo "==> [4/6] Creating Universal Binary and assembling dist/DroidMic.app..."
rm -rf "$APP_BUNDLE"
mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"

lipo -create \
    "$BUILD_TMP_DIR/DroidMic-x86_64" \
    "$BUILD_TMP_DIR/DroidMic-arm64" \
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

echo "==> [5/6] Ad-hoc signing dist/DroidMic.app..."
codesign --force --deep --sign - "$APP_BUNDLE"

echo "==> [6/6] Verifying Universal Binary architectures and code signature..."
LIPO_OUT="$(lipo -info "$APP_BIN")"
echo "    $LIPO_OUT"
if [[ "$LIPO_OUT" != *"x86_64"* ]] || [[ "$LIPO_OUT" != *"arm64"* ]]; then
    echo "ERROR: Expected both x86_64 and arm64 architectures in $APP_BIN" >&2
    exit 1
fi

codesign --verify --deep --strict --verbose=2 "$APP_BUNDLE"

echo "==> Built Universal Binary app successfully: $APP_BUNDLE"
