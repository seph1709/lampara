# ADR-0021: Toward native speed

Status: accepted

## Context

Measured on the desktop (x86_64, 4.2 GHz) against the same Ubuntu run natively (chroot), with
the Android-like filter for phone numbers:

| | native | before | after |
|---|---|---|---|
| `fstatat` relative to a directory (find, git, tar) | 0.40 µs | 13.8 / 19.4 µs | 1.9 µs |
| `fstatat` absolute | 0.43 µs | 7.7 / 12.8 µs | 3.0 / 5.3 µs |
| `read` (never trapped) | 0.11 µs | 0.19 / 0.23 µs | 0.17 / 0.21 µs |
| start a program (`/bin/true`) | 279 µs | 532 / 576 µs | 487 / 533 µs |
| `find /usr` | 76 ms | 471 / 683 ms | ~140 ms |

The floor of trap-and-emulate on this machine: an empty SIGSYS round trip is 1.08 µs, with one
`stat` in the handler 1.56 µs (spikes/regress/bench_stat.c, bench_paths.c).

## Decision

- **The loader's memcpy/memmove/memset are assembly** (rep movsb/stosb; arm64 ldp/stp). The
  byte-wise loops were written for a few small buffers; the runtime now builds every path in
  4 KiB buffers, and those loops were ~5 µs of a 7.8 µs trap.
- **One-name relative paths use the kernel's own lookup** (stat, statx, open): the directory
  is already inside the rootfs and one name cannot climb out or cross an inner symlink. Only a
  final symlink to follow (its target belongs to the rootfs), names the runtime stands in for,
  and EACCES (root override) take the full route.
- **The component walk opens directories first** (Android, no openat2): one syscall per
  directory, a link read only when the open says "not a directory".
- **Signal calls trap only when they matter**: `rt_sigaction` for SIGSYS or when installing a
  handler (its mask is cleaned); `rt_sigprocmask` unless it is a query or SIG_UNBLOCK. glibc's
  posix_spawn resets 64 handlers in every child: ~130 µs per program start.
- **The filter is a binary search on the syscall number** (log n compares, 32-bit `JA` for
  the long hops), not a linear list that every untrapped call walked: Android's 5.10 kernels
  have no seccomp action cache, so every call runs the filter.
- **Code is mapped from the file**, executable, like ld.so maps libc (Android refuses
  `execve` of app files, not executable mappings of them): no copy per start, and the page
  cache shares code between processes. A device that refuses such a mapping gets the copy.

## Consequences

Path-heavy work is 2–5x native instead of 20–35x; ordinary computation was already native.
What remains per trap is the signal round trip itself; per program start, the loader's
re-entry (~100 µs: a larger binary to exec, root and feature probing, loading ld.so).
Next candidates: pass probe results and the root descriptor across exec; avoid trapping
read/write for the netlink emulation (it made them uncacheable on newer kernels).
