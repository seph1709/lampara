#!/usr/bin/env bash
# Build the self-contained M0 spike APK: the loader for arm64-v8a and x86_64, plus Ubuntu's
# busybox-static for each (from spikes/fixtures, verified against Ubuntu's package index).
# Output: out/lampara-spike.apk and its SHA-256.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HARNESS="$ROOT/spikes/android-harness"
MAIN="$HARNESS/app/src/main"

declare -A TARGET=([arm64-v8a]=aarch64-linux-android [x86_64]=x86_64-linux-android)
declare -A GUEST=([arm64-v8a]="$ROOT/spikes/fixtures/arm64/pkg/usr/bin/busybox" [x86_64]="$ROOT/spikes/fixtures/amd64/pkg/usr/bin/busybox")

for abi in "${!TARGET[@]}"; do
  t="${TARGET[$abi]}"
  echo "==> loader $abi ($t)"
  (cd "$ROOT" && cargo ndk -t "$t" -P 29 build -p loader --release --quiet)
  mkdir -p "$MAIN/jniLibs/$abi" "$MAIN/assets/guest/$abi"
  cp "$ROOT/target/$t/release/gloader" "$MAIN/jniLibs/$abi/libgloader.so"
  [ -f "${GUEST[$abi]}" ] || { echo "missing guest fixture for $abi: ${GUEST[$abi]}" >&2; exit 1; }
  cp "${GUEST[$abi]}" "$MAIN/assets/guest/$abi/busybox"
  # On-device conformance programs (diagnose button), static so they need nothing from the
  # rootfs: built with the NDK's clang for this ABI.
  cc="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/${t}29-clang"
  # The console's pseudo-terminal (JNI; src/main/cpp/pty.c).
  "$cc" -shared -fPIC -O2 -Wall -Werror -o "$MAIN/jniLibs/$abi/liblampara_pty.so" "$HARNESS/app/src/main/cpp/pty.c"
  # The display server (Wayland compositor) for the desktop screen (src/main/cpp/display).
  D="$HARNESS/app/src/main/cpp/display"
  "$cc" -shared -fPIC -O2 -std=gnu11 -Wall -Wextra -Wno-unused-parameter -Werror -o "$MAIN/jniLibs/$abi/liblampara_display.so" \
    "$D/display.c" "$D/display_jni.c" "$D/audio.c" -I"$D" -landroid -lnativewindow -llog -laaudio -lm
  # One multi-call binary (spikes/regress/lampara_tests.c): each test's main renamed, linked
  # with one C library instead of nine.
  objs=()
  tmp="$(mktemp -d)"
  for prog in path_coverage renameat_garbage dontneed_image sigmask spawn_stack io_uring_refused small_stack altstack_nested; do
    "$cc" -O2 -c -Dmain=lt_$prog -o "$tmp/$prog.o" "$ROOT/spikes/regress/$prog.c"
    objs+=("$tmp/$prog.o")
    rm -f "$MAIN/assets/guest/$abi/$prog"
  done
  "$cc" -O2 -static -s -o "$MAIN/assets/guest/$abi/lampara-tests" "$ROOT/spikes/regress/lampara_tests.c" "${objs[@]}"
  # systemctl, journalctl and service for systems without a running systemd (spikes/guest).
  "$cc" -std=gnu11 -O2 -Wall -Wextra -Werror -Wno-format-truncation -static -s \
    -o "$MAIN/assets/guest/$abi/lampara-svc" "$ROOT/spikes/guest/lampara_svc.c"
  # lampara-ctl: the display's control channel from scripts (windows, taps, keys; Control.java).
  "$cc" -std=gnu11 -O2 -Wall -Wextra -Werror -static -s -o "$MAIN/assets/guest/$abi/lampara-ctl" "$ROOT/spikes/display/lampara-ctl.c"
  # The Docker engine (spikes/guest/docker, ADR-0023).
  "$ROOT/spikes/guest/docker/build-engine.sh" "$cc" "$MAIN/assets/guest/$abi/lampara-docker"
  rm -rf "$tmp"
done

# Sulo's bundle (sulo/scripts/bundle.sh): what its setup unpacks to ~/sulo, inside the APK.
SULO_BUNDLE="${SULO_BUNDLE:-$ROOT/../sulo/out/sulo-bundle.tar}"
[ -f "$SULO_BUNDLE" ] || { echo "missing Sulo's bundle: $SULO_BUNDLE (sulo/scripts/bundle.sh)" >&2; exit 1; }
mkdir -p "$HARNESS/app/src/sulo/assets"
cp "$SULO_BUNDLE" "$HARNESS/app/src/sulo/assets/sulo-bundle.tar"

echo "==> APKs (lampara, Sulo)"
printf 'sdk.dir=%s\n' "${ANDROID_HOME:?}" > "$HARNESS/local.properties"
# Gates before an APK exists, so these failures never reach a device:
#  - lint: errors such as an API newer than minSdk (Android 12 crashed on readAllBytes, API 33);
#  - unit tests: Robolectric launch tests on the real Android UI framework (the console crashed
#    at launch on a null editable buffer).
(cd "$HARNESS" && ./gradlew --quiet lintLamparaDebug lintSuloDebug testLamparaDebugUnitTest \
    assembleLamparaDebug assembleLamparaRelease assembleSuloRelease) || {
  echo "lint, tests or build failed; reports under $HARNESS/app/build/reports/" >&2
  exit 1
}
mkdir -p "$ROOT/out"
# The APK to install (release: shrunk), and the debuggable one for emulator testing (run-as).
cp "$HARNESS/app/build/outputs/apk/lampara/release/app-lampara-release.apk" "$ROOT/out/lampara-spike.apk"
cp "$HARNESS/app/build/outputs/apk/lampara/debug/app-lampara-debug.apk" "$ROOT/out/lampara-debug.apk"
cp "$HARNESS/app/build/outputs/apk/sulo/release/app-sulo-release.apk" "$ROOT/out/sulo.apk"
(cd "$ROOT/out" && sha256sum lampara-spike.apk sulo.apk | tee lampara-spike.apk.sha256)

# The APKs on the local network, to download on the phone: out/ is served on port 8765 by the
# user service lampara-apk (started here if it is installed and stopped).
if systemctl --user cat lampara-apk.service >/dev/null 2>&1; then
  systemctl --user is-active --quiet lampara-apk.service || systemctl --user start lampara-apk.service
  ip_addr="$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n 's/.* src \([0-9.]*\).*/\1/p')"
  echo "==> On the phone (same Wi-Fi): http://${ip_addr:-<this-pc>}:8765/lampara-spike.apk"
  echo "==> Sulo: http://${ip_addr:-<this-pc>}:8765/sulo.apk"
fi
