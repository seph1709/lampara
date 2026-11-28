#!/usr/bin/env bash
# Build the loader, package it in the spike harness, run a guest inside the app's security
# domain on the connected device or emulator, and print the harness report.
#
#   spikes/run-spike.sh <guest-file> [mode] [arg...]
#     guest-file  a host path; it is copied into the app's private files folder
#     mode        loader (default) or direct (expects the platform to refuse the exec)
#
# Requires: adb with exactly one device, cargo-ndk, ANDROID_HOME.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HARNESS="$ROOT/spikes/android-harness"
PKG="dev.lampara.spike"

guest="${1:?usage: run-spike.sh <guest-file> [loader|direct] [args...]}"
mode="${2:-loader}"
shift $(( $# >= 2 ? 2 : 1 ))
name="$(basename "$guest")"

abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
case "$abi" in
  arm64-v8a) target=aarch64-linux-android ;;
  x86_64)    target=x86_64-linux-android ;;
  *) echo "unsupported device ABI: $abi" >&2; exit 1 ;;
esac

echo "==> loader for $target"
(cd "$ROOT" && cargo ndk -t "$target" -P 29 build -p loader --release --quiet)
mkdir -p "$HARNESS/app/src/main/jniLibs/$abi"
cp "$ROOT/target/$target/release/gloader" "$HARNESS/app/src/main/jniLibs/$abi/libgloader.so"

echo "==> harness APK"
printf 'sdk.dir=%s\n' "${ANDROID_HOME:?}" > "$HARNESS/local.properties"
(cd "$HARNESS" && ./gradlew --quiet assembleDebug)
adb install -r -t "$HARNESS/app/build/outputs/apk/debug/app-debug.apk" >/dev/null

echo "==> guest $name -> app files"
adb push "$guest" "/data/local/tmp/$name" >/dev/null
adb shell "run-as $PKG sh -c 'cat /data/local/tmp/$name > files/$name'"

echo "==> run (mode=$mode)"
adb logcat -c
args_csv="$(IFS=,; echo "$*")"
extra=()
[ -n "$args_csv" ] && extra=(--esa args "$args_csv")
adb shell am force-stop "$PKG"
adb shell am start -W -n "$PKG/.SpikeActivity" --es mode "$mode" --es guest "$name" "${extra[@]}" >/dev/null

for _ in $(seq 1 60); do
  if adb logcat -d -s LamparaSpike:I | grep -q "RESULT"; then break; fi
  sleep 0.5
done
adb logcat -d -s LamparaSpike:I | sed -n 's/.*LamparaSpike: //p'
