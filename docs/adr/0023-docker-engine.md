# ADR-0023: A Docker engine on the runtime

Date: 2026-11-30. Status: accepted (phases 1, 2 and 3 done, 2026-12-01).

## Context

The `docker` CLI and `docker compose` only talk to an engine over `/var/run/docker.sock`
(Docker's HTTP API). The engine Docker ships (`dockerd`, `containerd`, `runc`) needs kernel
features Android refuses to every app: namespaces, cgroups, overlay mounts, iptables. Users
want `docker run` and `docker compose` to work as on a PC, at native speed.

## Decision

Lampara has its own engine, `lampara-docker`: a static C program in every system (like
`lampara-svc`), serving Docker's API on `/run/docker.sock`. The official clients work unchanged.

- **Images:** pulled from registries (Docker Hub's token auth, manifest lists, the device's
  platform), over HTTPS with the system's `curl` (verifies certificates) or busybox `wget`.
  Every blob is checked against its SHA-256 digest. Layers are unpacked by the engine's own
  tar reader (`untar.c`; gzip through busybox, zstd in-process), through the runtime
  (ownership and hard links as for a distribution install), with OCI whiteouts and opaque
  directories applied as entries come. It keeps the last entry's directories open and makes
  each entry by its single name: busybox `tar` re-created every parent of every file, some 30
  trapped calls per file, and n8n's 155,000-file layer took 105 s in the device profile on a
  desktop (15 s natively); now 18 s. Directory modes and times are set when the layer is
  done, as GNU tar does, since the runtime's root is bound by permission bits. Stored under
  `/var/lib/lampara-docker` of the system.
- **Containers:** a container's root is a copy of its image's root. Its processes run in it
  through **a real `chroot`** in the runtime: `chroot(dir)` moves the calling process's root to
  `dir` (its root descriptor), and every program it then runs stays there.
- **Ports:** see Networking in phase 3. `--network host` keeps phase 1's model: the phone's
  network, `-p 8080:80` a rewrite of the port in `bind` by the runtime (`LAMPARA_PORTS`).
- **Services:** `systemctl start docker` (lampara-svc) starts this engine.

Phases:
1. Runtime `chroot` into any directory; port rewriting.
2. The engine: `_ping`, `version`, `info`, image pull/list/inspect/remove, container
   create/start/stop/kill/wait/remove/list/inspect/logs/attach, exec, resize; TTY and
   multiplexed streams.
3. Complete (in this order):
   1. **Mounts:** the runtime maps container paths onto other directories (`LAMPARA_BINDS`,
      "target=source;…", sources in the session's original root): every path call, plus
      `getcwd` and /proc paths mapped back. Named volumes live in
      `DATA/volumes/<name>/_data`; an empty volume first takes the image's files at its path;
      an image's `VOLUME` gets an anonymous volume.
   2. **Networking:** each container (except `--network host`) gets its own loopback address
      `127.x.y.z` (`LAMPARA_IP`): the runtime binds its "any" and loopback addresses there and
      connects its loopback there, so services in different containers may use the same
      port. Names resolve through each container's `/etc/hosts` (all containers on its
      networks, with their aliases). Published ports: an engine proxy from `0.0.0.0:host` to
      the container's address (as docker-proxy). Ports below 1024 keep the runtime's shift.
   3. **Compose's API:** networks (create, inspect, list, connect, remove), volumes API, labels
      and filters everywhere, the events stream.
   4. **Health checks** (`HEALTHCHECK`, compose `healthcheck`), reported in `State.Health`.
   5. `cp` (archive), `top`, `stats`, `rename`, `pause`/`unpause`, `commit`, `export`.
   6. **`docker build`** (the classic builder: the engine reports builder version 1):
      Dockerfile instructions and multi-stage builds, each `RUN` in the image's root.
   7. Registry credentials (`docker login`, `X-Registry-Auth`).

## Consequences

Checked on the desktop under Android's real seccomp allowlist with Debian's `docker` CLI
(26.1) and `docker compose` (2.26), by `spikes/docker-tests/` (cli: 87 commands and options
across system, image, container, volume, network, compose and client commands; basics,
volumes, networks, compose, build, save-load). Also: `search` (Docker Hub), `diff`, `plugin
ls` (none); swarm commands answer as a node outside a swarm.

A container's reserved ports (below 1024, refused to apps) move to +40000 on its own address
(80 -> 40080), not +8000: with +8000, `docker run -p 8080:80 nginx` had the engine's proxy on
every address at 8080 and nginx's moved port in use, and the container exited (seen on a
phone). Programs outside containers keep +8000 (80 -> 8080).

- **Images:** pull (Docker Hub and token or Basic-auth registries, credentials from
  `docker login` / X-Registry-Auth, given to curl in a mode-600 config file, never on a
  command line), list/inspect/history/tag/remove/prune, `save`/`load` (docker-archive: one
  layer, the image's files, with matching diff_ids so Docker loads it too), `import`.
- **Containers:** run/create/start/stop/restart/kill/wait/remove/prune, logs, attach, exec,
  `cp` both ways (archive endpoints), `export`, `commit` (with `--change`), `top`, `stats`
  (CPU time over wall time: no /proc/stat, which recent Android closes), `pause`/`unpause`
  (SIGSTOP to the container's session), `rename`, `update` (restart policy), restart
  policies, health checks (`State.Health`, `ps` shows "(healthy)"), the events stream.
- **Mounts:** `-v name:/path`, `-v /host:/path` (a missing source directory is created, as
  Docker's), `--mount type=bind|volume|tmpfs`, `--volumes-from`, an image's `VOLUME`
  (anonymous volumes, removed by `rm -v` and `run --rm`). A directory or a single file may be
  mounted (`./nginx.conf:/etc/nginx/conf.d/default.conf`). An empty volume first takes the
  image's files at its path. A working directory inside a mount starts there. Volumes API:
  create (labels, options), list, inspect, remove (refused while used), prune (anonymous
  only unless `all=true`, as API 1.42+); `system df` counts them.
- **Networking:** each container's own 127.x address (networks are /16s from 127.18.0.0,
  the default bridge 127.17.0.0/16). Two containers serve port 80 side by side; `localhost`
  inside a container is itself. Names: every container's `/etc/hosts` lists the containers
  sharing a user-made network with it (names, aliases, compose service names, hostnames),
  `--link`s and `--add-host`; `host.docker.internal` (127.255.255.254) reaches the system's
  own loopback (the runtime rewrites it to 127.0.0.1). On the default bridge names do not
  resolve, as Docker's. Published TCP ports: the engine listens on the system's port
  (`HostIp` honoured, IPv4 and IPv6) and relays to the container with splice(2); a taken
  port fails the start as Docker's ("port is already allocated"). UDP ports are bound
  directly where published (`LAMPARA_PORTS` entries now carry `/tcp` or `/udp`). Networks
  API: create/list/inspect/remove/prune/connect/disconnect, with labels and filters.
- **Compose:** a three-service project (nginx with file and directory binds, redis with a
  named volume and a health check, a worker on a second network with a restart policy) comes
  up with `depends_on: condition: service_healthy`, serves, resolves services by name,
  pauses, restarts, and `down -v` removes containers, networks and volumes.
- **Build:** the classic builder (the engine reports `Builder-Version: 1`; the app sets
  `DOCKER_BUILDKIT=0` in every session, in /etc/profile.d and in sudo's env_keep, because the
  buildx plugin otherwise starts a BuildKit container, which needs mounts and namespaces).
  Multi-stage builds, `--target`, ARG (global and per stage, `--build-arg`), ENV, LABEL,
  WORKDIR, USER, RUN (shell and exec form, the system's resolver and hosts mounted for its
  duration and not kept), COPY/ADD (`--from` a stage or an image, `--chown`, `--chmod`,
  wildcards, ADD's archives and URLs), CMD, ENTRYPOINT, EXPOSE, VOLUME, SHELL, STOPSIGNAL,
  HEALTHCHECK, ONBUILD (recorded), variables with `${VAR:-default}` forms, gzip, bzip2 and xz
  contexts, `docker build - < Dockerfile`. `docker compose build` works.
- The runtime gained, for every program: mounts (`LAMPARA_BINDS`, directories and files,
  `getcwd` and /proc paths mapped back); a container's own address (`LAMPARA_IP`); a real
  `chroot`; the guest's `argv[0]` across `exec`; port rewriting; Unix socket paths resolved
  inside the root (before that fix, Debian's `/var/run` -> `/run` symlink was followed on the
  host and the first test reached the desktop's own Docker daemon; `spikes/regress/unix_symlink.c`);
  and capabilities as root sees them: `capget` shows a root guest every capability, and a
  refused `capset` or capability prctl (PR_CAPBSET_DROP, PR_SET_SECUREBITS, PR_CAP_AMBIENT)
  succeeds without effect (redis's entrypoint, `setpriv --inh-caps=-all`, stopped on "apply
  capabilities: Operation not permitted"). Checked by `spikes/desktop-tests.sh` (268 checks).

Found running n8n's stack (`get.n8n.io`: six services, ghcr.io and Docker Hub) and fixed:
- Parallel pulls shared fixed temporary files (manifest, token, a shared layer's blob) and an
  image pulled twice at once shared its staging directory ("HTTP 0", "cannot store the
  image"): every pull has its own files, and one pull per image runs at a time.
- zstd-compressed layers: decompressed with zstd's own decoder (third_party/zstd, BSD).
- A port published as itself (`-p 5678:5678`): the proxy on every address held the port the
  container binds on its own address. Both set SO_REUSEPORT; the kernel gives the exact
  address to the container. Ports are checked against the engine's own listeners and probed
  without SO_REUSEPORT, so a taken port is still refused.
- No DNS or internet in containers: a bind to any:0 (musl's resolver, before every query) was
  moved to the container's loopback address, which reaches nothing outside. Port-0 binds are
  left alone.
- Stopping the engine left its containers running (holding addresses and ports): SIGTERM now
  stops them (their running state kept, for restart policies), and leftovers of an engine that
  was killed are stopped when it starts.
- Name filters are regular expressions, as Docker's (`name=^web$`); two creates of one name at
  once no longer both succeed; `TINI_SUBREAPER` is set (tini is no process 1 here).
- `sandbox-runner` (n8n's AI sandbox) runs Docker inside Docker, privileged: no Docker daemon
  can run inside a container here; n8n itself runs and answers on 5678.

Found by testing Docker on ten distributions as a normal user (2026-12-05):
- Downloads need `curl`. Busybox wget's TLS checks no certificate. Against some of Docker
  Hub's servers it failed with "bad MAC", which pulls reported as "pull access denied". A
  system without `curl` (Ubuntu Base, Alpine, Kali, Void and Chimera images) gets it from its
  own package manager the first time an image is pulled. The pull shows "Installing curl".
- The port relay's threads fall back to the default stack size when a C library refuses
  128 KiB. A glibc build of the engine refused it, so every connection to a published port
  was reset. A relay that cannot start, and an unreachable container, are now logged.
- The app starts the engine once a command installs Docker in a running session. Before,
  `docker` said "failed to connect to the docker API" until the app was reopened.

- `--read-only` and read-only volumes (`:ro`) are enforced by the runtime (`LAMPARA_RO`):
  writes there get EROFS, and volumes and tmpfs under a read-only root stay writable.
- Each container has its own hostname. `uname` answers it (`LAMPARA_HOSTNAME`), as a UTS
  namespace would, and `--network host` keeps the phone's.
- Two processes, as Docker's engine has.
  - `dockerd` answers the API on `/run/docker.sock` (`root:docker` 0660) and passes each
    connection to `containerd`.
  - `containerd` is the engine itself: it runs, supervises and reaps every container, on
    `/run/lampara-containerd.sock`.
  - The engine starts dockerd (itself with `--dockerd`) and starts it again if it ends.
- The memory controller (`cgroup.c`). Android gives apps no cgroups, so the engine does the
  memory controller's work itself.
  - Every 250 ms it measures each container's resident memory.
  - A container over `--memory` is killed as by the OOM killer: exit 137, `OOMKilled`, an
    `oom` event.
  - It writes the cgroup v2 files that show this, and `/sys/fs/cgroup` reads them through
    the runtime (`LAMPARA_CGROUP`).
    - A container sees its own cgroup: `memory.max`, `memory.current`, `memory.events`, ...
    - The system sees the root and `system.slice/docker-<id>.scope`.
  - Only `memory` is listed as a controller.
  - Between two measurements a container may go over its limit briefly.
  - `docker info` reports cgroup v2 with memory limits.

Not supported, or different from Docker:
- No isolation between containers or from the system (no namespaces on Android): a container
  sees the system's processes, and resource limits are accepted and not enforced.
- `docker push`, `docker buildx`, BuildKit-only Dockerfile features (`RUN --mount`, heredocs);
  build has no layer cache (every build runs every step).
- CPU and pid limits are accepted and not enforced: only memory has a controller (above).
- No BuildKit (`docker buildx build`): the classic builder only.
- The storage driver is `lampara-copy` (no overlay mounts).
- There is no systemd. lampara-svc answers `systemctl`.
- Images and containers are full copies (no overlay): each costs its size again.
