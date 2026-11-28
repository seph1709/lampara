# ADR-0010: Close bug classes, not instances

- Status: accepted
- Date: 2026-11-28

## Context

Every device run of the M1 app found one more bug, and each one belonged to a class the
desktop tests could not see:

| Class | Device bugs | Why the desktop missed it |
| --- | --- | --- |
| A path syscall not translated | `statfs` (apt's free-space check: "statvfs ENOENT") | The desktop host is Ubuntu: the untranslated call found the host's own `/var/...` and passed |
| arm64 differs from x86_64 | `rename` → EINVAL (fifth register read as flags) | glibc uses `rename` on x86_64 but `renameat` on arm64 |
| Android refuses what Linux allows | hard links, `rseq`, `setuid`, `faccessat2` pass-through | No SELinux or app filter on a desktop |

One fix per device round trip is slow and leaves the rest of each class waiting.

## Decision

1. **Every path syscall has a decision, enforced.** `spikes/audit-path-syscalls.py` lists all
   75 Linux syscalls that take a path (plus `bind`/`connect`, whose Unix-socket address holds
   one) and fails unless each is in the runtime's trap list. Each is translated, or refused the
   way Linux answers an unprivileged process or an older kernel:
   - translated: the file calls, `statfs`, the xattr family, `inotify_add_watch`, `execveat`
     (and `/proc/self/fd/N`, glibc's `fexecve` fallback), Unix-socket `bind`/`connect`, x86_64
     `utime`/`utimes`/`futimesat`;
   - `EPERM`: `chroot`, `mount`, `umount2`, `pivot_root`, `swapon`, `swapoff`, `acct`,
     `quotactl`, `fanotify_mark`;
   - `EOPNOTSUPP`: `name_to_handle_at`; `ENOSYS`: the new mount API, the `*xattrat` and
     `file_*attr` calls, `uselib`.
2. **Coverage that the host cannot fake.** `spikes/regress/path_coverage.c` calls every path
   syscall on `/.lampara-only/...`, a directory that exists only in the rootfs; any `ENOENT`
   is an untranslated call. It runs in fast, fallback and device modes.
3. **Numbers checked against the kernel's at build time** (`syscall-abi/src/abi_check.rs`,
   against `libc`), and every rewritten call audited for arguments past its arity, with a
   regression test that puts junk in the fifth register (`spikes/regress/renameat_garbage.c`).
4. **Android checked on Android, all at once.** The APK carries the coverage and regression
   programs (static, built with the NDK for each ABI) and `diagnose.sh`; the console's
   **diagnose** button runs 16 checks inside the installed Ubuntu, with `LAMPARA_DEBUG=1` so
   every syscall Android refuses is listed. One run reports every problem.
5. **The test runner cannot skip checks silently.** `desktop-tests.sh` stops with an error on
   a mistake in the script itself (an ERR trap), after a misplaced check went unrun.

## Consequences

- A new kernel path syscall fails the audit until it gets a decision.
- Known gaps, each with a check to add before it is closed: `getsockname`/`getpeername` and
  `/proc/self/fd` links report host paths; Unix-socket paths are not confined against symlinks
  inside the rootfs; `sendto`/`sendmsg` to a Unix-socket path are not translated (relative
  and `/dev/log` work).

## Addendum (2026-11-28): /proc files Android refuses

On the phone, `uptime` failed: "Cannot get system uptime: Permission denied". Android's
SELinux policy refuses apps some `/proc` files (`/proc/uptime`; on most devices also
`/proc/stat`, `/proc/loadavg`, which `top`, `htop`, `w`, `ps` read). `runtime/procfs.rs`
stands in for `/proc/uptime`, `/proc/loadavg`, `/proc/stat` and `/proc/version` when opening
them is refused: content built from the boot clock, `sysinfo`, `uname` and the CPU affinity
mask, served from an unlinked scratch file in the rootfs. On desktop the shim's uptime and
load averages equal the kernel's. `LAMPARA_SHIM_PROC=1` forces it; checked in every mode and in
the device diagnose suite. Per-CPU times and context switches, which Android hides, read 0.
