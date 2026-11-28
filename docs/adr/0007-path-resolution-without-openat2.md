# ADR-0007: Confined path resolution on kernels without openat2

- Status: accepted (desktop: 63/63 checks across fast, fallback and device modes)
- Date: 2026-11-28

## Context

Rootfs confinement used `openat2(RESOLVE_IN_ROOT)` (Linux 5.6) and access checks used
`faccessat2` (Linux 5.8). The first test phone runs kernel 5.4 (Android 12), and Android's
app filter traps syscalls outside its allowlist with `SIGSYS`. Inside our `SIGSYS` handler
`SIGSYS` is blocked, so a platform trap there kills the process: the runtime must know, before
the guest runs, which of these calls it may use.

## Decision

- `runtime::probe` runs once per process, in the loader, after the platform handler is
  installed and outside any handler. It tries `openat2` and `faccessat2` on the root
  descriptor and records the answers. `LAMPARA_NO_OPENAT2=1` forces the fallbacks, so they are
  tested on every machine.
- Fast path (unchanged): one `openat2(RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS)`.
- Fallback: a component walk from the root descriptor, with the kernel's own rules: `..`
  never climbs above the root, an absolute symlink target restarts at the root, a relative one
  continues in place, at most 40 links are followed, and the final component is returned
  unresolved when the caller asked not to follow it or it does not exist yet (creation). The
  final open adds `O_NOFOLLOW`, since the walk already followed every link it should.
- Access checks without `faccessat2` use `faccessat` on the descriptor's `/proc/self/fd/N`
  link, which the kernel resolves to the same file.
- A guest's own `openat2` returns `ENOSYS` where the probe found it unusable, as the kernel
  would; glibc falls back to `openat`.

## Tests

`spikes/desktop-tests.sh` runs every runtime check three times: fast path; fallback forced;
and "device" (`android_like` trapping `rseq`, `clone3`, `openat2`, `faccessat2`, as the test
phone does). Confinement checks in each mode: `/etc/alternatives` absolute symlinks resolve
inside the rootfs, a link to a host file is not followed out, a symlink loop fails with
`ELOOP`, `..` cannot leave the root.

## Consequences

- The walk costs one `readlinkat` per component and one `openat` per directory: slower than
  `openat2` for deep paths. Measure on the device in M1; if it matters, cache resolved
  directory descriptors per process.
- The walk is not atomic against renames racing in the rootfs; acceptable for a
  compatibility layer inside the app sandbox (ADR-0005).
- Trailing-slash semantics ("must be a directory") are not enforced by the walk yet.
