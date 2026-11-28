#!/usr/bin/env bash
# Reference screens for recorded terminal output: each recording is replayed inside tmux
# (a mature terminal emulator) at 80x24 and its screen captured. tmux runs in Ubuntu under
# Lampara's loader, which also exercises tmux itself (ptys, a server process, Unix sockets).
#
# usage: reference.sh <loader> <rootfs with tmux> <dir of *.bin>   -> writes <name>.screen
set -euo pipefail
L="$1"; RFS="$2"; DIR="$3"
run() { env -i PATH=/usr/bin:/bin HOME=/root TERM=xterm-256color LANG=C.UTF-8 "$L" --root "$RFS" /bin/bash -c "$1"; }
for bin in "$DIR"/*.bin; do
  name="$(basename "$bin" .bin)"
  cp "$bin" "$RFS/tmp/rec.bin"
  run 'tmux -L ref -f /dev/null new-session -d -x 80 -y 24 "stty -echo; cat /tmp/rec.bin; sleep 5"
       sleep 1
       tmux -L ref capture-pane -p -t 0 > /tmp/ref.screen
       tmux -L ref kill-server'
  cp "$RFS/tmp/ref.screen" "$DIR/$name.screen"
  echo "$name: $(grep -c . "$DIR/$name.screen") non-empty lines"
done
rm -f "$RFS/tmp/rec.bin" "$RFS/tmp/ref.screen"
