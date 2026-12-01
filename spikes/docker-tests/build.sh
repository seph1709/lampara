#!/bin/bash
export DOCKER_BUILDKIT=0
/.lampara/lampara-docker > /tmp/engine.log 2>&1 &
sleep 1
v=$(docker version --format '{{.Server.Version}}' 2>&1)
case "$v" in *lampara*) ;; *) echo "ABORT"; kill %1; exit 1;; esac
for c in $(docker ps -aq); do docker rm -f $c >/dev/null; done; docker buildx rm -f default >/dev/null 2>&1; rm -rf /root/.docker/buildx
cd "$(dirname "$0")/build-app"
echo "== build"; docker build --build-arg GREETING=hi -t demo:1 . 2>&1 | tail -25
echo "== run"; docker run --rm demo:1
echo "== inspect"; docker image inspect demo:1 --format '{{.Config.Labels}} {{.Config.ExposedPorts}} {{.Config.WorkingDir}} {{.Config.Healthcheck.Test}}'
echo "== history"; docker history demo:1 --format '{{.CreatedBy}}' | head -3 | cut -c1-60
echo "== cp"; docker run -d --name cpt demo:1 sleep 100 >/dev/null
docker cp cpt:/app/out.txt /tmp/out-copied.txt && cat /tmp/out-copied.txt
echo injected > /tmp/inj.txt; docker cp /tmp/inj.txt cpt:/app/ && docker exec cpt cat /app/inj.txt
mkdir -p /tmp/cpd && docker cp cpt:/app/data /tmp/cpd/ && ls /tmp/cpd/data
echo "== commit"; docker exec cpt sh -c 'echo changed > /app/new.txt'; docker commit -c 'CMD ["cat","/app/new.txt"]' cpt demo:committed | cut -c1-19
docker run --rm demo:committed
echo "== export"; docker export cpt | tar -t 2>/dev/null | grep -c "app/"
docker rm -f cpt >/dev/null
echo "== compose build"; mkdir -p /root/cb && cp -r "$(dirname "$0")"/build-app/* /root/cb/ && cd /root/cb && printf 'services:\n  app:\n    build: .\n    image: cbapp\n' > compose.yaml && docker compose build 2>&1 | tail -3 && docker compose run --rm app 2>&1 | head -2
echo "== engine log"; tail -4 /tmp/engine.log
kill %1
