# ADR-0020: Paths that reach /proc, /dev or /sys from inside the distro

Status: accepted

## Context

A guest path spelled `/proc/...`, `/dev/...` or `/sys/...` goes to the host's tree (ADR-0003).
But distros also reach those trees through links inside their own files: `/etc/mtab` is a
link to `../proc/self/mounts` (Arch, Debian, Ubuntu), tools create links to `/dev/null`, and
`/etc/../proc/...` is a valid spelling. The runtime resolved all of these inside the rootfs,
where `dev`, `proc` and `sys` are empty directories: pacman failed with "could not determine
filesystem mount points", and writing through a link to `/dev/null` created a regular file
named `dev/null` in the rootfs.

A first attempt made the rootfs's `dev`, `proc` and `sys` links to `/dev`, `/proc`, `/sys`.
Tools that resolve paths themselves, one component at a time (systemd's chase), read those as
links to themselves and failed with ELOOP. It was reverted.

## Decision

- The rootfs keeps `dev`, `proc` and `sys` as empty directories, as a container image does,
  made read-only (0555); `dev/shm` stays the distro's own (Android has none).
- The runtime's path walk, when it stands at the rootfs's root and the next component is
  `proc`, `sys`, or `dev` (other than `dev/shm`), hands the rest of the path to the host: by
  whatever route it got there (a link's target, absolute or relative, or `..`). An open there
  gets the same /proc stand-ins as a spelled path (`/etc/mtab` reads the distro's mount table).
- The `openat2(RESOLVE_IN_ROOT)` fast path cannot see this; a path through those directories
  fails there (ENOENT, or EACCES for a create, since they are read-only), and only those
  failures are retried with the walk. Ordinary paths pay nothing.
- `spikes/rootfs-layout.sh` makes the layout for tests; the app does the same for every
  distro, and on existing installs.

## Consequences

Links into the host trees behave as on Linux, for every syscall the walk serves. Nothing can be
created in the rootfs's `dev`, `proc` or `sys` by accident. Tools that walk paths themselves see
ordinary empty directories, as in a container.
