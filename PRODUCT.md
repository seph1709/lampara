# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Developers who already know Linux and want real Ubuntu tools on their Android phone: `apt`,
compilers, `git`, scripting, SSH. They type commands, read dense output, and expect speed; they
do not need explanations of what a shell is. Confirmed primary user (2026-11-28).

## Product Purpose

Lampara runs unmodified Ubuntu (24.04 LTS) programs on Android at native speed, with no root
and no proot. The app installs Ubuntu Base on first run and gives a terminal into Ubuntu's own
`bash`. Success: a developer installs packages and runs real workloads on the phone as they
would on a Linux machine, and it feels like a native app.

## Positioning

Real Ubuntu at native speed without root: Lampara's own loader starts unmodified Ubuntu
binaries, and an in-process runtime intercepts only the system calls that use paths (ordinary
syscalls run untouched). proot-based apps intercept every syscall; Termux is fast but not
Ubuntu. Measured so far: CPU-bound work at native speed; untrapped syscalls cost nothing extra.

## Operating Context

One-handed and two-handed phone use, on-screen keyboard, often short sessions. Long-running
commands (`apt`, builds) whose output must stay readable while it streams. The terminal is the
whole product surface; the developer's attention is on the command and its output.

## Capabilities and Constraints

- First run: download Ubuntu Base 24.04 (verified against Canonical's SHA-256), unpack, set DNS.
- Console into `bash` running under the runtime; current I/O is pipes, not a terminal, so
  full-screen programs (vim, top) and Ctrl-key handling wait for the terminal engine (M3).
- Built-in actions: diagnose (on-device conformance suite), restart shell, clear.
- Android 10+ (API 29), arm64 and x86_64. Tested on a Huawei GOA-LX9 (Android 12).
- Terminal-first screen: the terminal fills the screen, extra keys above the keyboard,
  shortcuts and settings in one menu (confirmed 2026-11-28).

## Brand Commitments

- Name: Lampara (Filipino for "lamp").
- Identity: highly optimized, extremely fast, fully functional. Rule: keep it simple (KISS).
- The interface should feel familiar to Termux users while being its own product, not a copy
  of Termux's look.

## Evidence on Hand

Device results and measurements in `docs/adr/` and `README.md`. No screenshots of the app yet,
no testimonials, no users beyond the developer; do not invent any.

## Product Principles

1. The terminal is the product: nothing competes with the command and its output.
2. Speed is felt, not claimed: no waiting, no jank, output never fights the reader.
3. Familiar where habits exist (terminal conventions, Android navigation), distinct in identity.
4. Simple first: fewest controls on screen; everything else one tap away.
