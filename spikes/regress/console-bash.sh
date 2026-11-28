#!/bin/sh
# The console's bash protocol (assets/bashrc, --noediting) with Ubuntu's real bash and bashrc:
# commands are not echoed back, `source ~/.bashrc` reloads it, markers carry exit statuses.
# usage: console-bash.sh <repo root> <loader> <rootfs>
set -u
cp "$1/spikes/android-harness/app/src/main/assets/bashrc" "$3/tmp/lampara-bashrc"
out="$(printf 'unalias ls\nsource ~/.bashrc\nalias ls >/dev/null && echo RELOADED\nfalse\n' |
  env -i HOME=/root PATH=/usr/bin:/bin "$2" --root "$3" /bin/bash --noediting --rcfile /tmp/lampara-bashrc -i 2>&1)"
rm -f "$3/tmp/lampara-bashrc"
case "$out" in *"unalias ls"*) echo "FAIL: commands echoed back"; exit 1 ;; esac
case "$out" in *RELOADED*) ;; *) echo "FAIL: source ~/.bashrc did not reload it"; exit 1 ;; esac
case "$out" in *"$(printf '\036')1$(printf '\037')"*) ;; *) echo "FAIL: no status marker for false"; exit 1 ;; esac
case "$out" in *'#'*) echo "FAIL: a visible prompt reached the output"; exit 1 ;; esac
echo "console bash ok"
