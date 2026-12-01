#!/bin/bash
# End-to-end checks of lampara-docker (ADR-0023) with the official docker CLI and compose, in
# a Debian root under the runtime with Android's seccomp allowlist (target/android_like).
#
#   spikes/docker-tests/run.sh ROOT [basics volumes networks compose build save-load]
#
# ROOT: a Debian system with docker-cli and docker-compose installed, and the engine built to
# ROOT/.lampara/lampara-docker. Each script starts the engine and stops unless the server
# answering is Lampara's (never a desktop's own Docker daemon). They pull from Docker Hub.
set -e
R=$(cd "$1" && pwd); shift
HERE=$(cd "$(dirname "$0")" && pwd)
TOP=$(cd "$HERE/../.." && pwd)
L=$TOP/target/x86_64-unknown-linux-gnu/release/gloader
AL=$TOP/target/android_like
mkdir -p "$R/root/docker-tests"
cp -r "$HERE"/. "$R/root/docker-tests/"
for t in "${@:-cli basics volumes networks compose build save-load}"; do
  for one in $t; do
    echo "######## $one"
    (cd "$R/root" && env -i PATH=/.lampara/override:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LANG=C.UTF-8 TERM=xterm \
      timeout 900 "$AL" "$L" --root "$R" /bin/bash "/root/docker-tests/$one.sh")
  done
done
