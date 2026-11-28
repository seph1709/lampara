# ADR-0004: In-process seccomp trap for path syscalls

- Status: accepted (cost measured on desktop x86_64; on-device measurement pending)
- Date: 2026-11-28

## Context

Guest programs use Ubuntu paths (`/usr/lib/...`) that only exist inside the rootfs folder.
Without root we cannot bind-mount or chroot, so path-taking syscalls must be rewritten.
proot does this with ptrace, stopping the process on every syscall (two context switches
each). Lampara's identity is speed: non-path syscalls must cost nothing extra.

## Decision

Each guest process installs a seccomp-bpf filter (inherited across `fork`) that:

- returns `SECCOMP_RET_ALLOW` for every syscall that takes no path, decided from the syscall
  number alone;
- returns `SECCOMP_RET_TRAP` for path syscalls, unless the call comes from the runtime's own
  code (checked by instruction pointer), in which case it is allowed.

The `SIGSYS` handler, in the same thread, translates the path, issues the real syscall and
writes the result into the saved registers. No second process, no context switch.

## Measurements (spikes/trap-cost, i7-10750H, Linux 7.0, best of 5 x 200,000 calls, 3 runs)

| Case | Cost per call |
| --- | --- |
| `getpid`, no filter | 90-91 ns |
| `getpid`, allow-all filter (stand-in for zygote's filter in every Android app) | +18.7 to +19.8 ns |
| `getpid`, our filter on top of that | **+0 ns** (within +-0.5 ns noise) |
| Trapped call through the `SIGSYS` handler, on top of the zygote stand-in | **+1.22 us** |

Why non-path syscalls are free: since Linux 5.11 the kernel caches "always allow" per syscall
number for filters whose decision does not depend on arguments. Our decision for non-path
syscalls depends only on the number, so the cache bypasses our filter. The ~19 ns of slower
syscall entry is caused by having *any* filter, and every Android app already has zygote's.

## Consequences

- Plan target "0 ns added to non-path syscalls" holds on Android-like conditions; on a kernel
  older than 5.11 (some Android 10-11 devices) each syscall runs the filter: keep the filter's
  non-path branch short (syscall number checks first, a binary search over numbers).
- Plan target "trapped <= 1.5 us" holds with ~0.3 us margin on this CPU. The handler here uses
  glibc's `syscall()`; the real runtime uses inline syscalls and no locks or allocation.
- The filter must decide on the syscall number before reading arguments or the instruction
  pointer, or the cache no longer applies.
- Inherited filters stack on every `execve`; the runtime must install its filter once per
  process tree and keep its code at an address the inherited filter recognises.
