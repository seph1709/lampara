# ADR-0005: One syscall trampoline per session; runtime inside the loader

- Status: accepted (desktop x86_64: 24/24 checks; on-device pending)
- Date: 2026-11-28

## Context

The seccomp filter (ADR-0004) must let the runtime's own path syscalls through while
trapping the guest's. Filters are inherited across `fork` and `execve` and cannot be removed;
installing one per `execve` would stack filters without limit. The loader is a static PIE
loaded at a random address on every `execve`, so "allow calls from the loader's code" cannot
be expressed by a filter installed earlier in the process tree.

## Decision

- The first loader of a session picks a random page (inside a 39-bit address space, the
  smallest arm64 Android uses), writes `syscall; ret` (`svc 0; ret`) there, and installs the
  filter: trapped syscall numbers are allowed only when the instruction pointer is in that
  page.
- Every syscall the loader and runtime make goes through that page once it exists
  (`syscall_abi::use_trampoline`; one load and a predictable branch).
- When a guest calls `execve`, the handler re-enters the loader with
  `--root <dir> --tramp <hex>`; the new loader maps the same page at the same address before
  it makes any trapped syscall, then reinstalls the `SIGSYS` handler. The filter is never
  installed twice.
- The runtime is part of the loader binary (`crates/loader/src/runtime/`): one executable to
  ship, one place for the syscall layer.

Handler rules: absolute paths resolve inside the rootfs with `openat2(RESOLVE_IN_ROOT)`;
relative paths and `/proc`, `/dev`, `/sys` pass through; `getcwd` and `/proc/self/exe` answer
the guest's view; `#!` scripts run their interpreter through the loader; the guest cannot
block or replace `SIGSYS`; calls that change the filesystem through an absolute path return
`EROFS` until translated (fail closed: host files are never touched).

## Measurements (desktop x86_64, i7-10750H, release build)

| Workload | Native | Lampara | Ratio |
| --- | --- | --- | --- |
| `seq 2M \| sort -n` (CPU bound) | 503 ms | 497 ms | 0.99x |
| 300 x fork+exec `/bin/true` from bash | 122 ms | 212 ms | 1.74x |

Per program start (each including ~400 us of the shell's own fork/exec):

| Layer | Added |
| --- | --- |
| Loader, small dynamic program (copies program + `ld.so`) | +105 us |
| Runtime setup (trampoline, handler, translated library opens) | +220 us |
| Loader, 2 MB static busybox | +830 us |

## Consequences

- CPU-bound work runs at native speed, as designed.
- fork+exec misses the plan's 1.5x target: start-up cost is dominated by copying program
  images (~0.4 ms per MB, every start; ADR-0001). Next optimization: a session-wide cache that
  copies each binary once into a sealed `memfd` and maps it into every process. Whether
  Android lets an app map `memfd` memory executable is added to the M0 device checks; the
  fallback is caching only the hottest binaries and making the copy lazy.
- Runtime setup (+220 us) has two `readlink`s and several trapped opens per start; both can
  be passed down from the parent loader instead of rediscovered.
- Known gaps, each with a test to add before it is closed: bad guest pointers fault inside
  the handler instead of returning `EFAULT`; relative paths through absolute symlinks are
  resolved by the kernel (can leave the rootfs); `/proc/self/fd/N` shows host paths; file
  mutations through absolute paths are refused (`EROFS`) until translated; `argv[0]` of an
  exec'd program becomes its path.
