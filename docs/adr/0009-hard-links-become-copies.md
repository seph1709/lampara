# ADR-0009: Hard links become copies where Android refuses them

- Status: accepted (reproduced and fixed on desktop; device result pending)
- Date: 2026-11-28

## Context

The M1 app's first install on the test phone (Huawei GOA-LX9, Android 12) downloaded and
verified Ubuntu Base, then busybox tar failed:
`tar: can't create hardlink 'usr/bin/perl5.38.2' to 'usr/bin/perl'`. Android's SELinux policy
denies `link` on app data files to apps (the reason proot carries a "link2symlink" mode).
Ubuntu archives and tools create hard links: the base tarball, `dpkg`, `cp -l`, `git`, `ln`.

## Decision

- The runtime's `linkat` (and x86_64 `link`) tries the real hard link first. On `EPERM` or
  `EACCES` it creates the new name as a copy: regular files by `sendfile` (or a 16 KB
  read/write loop), mode set with `fchmod` past the umask, partial copies removed; a symlink
  source is copied as a symlink with the same target; anything else stays `EPERM`.
- The app unpacks Ubuntu Base by running Ubuntu's busybox tar **inside** the new rootfs under
  the runtime (archive on stdin), so tar's hard links, ownership and paths get the runtime's
  answers, and the install exercises the same code as everything after it.
- The Android-like test filter answers `link`/`linkat` with `EPERM` (`SECCOMP_RET_ERRNO`),
  standing in for SELinux: plain busybox tar fails there exactly as on the phone (red), and
  tar under the runtime unpacks the whole image with `perl5.38.2` as an identical, working copy
  (green).

## Consequences

- Linked names are separate files: a later write through one name is not seen through the
  other, and disk use grows by the copy. Acceptable for package installs, where linked files
  are not modified in place. If a workload depends on shared inodes, the alternative is
  proot-style link2symlink (a hidden file plus symlinks); revisit with evidence.
- `stat` shows a link count of 1 on the copies.

## Addendum (2026-11-29): link counts

A copy has one link. Unix lock files depend on the count: shadow's tools (groupadd, useradd,
passwd, adduser) link a temporary file to the lock name and take the lock only if the file
then has 2 links. Under Android's refusal they gave up: "lock file already used (nlink: 1)".
Every package that adds a system user (dbus, openssh-client) failed to configure.

The runtime now remembers each copy made for a link together with its original, per process.
Stat results (`newfstatat`, `statx`, `fstat`) report one more link for both until either name
is unlinked. Checked in all three modes: groupadd and useradd create a group and a user; the
previous runtime fails in device mode.
