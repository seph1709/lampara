#!/bin/bash
export DEBIAN_FRONTEND=noninteractive
command -v docker >/dev/null || apt-get install -y -q docker-cli >/dev/null 2>&1 || apt-get install -y -q docker.io >/dev/null 2>&1
echo "client: $(docker --version 2>&1)"
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
echo "== version"; v=$(docker version --format '{{.Server.Version}}' 2>&1); echo "server: $v"
case "$v" in *lampara*) ;; *) echo "ABORT: not Lampara's engine ($v)"; kill %1; exit 1;; esac
docker version --format '{{.Server.Version}} api {{.Server.APIVersion}} {{.Server.Os}}/{{.Server.Arch}}'
echo "== pull alpine"; docker pull alpine 2>&1 | tail -3
echo "== run --rm"; docker run --rm alpine sh -c 'echo hello from $(cat /etc/alpine-release) as $(id -un) on $(hostname)'
echo "== run -d nginx -p 18082:80"; docker run -d --name web -p 18082:80 nginx:alpine | cut -c1-12
sleep 3
echo "== http"; (exec 3<>/dev/tcp/127.0.0.1/18082 && printf "GET / HTTP/1.0\r\n\r\n" >&3 && head -1 <&3) 2>&1
echo "== ps"; docker ps --format '{{.Names}} {{.Image}} {{.Status}} {{.Ports}}'
echo "== exec"; docker exec web sh -c 'nginx -v 2>&1; ls /usr/share/nginx/html'
echo "== logs"; docker logs web 2>&1 | tail -3
echo "== stop/rm"; docker stop web; docker rm web; docker ps -a --format '{{.Names}}' | grep -c web
echo "== images"; docker images --format '{{.Repository}}:{{.Tag}} {{.ID}}'
echo "== rmi"; docker rmi alpine 2>&1 | tail -2
echo "== engine log"; tail -5 /tmp/engine.log
kill %1
