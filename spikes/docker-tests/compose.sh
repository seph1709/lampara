#!/bin/bash
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
v=$(docker version --format '{{.Server.Version}}' 2>&1)
case "$v" in *lampara*) ;; *) echo "ABORT"; kill %1; exit 1;; esac
for c in $(docker ps -aq); do docker rm -f $c >/dev/null; done
cd "$(dirname "$0")/compose-app"
echo "== up"; timeout 200 docker compose up -d 2>&1 | tail -12
echo "== ps"; docker compose ps --format '{{.Service}} {{.State}} {{.Status}}' 2>&1
sleep 3
echo "== http"; (exec 3<>/dev/tcp/127.0.0.1/18100 && printf 'GET / HTTP/1.0\r\n\r\n' >&3 && tail -1 <&3) 2>&1
echo "== logs worker"; docker compose logs --no-log-prefix worker 2>&1 | tail -2
echo "== exec"; docker compose exec -T web sh -c 'getent hosts cache || nslookup cache 2>&1 | tail -2'
echo "== health"; docker inspect capp-cache-1 --format '{{.State.Health.Status}} {{len .State.Health.Log}}'
echo "== top"; docker top capp-cache-1 | head -2 | cut -c1-90
echo "== stats"; docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}} {{.PIDs}}' 2>&1 | head -3
echo "== pause"; docker compose pause worker 2>&1 | tail -1; docker ps --filter status=paused --format '{{.Names}} {{.Status}}'; docker compose unpause worker 2>&1 | tail -1
echo "== events"; (timeout 6 docker events --filter type=container --format '{{.Action}} {{.Actor.Attributes.name}}' &) ; sleep 1; docker compose restart worker 2>&1 | tail -1; sleep 4
echo "== rename"; docker rename capp-worker-1 renamed && docker ps --format '{{.Names}}' | sort | tr '\n' ' '; docker rename renamed capp-worker-1; echo
echo "== down"; timeout 100 docker compose down -v 2>&1 | tail -8
echo "== left"; docker ps -a -q | wc -l; docker network ls --format '{{.Name}}' | tr '\n' ' '; docker volume ls -q | wc -l
echo "== engine log"; grep -v "^.. ..:..:.. lampara-docker: \(created\|started\|removed\)" /tmp/engine.log | tail -15
kill %1
