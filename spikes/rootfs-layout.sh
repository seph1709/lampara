#!/bin/sh
# The layout Lampara gives a distro's root filesystem (ADR-0020), as the app sets it up:
# dev, proc, sys, storage and sdcard are empty, read-only directories, as in a container image. A path that
# reaches them inside the distro (/etc/mtab -> ../proc/self/mounts, a link to /dev/null)
# goes to the host's real tree (the runtime's path walk); being read-only, nothing can be
# created in them by mistake. dev/shm is the distro's own (Android has no /dev/shm).
# Usage: rootfs-layout.sh <rootfs>
set -e
root="$1"
[ -n "$root" ] && [ -d "$root" ] && [ "$(cd "$root" && pwd)" != / ] || { echo "usage: $0 <rootfs>" >&2; exit 2; }
for t in dev proc sys storage sdcard; do
  if [ -L "$root/$t" ]; then rm -f "$root/$t"; fi
  if [ -d "$root/$t" ]; then
    chmod u+w "$root/$t"
    # Anything but dev/shm is a leftover that hides nothing on the host: removed.
    find "$root/$t" -mindepth 1 -maxdepth 1 ! -name shm -exec rm -rf {} +
  else
    mode=$(stat -c %a "$root"); chmod u+w "$root"; mkdir "$root/$t"; chmod "$mode" "$root"
  fi
done
# Shared memory moved here and back while ADR-0020 was being made: keep what is there.
if [ -d "$root/run/shm" ] && [ ! -L "$root/run/shm" ]; then
  mkdir -p "$root/dev/shm"; cp -a "$root/run/shm/." "$root/dev/shm/" 2>/dev/null || true
  run_mode=$(stat -c %a "$root/run"); chmod u+w "$root/run"; rm -rf "$root/run/shm"; chmod "$run_mode" "$root/run"
fi
mkdir -p "$root/dev/shm"
chmod 1777 "$root/dev/shm"
chmod 0555 "$root/dev" "$root/proc" "$root/sys" "$root/storage" "$root/sdcard"
