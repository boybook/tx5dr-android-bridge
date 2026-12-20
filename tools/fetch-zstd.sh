#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT_DIR/app/src/main/assets/proot/zstd-arm64"
JNI_OUT="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a/libzstd_exec.so"
DEFAULT_ZSTD_URLS=(
  "https://mirrors.sau.edu.cn/termux/apt/termux-main/pool/main/z/zstd/zstd_1.5.7-1_aarch64.deb"
  "https://packages-cf.termux.dev/apt/termux-main/pool/main/z/zstd/zstd_1.5.7-1_aarch64.deb"
  "https://packages.termux.dev/apt/termux-main/pool/main/z/zstd/zstd_1.5.7-1_aarch64.deb"
)
URLS=("${ZSTD_DEB_URL:-${DEFAULT_ZSTD_URLS[0]}}")
if [[ -z "${ZSTD_DEB_URL:-}" ]]; then URLS=("${DEFAULT_ZSTD_URLS[@]}"); fi
TMP="${TMPDIR:-/tmp}/tx5dr-zstd.$$"
mkdir -p "$TMP" "$(dirname "$OUT")" "$(dirname "$JNI_OUT")"
trap 'rm -rf "$TMP"' EXIT
ASSET_DIR="$ROOT_DIR/app/src/main/assets/proot"
# shellcheck source=tools/pinned-native-assets.sh
source "$ROOT_DIR/tools/pinned-native-assets.sh"

extract_deb_data() {
  local deb="$1"
  local out="$2"
  local ar_dir="$out/ar"
  local data_archive
  rm -rf "$out"
  mkdir -p "$ar_dir" "$out/data"
  if command -v dpkg-deb >/dev/null 2>&1; then
    dpkg-deb -x "$deb" "$out/data"
    return
  elif command -v bsdtar >/dev/null 2>&1; then
    bsdtar -xf "$deb" -C "$ar_dir"
  elif command -v ar >/dev/null 2>&1; then
    (cd "$ar_dir" && ar -x "$deb")
  else
    echo "Need dpkg-deb, bsdtar, or ar to extract Debian package: $deb" >&2
    exit 1
  fi
  data_archive="$(find "$ar_dir" -maxdepth 1 -name 'data.tar.*' | head -1)"
  [ -n "$data_archive" ] || { echo "data.tar.* not found in $deb" >&2; exit 1; }
  tar -xf "$data_archive" -C "$out/data"
}

downloaded=0
for URL in "${URLS[@]}"; do
  echo "Trying $URL"
  if curl -fL "$URL" -o "$TMP/zstd.deb"; then downloaded=1; break; fi
done
if [[ "$downloaded" != "1" ]]; then
  echo "zstd .deb unavailable; using the pinned binaries from the published APK" >&2
  extract_pinned lib/arm64-v8a/libzstd_exec.so "$OUT" "$ASSET_DIR/zstd-arm64.sha256"
  cp "$OUT" "$JNI_OUT"
  chmod 0755 "$JNI_OUT"
  extract_pinned lib/arm64-v8a/libzstd.so "$(dirname "$JNI_OUT")/libzstd.so" "$ASSET_DIR/libzstd.so.sha256"
  echo "Fetched pinned zstd to $OUT"
  exit 0
fi
extract_deb_data "$TMP/zstd.deb" "$TMP/zstd"
ZSTD_DATA="$TMP/zstd/data"
cp "$ZSTD_DATA/data/data/com.termux/files/usr/bin/zstd" "$OUT" 2>/dev/null \
  || cp "$ZSTD_DATA/usr/bin/zstd" "$OUT" 2>/dev/null \
  || cp "$(find "$ZSTD_DATA" -type f -name zstd | head -1)" "$OUT"
chmod 0755 "$OUT"
cp "$OUT" "$JNI_OUT"
chmod 0755 "$JNI_OUT"
LIB_SRC="$(find "$ZSTD_DATA" -type f -name 'libzstd.so.1.*' | head -1)"
if [[ -z "$LIB_SRC" ]]; then
  echo "Failed to locate libzstd.so.1 dependency in zstd package" >&2
  exit 1
fi
cp "$LIB_SRC" "$(dirname "$JNI_OUT")/libzstd.so"
chmod 0755 "$(dirname "$JNI_OUT")/libzstd.so"
shasum -a 256 "$OUT" | awk '{print $1 "  zstd-arm64"}' | tee "$OUT.sha256"
shasum -a 256 "$(dirname "$JNI_OUT")/libzstd.so" | awk '{print $1 "  libzstd.so"}' | tee "$(dirname "$OUT")/libzstd.so.sha256"
echo "Fetched zstd to $OUT"
echo "Fetched libzstd.so to $(dirname "$JNI_OUT")/libzstd.so"
