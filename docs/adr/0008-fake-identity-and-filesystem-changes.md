# ADR-0008: Fake identity and translated filesystem changes

- Status: accepted (desktop: 93/93 with network tests, in fast, fallback and device modes)
- Date: 2026-11-28

## Context

`apt` and `dpkg` expect to run as root, drop to the `_apt` user with `setgroups`/`setgid`/
`setuid`, `chown` what they unpack, and create, rename, link and remove files all over the
tree. Android 12 refuses the real `setuid`/`setgid` to apps (ADR-0006), and the app's files
belong to the app's uid. Until now, changes through absolute paths were refused (`EROFS`).

## Decision

**Identity (fakeroot-style, `runtime/identity.rs`).** Guests start as uid/gid 0. The
`set*id` family succeeds and is remembered per process (inherited by `fork`; passed to the
next loader on `execve` as `--ids r:e:s:r:e:s`); `get*id`, `getres*id`, `getgroups` return
the remembered values; `setfs*id` returns the previous value; `chown`, `fchown`, `fchownat`,
`lchown` succeed without changing anything. Our filter is installed after Android's, and for
two traps of equal precedence the kernel keeps the most recent filter's, so our tagged trap
wins over Android's refusal of `setuid`.

**Filesystem changes.** Each absolute path argument is resolved inside the rootfs to a
directory descriptor and final name (the component walk, ADR-0007), then the matching `*at`
syscall runs there: `mkdirat`, `mknodat`, `unlinkat`, `renameat`/`renameat2`, `linkat`,
`symlinkat`, `fchmodat`, `utimensat`, `truncate` (through `ftruncate`). Legacy x86_64 calls
map to their `*at` forms. Symlink targets are stored exactly as written; only the link's
location is translated. Relative paths keep the guest's own descriptor.

**Inside the handler, only syscalls every Android allows.** `statx` and `renameat2` are
probed at start-up (ENOSYS = unusable); `fchmodat2` is emulated with `fchmodat`, returning
`EOPNOTSUPP` for a symlink as Linux does.

**`readlink` by name.** It resolves the parent and reads the link by name, so a non-link
answers `EINVAL`. The earlier empty-name read on an `O_PATH` descriptor answered `ENOENT`,
which made glibc's `realpath` fail (found by `apt-get update`).

## Results

On an Ubuntu 24.04 rootfs, desktop x86_64: `apt-get update` (35.8 MB of indexes in 7 s);
`apt-get install hello`; `apt-get install gcc libc6-dev` (all maintainer scripts and
triggers, 16 s); a threaded C program compiled with gcc 13.3 and run, all inside the rootfs.
`su nobody`, `id`, `mv`/`ln -s`/`chmod`/`rm -r` on absolute paths, host files untouched.

Bug found by the device-mode tests and fixed: the component walk leaked the intermediate
directory descriptors on success (4,016 after 2,000 lookups), which pushed `apt` past
`FD_SETSIZE`. A regression test now counts descriptors after 2,000 lookups.

## Consequences

- Ownership is not recorded: `stat` shows the app's uid, and `chown` is forgotten. M2's
  metadata store records owner, group and mode bits that the app's filesystem cannot hold.
- Supplementary groups reset to the primary group on `execve`.
- Network tests (`LAMPARA_NET_TESTS=1`) download from Ubuntu's archive and are off by default.
