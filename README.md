# Lampara

**Real Linux distributions on Android, at native speed. No root, no proot.**

Lampara runs unmodified Linux programs (`bash`, `apt`, `gcc`, `python3`, `git`, `docker`,
whole desktops) directly on the phone's CPU. Its own ELF loader starts each program, and a small
in-process runtime intercepts only the system calls that name file paths. Every other system
call goes straight to the kernel, untouched.

> *Lampara* is Filipino for "lamp".

## Why

| | proot-based apps | Termux | Lampara |
| --- | --- | --- | --- |
| Runs a real distribution's binaries | yes | no (own package set) | yes |
| Needs root | no | no | no |
| Cost per ordinary syscall | ptrace stop on every call | none | none |
| Cost per path syscall | ptrace stop | none | in-process seccomp trap (~2-5 µs) |

Measured on desktop x86_64 against the same Ubuntu run natively: CPU-bound work runs at 0.99x,
untrapped syscalls such as `read` cost nothing extra, and `find /usr` takes ~140 ms against 76 ms
natively ([ADR-0021](docs/adr/0021-native-speed.md)).

## Features

- **Distributions:** Ubuntu 24.04 LTS, Debian 13, Fedora, Rocky Linux 9, openSUSE Tumbleweed,
  Arch Linux, Alpine Linux, Void Linux and Kali Linux. Images are downloaded and checked against
  their published SHA-256 or PGP signature, then unpacked by the app.
- **A real terminal:** pseudo-terminal plus an xterm-compatible emulator with 24-bit colour, the
  alternate screen and bracketed paste. vim, htop, tmux and job control work
  ([ADR-0014](docs/adr/0014-a-real-terminal.md)).
- **Root inside the distribution:** `apt install`, `dpkg`, `sudo` and file ownership behave as on a
  PC. Root identity is emulated for the app's own files
  ([ADR-0008](docs/adr/0008-fake-identity-and-filesystem-changes.md),
  [ADR-0013](docs/adr/0013-root-is-emulated-for-the-apps-own-files.md)).
- **Graphical desktops:** a native Wayland compositor inside the app, with Xwayland for X11
  desktops such as XFCE. No VNC and no second app
  ([ADR-0022](docs/adr/0022-native-display-server.md)).
- **Docker:** `lampara-docker` serves Docker's API on `/run/docker.sock`, so the official `docker`
  CLI and `docker compose` work unchanged. It pulls images from registries and runs containers
  in a runtime-level `chroot` ([ADR-0023](docs/adr/0023-docker-engine.md)).
- **Phone hardware:** Android's own `/system` and `/vendor` trees are visible, so programs can
  load the phone's Vulkan driver ([ADR-0024](docs/adr/0024-androids-own-trees.md)). One virtual
  gamepad is fed by the on-screen controller or a Bluetooth pad
  ([ADR-0025](docs/adr/0025-a-game-controller-for-games.md)).
- **Two architectures:** arm64 and x86_64, Android 10+ (API 29).

## How it works

```text
Android app process (untrusted_app, no root)

  libgloader.so   maps the guest ELF and its ld.so into anonymous memory,
                  installs a seccomp filter that traps path syscalls

  guest program   unmodified bash, apt, python3, ...
     read, write, mmap, futex, ...  ->  kernel, untouched
     openat, stat, execve, ...      ->  SIGSYS  ->  runtime translates the path
                                                    into the rootfs  ->  kernel
```

Each design decision has its own record in [`docs/adr/`](docs/adr/). Good starting points:
[ADR-0001](docs/adr/0001-own-elf-loader-in-anonymous-memory.md) (the loader),
[ADR-0004](docs/adr/0004-in-process-seccomp-trap.md) (the trap) and
[ADR-0018](docs/adr/0018-where-android-differs-from-the-desktop.md) (where Android differs
from a desktop).

## Repository layout

```text
crates/
  syscall-abi/   raw syscalls, numbers and constants for aarch64 and x86_64 (no libc)
  loader/        libgloader.so: the ELF loader; src/runtime/ is the guest runtime
                 (seccomp filter, SIGSYS handler, path translation, emulated devices)
docs/adr/        architecture decision records
spikes/
  android-harness/  the Android app (Java + JNI): terminal, display server, installer
  guest/            programs that run inside the distribution (lampara-docker, helpers)
  display/          Wayland protocol code generator
  desktop-tests.sh  loader and runtime checks on desktop Linux against real Ubuntu binaries
  build-apk.sh      builds the APK for arm64 and x86_64
  regress/          regression programs and benchmarks
```

## Build

Requires the Rust toolchain pinned in `rust-toolchain.toml`, the Android NDK, `cargo-ndk`,
and the Android SDK for the APK.

```sh
# Desktop Linux: fast feedback, since the loader only uses Linux syscalls
cargo build -p loader --target x86_64-unknown-linux-gnu
spikes/desktop-tests.sh            # LAMPARA_NET_TESTS=1 adds apt against Ubuntu's archive

# Android libraries
cargo ndk -t aarch64-linux-android -P 29 build -p loader --release
cargo ndk -t x86_64-linux-android  -P 29 build -p loader --release

# The APK (written to out/)
spikes/build-apk.sh
```

Syscall numbers for both architectures are checked against `libc` at compile time
(`cargo test -p syscall-abi`).

## Status

Early and moving fast. Tested on a Huawei GOA-LX9 (arm64, Android 12) and desktop x86_64.
Download the APK from [Releases](https://github.com/seph1709/lampara/releases) (no Play Store yet), or
build it yourself. Expect rough edges and file issues
for anything that breaks.

## License

[MIT](LICENSE). Bundled third-party code keeps its own license: JetBrains Mono (SIL OFL 1.1,
[`JetBrainsMono-OFL.txt`](spikes/android-harness/app/src/main/assets/fonts/JetBrainsMono-OFL.txt))
and zstd (BSD, [`LICENSE`](spikes/guest/docker/third_party/zstd/LICENSE)).
