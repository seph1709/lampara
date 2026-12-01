#!/bin/bash
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
v=$(docker version --format '{{.Server.Version}}' 2>&1)
case "$v" in *lampara*) ;; *) echo "ABORT: not Lampara's engine ($v)"; kill %1; exit 1;; esac
for c in $(docker ps -aq); do docker rm -f $c >/dev/null; done
docker volume rm -f data1 >/dev/null 2>&1
docker image inspect alpine >/dev/null 2>&1 || docker pull -q alpine
docker image inspect nginx:alpine >/dev/null 2>&1 || docker pull -q nginx:alpine
echo "== volume create/ls/inspect"
docker volume create --label team=x data1
docker volume ls --format '{{.Name}} {{.Driver}}' | grep data1
docker volume inspect data1 --format '{{.Mountpoint}} {{.Labels}}'
echo "== write in one container, read in another"
docker run --rm -v data1:/data alpine sh -c 'echo persisted > /data/f; ls -la /data | tail -1'
docker run --rm -v data1:/data alpine cat /data/f
echo "== bind dir"
mkdir -p /root/proj && echo host-file > /root/proj/a.txt
docker run --rm -v /root/proj:/app -w /app alpine sh -c 'cat a.txt; echo from-container > b.txt; pwd'
cat /root/proj/b.txt
echo "== bind file"
echo 'server { listen 80; location / { return 200 "custom-conf\n"; } }' > /root/site.conf
docker run -d --name web -p 18083:80 -v /root/site.conf:/etc/nginx/conf.d/default.conf:ro nginx:alpine >/dev/null
sleep 2
(exec 3<>/dev/tcp/127.0.0.1/18083 && printf "GET / HTTP/1.0\r\n\r\n" >&3 && tail -1 <&3) 2>&1
echo "== copy-up from image into empty named volume"
docker run --rm -v html:/usr/share/nginx/html nginx:alpine ls /usr/share/nginx/html
docker run --rm -v html:/x alpine ls /x
echo "== anonymous volume (image VOLUME / -v /path)"
docker run -d --name anon -v /scratch alpine sleep 100 >/dev/null
docker inspect anon --format '{{range .Mounts}}{{.Type}} {{.Destination}} {{len .Name}}{{end}}'
docker volume ls -q | wc -l
docker rm -f -v anon >/dev/null; docker volume ls -q | wc -l
echo "== in use"
docker volume rm data1 2>&1 | head -1
docker run -d --name holder -v data1:/d alpine sleep 100 >/dev/null
docker volume rm data1 2>&1 | head -1
docker rm -f holder web >/dev/null
echo "== df / prune"
docker system df --format '{{.Type}} {{.TotalCount}}' 
docker volume prune -f -a 2>&1 | tail -1
docker volume ls -q | wc -l
echo "== engine log"; tail -3 /tmp/engine.log
kill %1
