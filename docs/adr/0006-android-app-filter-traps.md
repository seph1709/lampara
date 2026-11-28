# ADR-0006: Answer Android's own seccomp traps with ENOSYS

- Status: accepted (verified on a real device)
- Date: 2026-11-28

## Context

Every Android app runs under a seccomp filter installed by zygote. Syscalls outside its
allowlist raise `SIGSYS` (`SECCOMP_RET_TRAP`, data 0) instead of failing with an error. A
program with no `SIGSYS` handler dies.

First on-device run (Huawei GOA-LX9, Android 12 / API 31, kernel 5.4.86, arm64, 4 KB pages):
Ubuntu's `busybox-static` started through the loader died with exit status 159 (`SIGSYS`).
Reproduced on desktop with `spikes/platform-filter/android_like.c`.

Syscalls refused by Android 12's app filter, observed on that device:

| Number (arm64) | Syscall | Used by |
| --- | --- | --- |
| 99 | `set_robust_list` | glibc start-up (robust mutexes) |
| 293 | `rseq` | glibc start-up (restartable sequences) |
| 144 | `setgid` | busybox start-up; `apt` dropping privileges |
| 146 | `setuid` | busybox start-up; `apt` dropping privileges |

## Decision

- The loader installs the `SIGSYS` handler for every guest, with or without a rootfs, right
  after joining the session trampoline and before any call Android might refuse.
- Our own filter tags its traps (`SECCOMP_RET_TRAP | 0x4c4d`); the handler reads the tag from
  `si_errno`. Tagged: our trap, translate. Untagged: the platform's, answer `-ENOSYS`, as a
  kernel without that syscall would. glibc falls back for `rseq`, `set_robust_list` and
  `clone3`.
- `LAMPARA_DEBUG=1` prints each platform-refused syscall to stderr, so new devices tell us
  what they refuse.

## Results

On the device above: 5/5 self-tests pass (direct exec refused by Android; loader runs Ubuntu
busybox; shell loop with exit status 7; `uname`; 20/20 starts, ~6 ms each including the Java
process spawn). On desktop under the Android-like filter: static busybox and the full
runtime with the Ubuntu rootfs pass (`spikes/desktop-tests.sh`, 27/27).

## Consequences

- `ENOSYS` is wrong for identity syscalls: `apt` treats a failed `setuid`/`setgid` as fatal.
  M2 adds fake identity: the runtime answers the `set*id`/`setgroups` family with success and
  tracks the guest's ids for the `get*id` calls (fakeroot-style).
- If Android traps a syscall the runtime itself needs from inside the handler, the process
  dies (`SIGSYS` is blocked while the handler runs). The runtime must probe such calls at
  start-up, outside the handler. First case: `openat2` needs Linux 5.6, and this device runs
  5.4, so `--root` needs a userspace path resolver as a fallback (planned).
- Each new device or Android version is checked with the self-test APK; its debug lines extend
  the table above.

## Addendum (2026-11-28): pass-through calls

The handler passes some calls through unchanged (relative paths). A pass-through of a newer
syscall that Android refuses (`faccessat2` from bash's `test -r` with a relative path) raised
the platform's `SIGSYS` inside our handler and killed `apt-key` on a fresh rootfs under the
Android-like filter. `pass()` now answers `ENOSYS` for every newer syscall the start-up probe
found unusable (`openat2`, `faccessat2`, `statx`, `renameat2`, `fchmodat2`). Tests: a
relative-path access check in every mode, and the app's full fresh-install flow (busybox tar
unpack, `apt-get update`, `apt-get install`) under the Android-like filter.
