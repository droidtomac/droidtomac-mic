#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

BUILD_VARIANT="debug"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --release|--bundle)
      BUILD_VARIANT="release"
      shift
      ;;
    --debug)
      BUILD_VARIANT="debug"
      shift
      ;;
    -h|--help)
      echo "Usage: $0 [--debug|--release|--bundle]"
      echo "Cross-compiles libdroidtomac_android_ffi.so (16KB ELF aligned), runs JVM tests, and assembles arm64-v8a APK (+ AAB for --release/--bundle)."
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

detect_java_home() {
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
    printf '%s\n' "${JAVA_HOME}"
    return
  fi
  local candidates=(
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
    "/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
  )
  for c in "${candidates[@]}"; do
    if [[ -x "${c}/bin/java" ]]; then
      printf '%s\n' "${c}"
      return
    fi
  done
  if [[ -x "/usr/libexec/java_home" ]]; then
    local jh
    jh="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
    if [[ -n "${jh}" && -x "${jh}/bin/java" ]]; then
      printf '%s\n' "${jh}"
      return
    fi
  fi
  if command -v java >/dev/null 2>&1; then
    local java_bin
    java_bin="$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)"
    printf '%s\n' "$(dirname "$(dirname "${java_bin}")")"
    return
  fi
  printf '%s\n' ""
}

detect_android_home() {
  for c in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${HOME}/Library/Android/sdk" "${HOME}/Android/Sdk"; do
    if [[ -n "${c}" && -d "${c}/platforms" ]]; then
      printf '%s\n' "${c}"
      return
    fi
  done
  printf '%s\n' "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${HOME}/Library/Android/sdk}}"
}

detect_ndk_host_tag() {
  if [[ -n "${NDK_HOST_TAG:-}" ]]; then
    printf '%s\n' "${NDK_HOST_TAG}"
    return
  fi
  case "$(uname -s)" in
    Darwin)
      # Android NDK distributes universal macOS prebuilts under darwin-x86_64
      # on both Intel (x86_64) and Apple Silicon (arm64) hosts.
      printf '%s\n' "darwin-x86_64"
      ;;
    Linux)
      printf '%s\n' "linux-x86_64"
      ;;
    *)
      echo "ERROR: Unsupported host OS '$(uname -s)'; set NDK_HOST_TAG explicitly." >&2
      exit 1
      ;;
  esac
}

find_build_tool() {
  local tool_name="$1"
  if [[ -d "${ANDROID_HOME}/build-tools" ]]; then
    local ver candidate
    while IFS= read -r ver; do
      candidate="${ANDROID_HOME}/build-tools/${ver}/${tool_name}"
      if [[ -x "${candidate}" ]]; then
        printf '%s\n' "${candidate}"
        return
      fi
    done < <(ls -1 "${ANDROID_HOME}/build-tools" 2>/dev/null | sort -t. -k1,1nr -k2,2nr -k3,3nr)
  fi
  printf '%s\n' ""
}

verify_elf_16kb() {
  local so_path="$1"
  local label="$2"
  local elf_headers load_lines line align align_dec
  elf_headers="$("${LLVM_READELF}" -l "${so_path}")"
  load_lines="$(printf '%s\n' "${elf_headers}" | awk '$1 == "LOAD" { print }')"
  if [[ -z "${load_lines}" ]]; then
    echo "ERROR: No ELF LOAD segments found in ${label} (${so_path})" >&2
    exit 1
  fi

  printf '%s\n' "${load_lines}"
  while IFS= read -r line; do
    align="$(printf '%s\n' "${line}" | awk '{ print $NF }')"
    if [[ ! "${align}" =~ ^(0x[0-9a-fA-F]+|[0-9]+)$ ]]; then
      echo "ERROR: Could not parse ELF LOAD alignment '${align}' in ${label}: ${line}" >&2
      exit 1
    fi
    align_dec=$(( align ))
    if (( align_dec < 16384 || align_dec % 16384 != 0 )); then
      echo "ERROR: ELF LOAD segment alignment ${align} (${align_dec} bytes) in ${label} is not 16KB-aligned (>= 0x4000): ${line}" >&2
      exit 1
    fi
  done <<< "${load_lines}"
  echo "OK: All ELF LOAD segments in ${label} are >= 16KB (0x4000) aligned."
}

export JAVA_HOME="$(detect_java_home)"
export ANDROID_HOME="$(detect_android_home)"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"

NDK_VERSION="${NDK_VERSION:-27.0.12077973}"
NDK_HOST_TAG="$(detect_ndk_host_tag)"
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

if [[ -z "${JAVA_HOME}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  echo "ERROR: JAVA_HOME does not contain bin/java: '${JAVA_HOME}'" >&2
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

TMP_VERIFY_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_VERIFY_DIR}"' EXIT

echo "==> [1/5] Building Rust JNI library (droidtomac-android-ffi, arm64-v8a release, host=${NDK_HOST_TAG})..."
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
verify_elf_16kb "${RUST_SO}" "Rust .so"

echo "==> [3/5] Staging libdroidtomac_android_ffi.so into jniLibs/arm64-v8a..."
mkdir -p "${JNILIBS_DIR}"
rm -f "${JNILIBS_DIR}"/*.so
cp -f "${RUST_SO}" "${JNILIBS_SO}"

DIST_DIR="${REPO_ROOT}/dist"
mkdir -p "${DIST_DIR}"

OUT_AAB=""
if [[ "${BUILD_VARIANT}" == "release" ]]; then
  echo "==> [4/5] Running Android JVM unit tests (:app:testDebugUnitTest), release APK (:app:assembleRelease), and Play bundle (:app:bundleRelease)..."
  cd "${REPO_ROOT}/android"
  ./gradlew :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease --no-daemon

  RELEASE_APK_DIR="${REPO_ROOT}/android/app/build/outputs/apk/release"
  RELEASE_AAB="${REPO_ROOT}/android/app/build/outputs/bundle/release/app-release.aab"
  if [[ -f "${RELEASE_APK_DIR}/app-release.apk" ]]; then
    BUILT_APK="${RELEASE_APK_DIR}/app-release.apk"
    OUT_APK="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-release.apk"
    OUT_AAB="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-release.aab"
  elif [[ -f "${RELEASE_APK_DIR}/app-release-unsigned.apk" ]]; then
    BUILT_APK="${RELEASE_APK_DIR}/app-release-unsigned.apk"
    OUT_APK="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-release-unsigned.apk"
    OUT_AAB="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-release-unsigned.aab"
  else
    echo "ERROR: Expected release APK not found under ${RELEASE_APK_DIR}" >&2
    exit 1
  fi
  if [[ ! -f "${RELEASE_AAB}" ]]; then
    echo "ERROR: Expected release AAB not found: ${RELEASE_AAB}" >&2
    exit 1
  fi
  cp -f "${RELEASE_AAB}" "${OUT_AAB}"
else
  echo "==> [4/5] Running Android JVM unit tests (:app:testDebugUnitTest) and assembling arm64-v8a debug APK (:app:assembleDebug)..."
  cd "${REPO_ROOT}/android"
  ./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon

  BUILT_APK="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
  OUT_APK="${DIST_DIR}/droidtomac-mic-android-arm64-v8a-debug.apk"
  if [[ ! -f "${BUILT_APK}" ]]; then
    echo "ERROR: Expected debug APK not found: ${BUILT_APK}" >&2
    exit 1
  fi
fi

cp -f "${BUILT_APK}" "${OUT_APK}"

echo "==> [5/5] Verifying native .so packaging, 16KB alignment, and R8 JNI preservation..."
APK_LISTING="$(unzip -l "${OUT_APK}")"
MATCHED_SO="$(printf '%s\n' "${APK_LISTING}" | grep -F "lib/arm64-v8a/libdroidtomac_android_ffi.so" || true)"
if [[ -z "${MATCHED_SO}" ]]; then
  echo "ERROR: lib/arm64-v8a/libdroidtomac_android_ffi.so is NOT packaged inside ${OUT_APK}!" >&2
  exit 1
fi
printf '%s\n' "${MATCHED_SO}"

unzip -p "${OUT_APK}" "lib/arm64-v8a/libdroidtomac_android_ffi.so" > "${TMP_VERIFY_DIR}/apk_libdroidtomac.so"
verify_elf_16kb "${TMP_VERIFY_DIR}/apk_libdroidtomac.so" "APK lib/arm64-v8a/libdroidtomac_android_ffi.so"

ZIPALIGN="${ZIPALIGN:-$(find_build_tool zipalign)}"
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

if [[ -n "${OUT_AAB}" ]]; then
  echo "Verifying AAB native .so packaging and 16KB ELF alignment inside ${OUT_AAB}..."
  AAB_LISTING="$(unzip -l "${OUT_AAB}")"
  AAB_MATCHED_SO="$(printf '%s\n' "${AAB_LISTING}" | grep -F "base/lib/arm64-v8a/libdroidtomac_android_ffi.so" || true)"
  if [[ -z "${AAB_MATCHED_SO}" ]]; then
    echo "ERROR: base/lib/arm64-v8a/libdroidtomac_android_ffi.so is NOT packaged inside ${OUT_AAB}!" >&2
    exit 1
  fi
  printf '%s\n' "${AAB_MATCHED_SO}"

  unzip -p "${OUT_AAB}" "base/lib/arm64-v8a/libdroidtomac_android_ffi.so" > "${TMP_VERIFY_DIR}/aab_libdroidtomac.so"
  verify_elf_16kb "${TMP_VERIFY_DIR}/aab_libdroidtomac.so" "AAB base/lib/arm64-v8a/libdroidtomac_android_ffi.so"

  echo "Verifying R8 preserved DroidToMacNative JNI methods in release build..."
  REQUIRED_JNI_METHODS=(
    "nativeCreate"
    "nativeDestroy"
    "nativeConnect"
    "nativeStartPairing"
    "nativeSubmitPairPin"
    "nativePollPairing"
    "nativeDisconnect"
    "nativeSetMuted"
    "nativeSendPcm16"
    "nativeSendHeartbeat"
    "nativeGetStats"
  )

  DEXDUMP="${DEXDUMP:-$(find_build_tool dexdump)}"
  MAPPING_FILE="${REPO_ROOT}/android/app/build/outputs/mapping/release/mapping.txt"
  if [[ -n "${DEXDUMP}" && -x "${DEXDUMP}" ]]; then
    DEX_CLASS_DUMP="${TMP_VERIFY_DIR}/droidtomac_native_dex.txt"
    "${DEXDUMP}" "${OUT_APK}" 2>/dev/null \
      | awk "/Class descriptor  : 'Lcom\/droidtomac\/mic\/nativebridge\/DroidToMacNative;'/,/^Class #[0-9]+/" \
      > "${DEX_CLASS_DUMP}" || true
    if [[ ! -s "${DEX_CLASS_DUMP}" ]]; then
      echo "ERROR: R8 stripped or renamed com.droidtomac.mic.nativebridge.DroidToMacNative in ${OUT_APK}!" >&2
      exit 1
    fi
    for method in "${REQUIRED_JNI_METHODS[@]}"; do
      if ! grep -Fq "name          : '${method}'" "${DEX_CLASS_DUMP}"; then
        echo "ERROR: R8 stripped or renamed JNI method DroidToMacNative.${method} in ${OUT_APK}!" >&2
        exit 1
      fi
    done
    echo "OK: Verified via dexdump that all ${#REQUIRED_JNI_METHODS[@]} DroidToMacNative JNI methods are preserved in release DEX."
  elif [[ -f "${MAPPING_FILE}" ]]; then
    if ! grep -Fq "com.droidtomac.mic.nativebridge.DroidToMacNative -> com.droidtomac.mic.nativebridge.DroidToMacNative:" "${MAPPING_FILE}"; then
      echo "ERROR: mapping.txt indicates DroidToMacNative was renamed or missing!" >&2
      exit 1
    fi
    echo "OK: Verified via mapping.txt that DroidToMacNative class name is preserved."
  else
    echo "WARN: Neither dexdump nor mapping.txt found; could not verify R8 JNI symbol preservation." >&2
  fi
fi

ls -lh "${OUT_APK}"
if [[ -n "${OUT_AAB}" ]]; then
  ls -lh "${OUT_AAB}"
  echo "==> Build succeeded: ${OUT_APK} and ${OUT_AAB}"
else
  echo "==> Build succeeded: ${OUT_APK}"
fi
