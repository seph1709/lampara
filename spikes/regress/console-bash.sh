#!/bin/sh
# The console's bash protocol (assets/bashrc) with Ubuntu's real bash and bashrc under the
# loader: `source ~/.bashrc` reloads it; each command's start (OSC 133;C), exit status
# (OSC 133;D;n) and directory (OSC 7) reach the terminal.
# usage: console-bash.sh <repo root> <loader> <rootfs>
set -u
cp "$1/spikes/android-harness/app/src/main/assets/bashrc" "$3/tmp/lampara-bashrc"
out="$(printf 'unalias ls\nsource ~/.bashrc\nalias ls >/dev/null && echo RELOADED\nfalse\ncd /tmp\n' |
  env -i HOME=/root PATH=/usr/bin:/bin TERM=xterm-256color "$2" --root "$3" /bin/bash --rcfile /tmp/lampara-bashrc -i 2>&1)"
rm -f "$3/tmp/lampara-bashrc"
esc="$(printf '\033')"; bel="$(printf '\007')"
case "$out" in *RELOADED*) ;; *) echo "FAIL: source ~/.bashrc did not reload it"; exit 1 ;; esac
case "$out" in *"${esc}]133;C${bel}"*|*"${esc}]133;C;"*) ;; *) echo "FAIL: no command-start mark"; exit 1 ;; esac
case "$out" in *"${esc}]133;D;1${bel}"*) ;; *) echo "FAIL: no status mark for false"; exit 1 ;; esac
case "$out" in *"${esc}]7;file://"*"/tmp${bel}"*) ;; *) echo "FAIL: no directory mark after cd /tmp"; exit 1 ;; esac
echo "console bash ok"
