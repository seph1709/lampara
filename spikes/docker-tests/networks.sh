#!/bin/bash
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
v=$(docker version --format '{{.Server.Version}}' 2>&1)
case "$v" in *lampara*) ;; *) echo "ABORT: not Lampara's engine ($v)"; kill %1; exit 1;; esac
for c in $(docker ps -aq); do docker rm -f $c >/dev/null; done
docker network rm appnet >/dev/null 2>&1
echo "== network create/ls/inspect"
docker network create --label p=1 appnet | cut -c1-12
docker network ls --format '{{.Name}} {{.Driver}}'
docker network inspect appnet --format '{{(index .IPAM.Config 0).Subnet}} {{.Labels}}'
echo "== two servers on port 80, same network"
docker run -d --name a --network appnet --network-alias alpha nginx:alpine sh -c 'echo I-am-A > /usr/share/nginx/html/index.html; exec nginx -g "daemon off;"' >/dev/null
docker run -d --name b --network appnet nginx:alpine sh -c 'echo I-am-B > /usr/share/nginx/html/index.html; exec nginx -g "daemon off;"' >/dev/null
sleep 2
docker run --rm --network appnet alpine sh -c 'wget -qO- http://a/; wget -qO- http://alpha/; wget -qO- http://b:80/; cat /etc/hosts | grep -c alpha'
echo "== self via localhost"
docker exec a wget -qO- http://localhost/
echo "== ips"
docker inspect a b --format '{{.Name}} {{range $k,$v := .NetworkSettings.Networks}}{{$k}}={{$v.IPAddress}} {{end}}'
echo "== default bridge cannot see names"
docker run --rm alpine sh -c 'wget -qO- -T 2 http://a/ 2>&1 | head -1'
echo "== published port via proxy"
docker run -d --name pub -p 18090:80 nginx:alpine sh -c 'echo published-ok > /usr/share/nginx/html/index.html; exec nginx -g "daemon off;"' >/dev/null
sleep 1
(exec 3<>/dev/tcp/127.0.0.1/18090 && printf 'GET / HTTP/1.0\r\n\r\n' >&3 && tail -1 <&3)
docker port pub
echo "== port conflict"
docker run -d --name pub2 -p 18090:80 alpine sleep 10 2>&1 | tail -1
echo "== host.docker.internal"
python3 -m http.server 18095 --bind 127.0.0.1 >/dev/null 2>&1 &
sleep 1
docker run --rm alpine wget -qO- -T 3 http://host.docker.internal:18095/ 2>&1 | head -2 | cut -c1-40
kill %2 2>/dev/null
echo "== connect/disconnect"
docker run -d --name c alpine sleep 100 >/dev/null
docker network connect --alias gamma appnet c
docker exec a sh -c 'wget -qO- -T 2 http://gamma/ 2>&1 | head -1; grep gamma /etc/hosts | wc -l'
docker network disconnect appnet c
docker exec a sh -c 'grep -c gamma /etc/hosts'
echo "== rm network in use / prune"
docker network rm appnet 2>&1 | tail -1
docker rm -f a b c pub pub2 >/dev/null 2>&1
docker network prune -f
docker network ls --format '{{.Name}}' | tr '\n' ' '; echo
echo "== engine log"; tail -4 /tmp/engine.log
kill %1
