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
NDK_TOOLCHAIN_BIN="${ANDROID_HOME}/ndk/${NDK_VERSION}/toolchains/llvm/prebuilt/${NDK_HOST_TAG}/bin"
DEFAULT_LINKER="${NDK_TOOLCHAIN_BIN}/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-${DEFAULT_LINKER}}"

# Enforce 16KB ELF LOAD segment alignment for Android 15+ 16KB page-size devices
PAGE_SIZE_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
if [[ -n "${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:-}" ]]; then
  if [[ "${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS}" != *"max-page-size=16384"* ]]; then
    CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS} ${PAGE_SIZE_RUSTFLAGS}"
  fi
else
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="${PAGE_SIZE_RUSTFLAGS}"
fi
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS

DEFAULT_READELF="$(dirname "${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER}")/llvm-readelf"
LLVM_READELF="${LLVM_READELF:-${DEFAULT_READELF}}"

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
if [[ ! -x "${LLVM_READELF}" ]]; then
  echo "ERROR: Android NDK llvm-readelf not found or not executable: ${LLVM_READELF}" >&2
  exit 1
fi

echo "==> [1/5] Building Rust JNI library (droidtomac-android-ffi, arm64-v8a release)..."
cd "${REPO_ROOT}"
cargo build -p droidtomac-android-ffi --release --target aarch64-linux-android

RUST_SO="${REPO_ROOT}/target/aarch64-linux-android/release/libdroidtomac_android_ffi.so"
JNILIBS_DIR="${REPO_ROOT}/android/app/src/main/jniLibs/arm64-v8a"
JNILIBS_SO="${JNILIBS_DIR}/libdroidtomac_android_ffi.so"

if [[ ! -f "${RUST_SO}" ]]; then
  echo "ERROR: Expected compiled library not found: ${RUST_SO}" >&2
  exit 1
fi

echo "==> [2/5] Verifying 16KB ELF LOAD segment alignment on ${RUST_SO}..."
ELF_PROGRAM_HEADERS="$("${LLVM_READELF}" -l "${RUST_SO}")"
LOAD_LINES="$(printf '%s\n' "${ELF_PROGRAM_HEADERS}" | awk '$1 == "LOAD" { print }')"
if [[ -z "${LOAD_LINES}" ]]; then
  echo "ERROR: No ELF LOAD segments found in ${RUST_SO}" >&2
  exit 1
fi

printf '%s\n' "${LOAD_LINES}"
while IFS= read -r line; do
  align="$(printf '%s\n' "${line}" | awk '{ print $NF }')"
  if [[ ! "${align}" =~ ^(0x[0-9a-fA-F]+|[0-9]+)$ ]]; then
    echo "ERROR: Could not parse ELF LOAD alignment '${align}' in: ${line}" >&2
    exit 1
  fi
  align_dec=$(( align ))
  if (( align_dec < 16384 || align_dec % 16384 != 0 )); then
    echo "ERROR: ELF LOAD segment alignment ${align} (${align_dec} bytes) is not 16KB-aligned (>= 0x4000): ${line}" >&2
    exit 1
  fi
done <<< "${LOAD_LINES}"
echo "OK: All ELF LOAD segments are >= 16KB (0x4000) aligned."

echo "==> [3/5] Staging libdroidtomac_android_ffi.so into jniLibs/arm64-v8a..."
mkdir -p "${JNILIBS_DIR}"
rm -f "${JNILIBS_DIR}"/*.so
cp -f "${RUST_SO}" "${JNILIBS_SO}"

echo "==> [4/5] Running Android JVM unit tests (:app:testDebugUnitTest) and assembling arm64-v8a APK (:app:assembleDebug)..."
cd "${REPO_ROOT}/android"
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon

BUILT_APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
DIST_DIR="${REPO_ROOT}/dist"
OUT_APK="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-debug.apk"

if [[ ! -f "${BUILT_APK}" ]]; then
  echo "ERROR: Expected debug APK not found: ${BUILT_APK}" >&2
  exit 1
fi

mkdir -p "${DIST_DIR}"
cp -f "${BUILT_APK}" "${OUT_APK}"

echo "==> [5/5] Verifying native .so packaging and 16KB APK alignment inside ${OUT_APK}..."
APK_LISTING="$(unzip -l "${OUT_APK}")"
MATCHED_SO="$(printf '%s\n' "${APK_LISTING}" | grep -F "lib/arm64-v8a/libdroidtomac_android_ffi.so" || true)"
if [[ -z "${MATCHED_SO}" ]]; then
  echo "ERROR: lib/arm64-v8a/libdroidtomac_android_ffi.so is NOT packaged inside ${OUT_APK}!" >&2
  exit 1
fi

printf '%s\n' "${MATCHED_SO}"

ZIPALIGN="${ZIPALIGN:-}"
if [[ -z "${ZIPALIGN}" && -d "${ANDROID_HOME}/build-tools" ]]; then
  while IFS= read -r ver; do
    candidate="${ANDROID_HOME}/build-tools/${ver}/zipalign"
    if [[ -x "${candidate}" ]]; then
      ZIPALIGN="${candidate}"
      break
    fi
  done < <(ls -1 "${ANDROID_HOME}/build-tools" 2>/dev/null | sort -t. -k1,1nr -k2,2nr -k3,3nr)
fi

if [[ -n "${ZIPALIGN}" && -x "${ZIPALIGN}" ]]; then
  ZIPALIGN_HELP="$("${ZIPALIGN}" 2>&1 || true)"
  if [[ "${ZIPALIGN_HELP}" == *"-P <pagesize_kb>"* ]]; then
    echo "Checking 16KB APK zipalign via ${ZIPALIGN}..."
    if ! ZIPALIGN_OUT="$("${ZIPALIGN}" -c -P 16 -v 4 "${OUT_APK}" 2>&1)"; then
      printf '%s\n' "${ZIPALIGN_OUT}" >&2
      echo "ERROR: APK failed 16KB zipalign verification (${ZIPALIGN} -c -P 16 -v 4)" >&2
      exit 1
    fi
    printf '%s\n' "${ZIPALIGN_OUT}" | grep -E "libdroidtomac_android_ffi\.so|Verification" || true
  else
    echo "WARN: ${ZIPALIGN} does not support -P 16; skipping 16KB APK zipalign check." >&2
  fi
else
  echo "WARN: zipalign not found under ${ANDROID_HOME}/build-tools; skipping 16KB APK zipalign check." >&2
fi

ls -lh "${OUT_APK}"
echo "==> Build succeeded: ${OUT_APK}"
