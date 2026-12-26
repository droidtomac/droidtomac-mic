#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

# Toolchain defaults for macOS local environment (override via env if needed)
export JAVA_HOME="${JAVA_HOME:-/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-${HOME}/Library/Android/sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"

NDK_VERSION="${NDK_VERSION:-27.0.12077973}"
NDK_HOST_TAG="${NDK_HOST_TAG:-darwin-x86_64}"
DEFAULT_LINKER="${ANDROID_HOME}/ndk/${NDK_VERSION}/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/bin/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-${DEFAULT_LINKER}}"

export PATH="${JAVA_HOME}/bin:${PATH}"

if [[ ! -x "${JAVA_HOME}/bin/java" ]]; then
  echo "ERROR: JAVA_HOME does not contain bin/java: ${JAVA_HOME}" >&2
  exit 1
fi
if [[ ! -d "${ANDROID_HOME}/platforms" ]]; then
  echo "ERROR: ANDROID_HOME does not contain platforms/: ${ANDROID_HOME}" >&2
  exit 1
fi
if [[ ! -x "${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER}" ]]; then
  echo "ERROR: Android NDK clang linker not found or not executable: ${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER}" >&2
  exit 1
fi

echo "==> [1/4] Building Rust JNI library (droidmic-android-ffi, arm64-v8a release)..."
cd "${REPO_ROOT}"
cargo build -p droidmic-android-ffi --release --target aarch64-linux-android

RUST_SO="${REPO_ROOT}/target/aarch64-linux-android/release/libdroidmic_android_ffi.so"
JNILIBS_DIR="${REPO_ROOT}/android/app/src/main/jniLibs/arm64-v8a"
JNILIBS_SO="${JNILIBS_DIR}/libdroidmic_android_ffi.so"

if [[ ! -f "${RUST_SO}" ]]; then
  echo "ERROR: Expected compiled library not found: ${RUST_SO}" >&2
  exit 1
fi

echo "==> [2/4] Staging libdroidmic_android_ffi.so into jniLibs/arm64-v8a..."
mkdir -p "${JNILIBS_DIR}"
cp -f "${RUST_SO}" "${JNILIBS_SO}"

echo "==> [3/4] Running Android JVM unit tests (:app:testDebugUnitTest) and assembling arm64-v8a APK (:app:assembleDebug)..."
cd "${REPO_ROOT}/android"
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon

BUILT_APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
DIST_DIR="${REPO_ROOT}/dist"
OUT_APK="${DIST_DIR}/droidmic-android-arm64-v8a-debug.apk"

if [[ ! -f "${BUILT_APK}" ]]; then
  echo "ERROR: Expected debug APK not found: ${BUILT_APK}" >&2
  exit 1
fi

mkdir -p "${DIST_DIR}"
cp -f "${BUILT_APK}" "${OUT_APK}"

echo "==> [4/4] Verifying native .so packaging inside ${OUT_APK}..."
APK_LISTING="$(unzip -l "${OUT_APK}")"
MATCHED_SO="$(printf '%s\n' "${APK_LISTING}" | grep -F "lib/arm64-v8a/libdroidmic_android_ffi.so" || true)"
if [[ -z "${MATCHED_SO}" ]]; then
  echo "ERROR: lib/arm64-v8a/libdroidmic_android_ffi.so is NOT packaged inside ${OUT_APK}!" >&2
  exit 1
fi

printf '%s\n' "${MATCHED_SO}"
ls -lh "${OUT_APK}"
echo "==> Build succeeded: ${OUT_APK}"
