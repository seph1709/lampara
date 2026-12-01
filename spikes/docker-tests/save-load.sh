#!/bin/bash
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
v=$(docker version --format '{{.Server.Version}}' 2>&1)
case "$v" in *lampara*) ;; *) echo "ABORT"; kill %1; exit 1;; esac
docker save demo:1 -o /tmp/demo.tar && ls -la /tmp/demo.tar | awk '{print $5}' && tar -tf /tmp/demo.tar | head -5
docker rmi demo:1 >/dev/null && docker load -i /tmp/demo.tar && docker run --rm demo:1 | head -1
docker export $(docker create alpine) | docker import -c 'CMD ["echo","imported-ok"]' - imp:1 | cut -c1-20
docker run --rm imp:1
kill %1
