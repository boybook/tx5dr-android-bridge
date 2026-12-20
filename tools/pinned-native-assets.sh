# Sourced by fetch-proot.sh and fetch-zstd.sh.
#
# Termux drops superseded package versions from its pool, so the pinned proot,
# libtalloc and zstd .deb URLs eventually return 404. When they do, the fetch
# scripts take the same binaries from a published TX-5DR Android Bridge APK and
# accept each file only if it matches the sha256 committed under
# app/src/main/assets/proot/. The runtime therefore never changes silently.

PINNED_APK_URL="${TX5DR_PINNED_ASSETS_APK_URL:-https://dl.tx5dr.com/tx-5dr/android-bridge/builds/1.0.0/TX-5DR-Android-Bridge-1.0.0-arm64.apk}"
PINNED_APK_SHA256="${TX5DR_PINNED_ASSETS_APK_SHA256:-8be030fe96fe2abc4e2481b400d0c30e091a5e78617ca20da317b3b0c6083f04}"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

pinned_apk_path() {
  echo "${TMPDIR:-/tmp}/tx5dr-pinned-assets-${PINNED_APK_SHA256}.apk"
}

ensure_pinned_apk() {
  local apk
  apk="$(pinned_apk_path)"
  if [[ -f "$apk" && "$(sha256_of "$apk")" == "$PINNED_APK_SHA256" ]]; then
    return
  fi
  echo "Downloading pinned native assets from $PINNED_APK_URL"
  curl -fL "$PINNED_APK_URL" -o "$apk.part"
  if [[ "$(sha256_of "$apk.part")" != "$PINNED_APK_SHA256" ]]; then
    rm -f "$apk.part"
    echo "Pinned asset APK sha256 mismatch: $PINNED_APK_URL" >&2
    exit 1
  fi
  mv "$apk.part" "$apk"
}

# extract_pinned <APK entry> <destination> <committed .sha256 file>
extract_pinned() {
  local entry="$1" dest="$2" sha_file="$3" expected
  expected="$(awk '{print $1; exit}' "$sha_file")"
  [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || { echo "No committed sha256 in $sha_file" >&2; exit 1; }
  ensure_pinned_apk
  unzip -p "$(pinned_apk_path)" "$entry" > "$dest.part"
  if [[ "$(sha256_of "$dest.part")" != "$expected" ]]; then
    rm -f "$dest.part"
    echo "sha256 mismatch for $entry from the pinned APK" >&2
    exit 1
  fi
  mv "$dest.part" "$dest"
  chmod 0755 "$dest"
  echo "Pinned $entry -> $dest"
}
