# Lampara

Real Ubuntu on Android, at native speed. No root, no proot.

Lampara runs unmodified Ubuntu programs (`bash`, `apt`, `gcc`, `python3`, `git`) directly on the
phone's CPU. Its own ELF loader starts each program, and a small in-process runtime intercepts
only the system calls that use file paths; every other system call goes straight to the kernel.

**Identity:** highly optimized, extremely fast, fully functional. **Rule:** keep it simple.
**Role:** the core engine that later projects build on.

Status: M0, feasibility spikes. See the [engineering plan](https://claude.ai/artifact/S9Be7WTnuW1WXHkVUP1v8e).

## Layout

```text
crates/
  syscall-abi/   raw syscalls, numbers and constants for aarch64 and x86_64 (no libc)
  loader/        libgloader.so: maps a guest ELF into anonymous memory and starts it;
                 src/runtime/ is the guest runtime (seccomp filter + SIGSYS path translation)
docs/adr/        architecture decision records
spikes/
  android-harness/  minimal app that runs spikes in the real app security domain
  run-spike.sh      build, install and run a spike on the connected device or emulator
  desktop-tests.sh  loader checks on desktop Linux against real Ubuntu binaries
  trap-cost/        measures the cost of the in-process seccomp trap
```

## Build

Requires the toolchain pinned in `rust-toolchain.toml`, the Android NDK and `cargo-ndk`.

```sh
# Desktop Linux (fast feedback; the loader only uses Linux syscalls)
cargo build -p loader --target x86_64-unknown-linux-gnu
target/x86_64-unknown-linux-gnu/debug/gloader /path/to/static-program args...

# Android
cargo ndk -t x86_64-linux-android -P 29 build -p loader --release
cargo ndk -t aarch64-linux-android -P 29 build -p loader --release

# On a device or emulator, inside a real app. The project's emulator is `lampara-api35`
# (Android 15, x86_64, Pixel 6 profile, 2 GB RAM, 4 cores):
#   emulator -avd lampara-api35 &
spikes/run-spike.sh spikes/fixtures/amd64/pkg/usr/bin/busybox loader echo hello
```

## Spike results

| Spike | Desktop x86_64 | Android x86_64 (emulator) | Android arm64 (Huawei GOA-LX9, Android 12) |
| --- | --- | --- | --- |
| 1. Static Ubuntu binary (`busybox-static`) through the loader | pass | blocked (see below) | **pass** (M0 loader gate: GO) |
| 1b. Static-PIE glibc program | pass | blocked | pending |
| 2a. Dynamic programs (`bash`, `python3`) with their `ld.so` | pass | blocked | pending |
| 2b. `--root`: Ubuntu 24.04 rootfs, `..` and absolute symlinks confined (`openat2`) | pass | blocked | pending |
| 3. Cost of the seccomp trap (ADR-0004) | allowed +0 ns, trapped +1.22 us | blocked | pending |
| 4. Guest runtime: libraries, exec chains, `cd`, scripts, signals, threads, `dpkg` (ADR-0005) | pass | blocked | pending |
| 6. Android's own filter traps answered with ENOSYS (ADR-0006) | pass (android-like filter) | blocked | **pass** |
| 7. Confined paths without `openat2`/`faccessat2` (kernel < 5.6, ADR-0007) | pass (fallback + device modes) | blocked | pending (needs M1 rootfs on device) |
| 8. `apt-get update` / `install gcc`, compile and run C; fake root identity; file changes (ADR-0008) | **pass** | blocked | pending (M1 APK) |
| 9. M1 on device: download + verify + unpack Ubuntu Base, console into Ubuntu bash (`Lampara Ubuntu` app) | flow pass (fresh install, device mode) | blocked | install, `os`, `apt-get update` download **pass**; rename fixed, retest |
| 10. Every kernel path syscall translated or refused; on-device **diagnose** suite (ADR-0010) | pass (audit + coverage in 3 modes) | blocked | **ready to test** |
| 5. Workloads vs native: CPU-bound / fork+exec (target <= 1.5x) | 0.99x / **1.74x** | blocked | pending |

Syscall numbers for both architectures are checked at compile time against `libc`
(`cargo test -p syscall-abi`; `cargo ndk -t aarch64-linux-android test --no-run -p syscall-abi`).
Desktop checks run with `spikes/desktop-tests.sh` (103 checks; 116 with `LAMPARA_NET_TESTS=1`,
which adds `apt` against Ubuntu's archive and the app's fresh-install flow). Runtime checks run in fast, fallback and device modes. Device checks: install
`out/lampara-spike.apk` (built by `spikes/build-apk.sh`) and open it; no PC needed. Next optimization: program
start-up, dominated by copying program images (~0.4 ms per MB per start, ADR-0005).

**Open: emulator.** `lampara-api35` (Android 15, x86_64) boots its kernel and Android services,
then shuts itself down after about 20 seconds, under every launch method tried (tool
background task, `systemd-run`, foreground, headless, 1 GB RAM, Gradle daemons stopped). The
host's swap was 99% full at the time. Next step: free host memory or reboot, then launch
`emulator -avd lampara-api35` from a desktop terminal and run `spikes/run-spike.sh`.
