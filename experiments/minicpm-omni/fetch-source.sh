#!/usr/bin/env bash
set -euo pipefail
: "${OMNI_SOURCE:?set an empty standalone destination}"
commit=eefebf4e399a3cc99119cb097d6f4c9e8f329365
hash=5cd402e4a130bff811d55e0540d7831607c1af7aa13bd0bb7f4e82b0246edf4f
mkdir -p "$OMNI_SOURCE"
[[ -z $(ls -A "$OMNI_SOURCE") ]] || { echo 'Must be empty' >&2; exit 1; }
archive=$(mktemp)
trap 'rm -f "$archive"' EXIT
curl -fL --retry 2 --connect-timeout 15 --max-time 180 "https://codeload.github.com/tc-mb/llama.cpp-omni/tar.gz/$commit" -o "$archive"
echo "$hash  $archive" | sha256sum -c -
tar -xzf "$archive" -C "$OMNI_SOURCE" --strip-components=1
printf '%s\n' "$commit" > "$OMNI_SOURCE/.verified-archive-commit"
