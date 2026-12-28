#!/usr/bin/env bash
# This script requires an explicitly connected physical Android test device.
set -euo pipefail
: "${OMNI_BINARY:?path to arm64 smoke executable}"
: "${ANDROID_SERIAL:?set the one authorized device serial}"
adb_cmd=(adb -s "$ANDROID_SERIAL")
remote=/data/local/tmp/localcodex-omni-smoke
[[ -f "$OMNI_BINARY" ]]
[[ $("${adb_cmd[@]}" shell getprop ro.product.cpu.abi | tr -d '\r') == arm64-v8a ]]
"${adb_cmd[@]}" push "$OMNI_BINARY" "$remote"
"${adb_cmd[@]}" shell chmod 700 "$remote"
"${adb_cmd[@]}" shell "$remote"
if [[ $# == 0 ]]; then exit 0; fi
# 15B is a separate, explicit experiment after the 2B gate has passed.
[[ $# == 1 || $# == 2 ]] || exit 2
[[ $1 =~ ^/sdcard/[a-zA-Z0-9_./-]+$ ]] || exit 2
model=$1
bank=0
limit=90
required_ram=4000000
expected_size=1561318368
expected=ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd
if [[ $# == 2 ]]; then
    [[ $2 == --experimental-les && ${OMNI_HEAVY_APPROVED:-0} == 1 && ${OMNI_2B_DEVICE_GATE_PASSED:-0} == 1 ]] || { echo '15B requires explicit approval after 2B device gate' >&2; exit 2; }
    expected_size=6819610624
    expected=eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17
    bank=16
    limit=180
    # Extra margin; actual 2B PSS and measured LES resident bytes must be reviewed.
    required_ram=5000000
fi
size=$("${adb_cmd[@]}" shell "stat -c %s '$model'" | tr -d '\r')
[[ "$size" == "$expected_size" ]]
actual=$("${adb_cmd[@]}" shell "sha256sum '$model'" | tr -d '\r' | awk '{print $1}')
[[ "$actual" == "$expected" ]]
# Reserve memory headroom. This is a conservative test gate, not a guarantee.
avail=$("${adb_cmd[@]}" shell cat /proc/meminfo | awk '/^MemAvailable:/ {print $2}')
[[ "$avail" =~ ^[0-9]+$ && $avail -ge $required_ram ]] || { echo "Need >= $required_ram KiB available RAM for test; do not start" >&2; exit 3; }
"${adb_cmd[@]}" shell "grep -E 'MemAvailable|MemTotal|SwapFree' /proc/meminfo; timeout '$limit' '$remote' '$model' '$bank'; rc=\$?; grep -E 'MemAvailable|MemTotal|SwapFree' /proc/meminfo; exit \$rc"
