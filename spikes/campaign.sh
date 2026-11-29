#!/usr/bin/env bash
# Compatibility campaign: real Ubuntu packages and popular installers under the runtime, in the
# phone-like profile (android_like: Android's refusals, kernel-5.4 syscall set, SELinux-style
# audit and hard-link refusals). Each case installs something the way a user would and then
# makes it do real work. Every failure is a Lampara bug to fix at its root (ADR-0010), never a
# per-package workaround.
#
# Usage: spikes/campaign.sh [case ...]     (default: all cases; needs network)
# Output: a PASS/FAIL table; logs per case in $WORK/logs/. WORK defaults to target/campaign.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${WORK:-$ROOT/target/campaign}"
RFS="$WORK/rootfs"
LOGS="$WORK/logs"
# The release build: what ships, and fast enough for real installs (the debug build is ~10x
# slower on syscall-heavy work).
L="$ROOT/target/x86_64-unknown-linux-gnu/release/gloader"
AL="$ROOT/target/android_like"

(cd "$ROOT" && cargo build -q -p loader --target x86_64-unknown-linux-gnu --release) || exit 1
# A private copy per run, so rebuilding the loader during a run cannot change it under running
# cases. A new name each run: a leftover process from an earlier run keeps its copy busy, and
# overwriting it failed silently, so a run used an old loader.
mkdir -p "$WORK"
rm -f "$WORK"/gloader.* 2>/dev/null
COPY="$WORK/gloader.$$"
cp "$L" "$COPY" || exit 1
L="$COPY"
cc -O2 -o "$AL" "$ROOT/spikes/platform-filter/android_like.c" || exit 1
mkdir -p "$LOGS"
[ "${FRESH:-0}" = 1 ] && rm -rf "$RFS"
if [ ! -e "$RFS/.campaign-base" ]; then
  rm -rf "$RFS" && cp -a "$ROOT/spikes/fixtures/rootfs-amd64" "$RFS" || exit 1
  printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$RFS/etc/resolv.conf"
  printf '127.0.0.1 localhost\n::1 localhost ip6-localhost\n' > "$RFS/etc/hosts"   # as the app writes it
  sh "$ROOT/spikes/rootfs-layout.sh" "$RFS" || exit 1   # dev/proc/sys links, run/shm (ADR-0020)
  touch "$RFS/.campaign-base"
fi

# Runs a shell script inside Ubuntu as the app runs it: phone-like filter, root identity.
guest() {
  timeout "${T:-900}" env -i PATH=/root/.local/bin:/root/.cargo/bin:/root/.bun/bin:/root/.deno/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    HOME=/root USER=root SHELL=/bin/bash TERM=dumb LANG=C.UTF-8 TMPDIR=/tmp DEBIAN_FRONTEND=noninteractive \
    "$AL" "$L" --root "$RFS" /bin/bash -c "cd /root; set -e; $1"
}
apt_install() { echo "apt-get install -y -q --no-install-recommends $* >/tmp/apt.log 2>&1 || { tail -30 /tmp/apt.log; exit 1; };"; }

declare -A CASE
CASE[apt-update]='apt-get update -q >/tmp/u.log 2>&1 || { tail /tmp/u.log; exit 1; }; apt-get install -y -q curl ca-certificates >/dev/null; curl -fsS https://example.com >/dev/null; echo ok'
CASE[git]="$(apt_install git) git config --global user.email t@t; git config --global user.name t; rm -rf r; git init -q r; cd r; echo hi > f; git add f; git commit -qm one; git log --oneline | grep -q one; git clone -q https://github.com/octocat/Hello-World.git /tmp/hw; test -s /tmp/hw/README; echo ok"
CASE[python]="$(apt_install python3 python3-venv python3-pip) python3 -c 'import ssl, sqlite3, json, subprocess, multiprocessing as m; print(subprocess.run([\"echo\",\"sub\"],capture_output=True,text=True).stdout.strip()); print(m.Pool(2).map(abs,[-1,-2]))'; rm -rf /tmp/v; python3 -m venv /tmp/v; /tmp/v/bin/pip install -q requests; /tmp/v/bin/python -c 'import requests; print(requests.get(\"https://example.com\").status_code)'"
CASE[build-c]="$(apt_install build-essential cmake pkg-config) cd /tmp; printf '#include <stdio.h>\nint main(){puts(\"c-ok\");}' > a.c; printf '#include <iostream>\nint main(){std::cout<<\"cpp-ok\\\\n\";}' > b.cpp; printf 'all:\n\tgcc a.c -o a && g++ b.cpp -o b\n' > Makefile; make -s; ./a; ./b; mkdir -p cm && cd cm && printf 'cmake_minimum_required(VERSION 3.10)\nproject(p C)\nadd_executable(p ../a.c)\n' > CMakeLists.txt && cmake -S . -B out >/dev/null && cmake --build out >/dev/null && ./out/p"
CASE[node]="$(apt_install nodejs npm) node -e 'console.log(require(\"os\").platform(), [1,2].map(x=>x*2))'; rm -rf /tmp/np && mkdir /tmp/np && cd /tmp/np && npm init -y >/dev/null && npm install --no-audit --no-fund lodash >/dev/null && node -e 'console.log(require(\"lodash\").chunk([1,2,3,4],2).length)'"
CASE[go]="$(apt_install golang-go) cd /tmp; printf 'package main\nimport (\"fmt\"; \"net/http\")\nfunc main(){ r,e:=http.Get(\"https://example.com\"); if e!=nil {panic(e)}; fmt.Println(\"go-ok\", r.StatusCode) }\n' > m.go; go run m.go"
CASE[rust-apt]="$(apt_install rustc cargo) rm -rf /tmp/rs; cargo new -q /tmp/rs; cd /tmp/rs; cargo run -q"
CASE[java]="$(apt_install openjdk-17-jdk-headless) cd /tmp; printf 'public class H { public static void main(String[] a) throws Exception { Thread t = new Thread(() -> System.out.println(\"java-ok\")); t.start(); t.join(); } }' > H.java; javac H.java; java H"
CASE[ruby-php-perl-lua]="$(apt_install ruby php-cli perl lua5.4) ruby -e 'puts [1,2].sum'; php -r 'echo json_encode([1,2]), PHP_EOL;'; perl -MJSON::PP -e 'print encode_json([1]), \"\n\"'; lua5.4 -e 'print(1+1)'"
CASE[editors-tools]="$(apt_install vim nano less file tree jq sqlite3 zip unzip xz-utils bzip2 wget rsync) echo '{\"a\":1}' | jq .a; sqlite3 /tmp/t.db 'create table t(x); insert into t values(1); select count(*) from t;'; cd /tmp; zip -q z.zip a.c 2>/dev/null || echo x > a.c && zip -q z.zip a.c; unzip -l z.zip >/dev/null; file /bin/ls | grep -q ELF; vim -es -c 'q' ; rsync -a /etc/hostname /tmp/h2; echo ok"
CASE[net-tools]="$(apt_install iproute2 iputils-ping dnsutils openssh-client netcat-openbsd) dig +short example.com | head -1; ip -br addr | head -3 || true; ssh -V; ping -c1 -W3 1.1.1.1 >/dev/null && echo ping-ok || echo ping-refused"
CASE[services]="$(apt_install nginx-light redis-server curl) (redis-server --port 6390 --daemonize yes) && sleep 1 && redis-cli -p 6390 ping; redis-cli -p 6390 shutdown nosave >/dev/null 2>&1 || true; nginx -t 2>&1 | tail -1; nginx; sleep 1; curl -s http://localhost/ | grep -o '<title>[^<]*</title>'; nginx -s stop"
CASE[gpg-ssh-keys]="$(apt_install gnupg openssh-client) mkdir -p ~/.ssh; rm -f ~/.ssh/id_t; ssh-keygen -q -t ed25519 -N '' -f ~/.ssh/id_t; ssh-keygen -l -f ~/.ssh/id_t.pub; gpg --batch --passphrase '' --quick-gen-key t@t default default never 2>/dev/null; gpg --list-keys t@t | grep -q t@t; echo ok"
CASE[sudo-users]="$(apt_install sudo) useradd -m dev 2>/dev/null || true; echo 'dev ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/dev; sudo -u dev whoami; su - dev -c 'id -un'; sudo -u dev sudo whoami"
CASE[claude]='curl -fsSL https://claude.ai/install.sh | bash >/tmp/c.log 2>&1 || { tail /tmp/c.log; exit 1; }; claude --version'
CASE[rustup]='curl -fsSL https://sh.rustup.rs | sh -s -- -y --profile minimal >/tmp/r.log 2>&1 || { tail /tmp/r.log; exit 1; }; . ~/.cargo/env; rustc --version; rm -rf /tmp/rs2; cargo new -q /tmp/rs2; cd /tmp/rs2; cargo run -q'
CASE[bun]='apt-get install -y -q unzip >/dev/null; curl -fsSL https://bun.sh/install | bash >/tmp/b.log 2>&1 || { tail /tmp/b.log; exit 1; }; bun --version; cd /tmp && rm -rf bp && mkdir bp && cd bp && bun init -y >/dev/null && bun add lodash >/dev/null && bun -e "console.log(require(\"lodash\").chunk([1,2,3,4],2).length)"'
CASE[uv]='curl -LsSf https://astral.sh/uv/install.sh | sh >/tmp/uv.log 2>&1 || { tail /tmp/uv.log; exit 1; }; uv --version; cd /tmp && rm -rf uvp && uv init -q uvp && cd uvp && uv add -q requests && uv run python -c "import requests; print(requests.__version__)"'
CASE[nvm]='curl -fsSL https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh | bash >/tmp/n.log 2>&1 || { tail /tmp/n.log; exit 1; }; export NVM_DIR=$HOME/.nvm; . $NVM_DIR/nvm.sh; nvm install --lts >/tmp/n2.log 2>&1 || { tail /tmp/n2.log; exit 1; }; node --version; npx --yes cowsay ok | tail -1'
CASE[deno]='apt-get install -y -q unzip >/dev/null; curl -fsSL https://deno.land/install.sh | sh -s -- -y >/tmp/d.log 2>&1 || { tail /tmp/d.log; exit 1; }; deno --version | head -1; deno eval "console.log(await (await fetch(\"https://example.com\")).status)"'
CASE[pip-heavy]="$(apt_install python3-venv python3-dev build-essential) rm -rf /tmp/v2; python3 -m venv /tmp/v2; /tmp/v2/bin/pip install -q numpy; /tmp/v2/bin/python -c 'import numpy as n; print(n.arange(6).reshape(2,3).sum())'"

CASE[node-core]=$(cat <<'NODE'
cd /tmp && cat > core.mjs <<'JS'
import { execSync, spawn, fork } from "node:child_process";
import { Worker } from "node:worker_threads";
import http from "node:http"; import fs from "node:fs"; import dns from "node:dns/promises";
import crypto from "node:crypto"; import zlib from "node:zlib"; import os from "node:os";
const out = [];
out.push("exec:" + execSync("echo hi").toString().trim());
await new Promise(r => spawn("sh", ["-c", "exit 3"]).on("exit", c => { out.push("spawn:" + c); r(); }));
fs.writeFileSync("/tmp/child.cjs", "process.on('message', m => { process.send(m * 2); process.exit(0); });");
await new Promise(r => { const c = fork("/tmp/child.cjs"); c.on("message", m => { out.push("fork:" + m); r(); }); c.send(21); });
await new Promise(r => { const w = new Worker("const {parentPort}=require('node:worker_threads'); parentPort.postMessage(6*7)", { eval: true }); w.on("message", m => { out.push("worker:" + m); w.terminate(); r(); }); });
await new Promise(r => { fs.writeFileSync("/tmp/w.txt", "a"); const wt = fs.watch("/tmp/w.txt", () => { out.push("watch:ok"); wt.close(); r(); }); setTimeout(() => fs.appendFileSync("/tmp/w.txt", "b"), 100); });
const srv = http.createServer((q, s) => s.end("pong")).listen(3456);
out.push("http:" + await (await fetch("http://127.0.0.1:3456/")).text()); srv.close();
out.push("dns:" + ((await dns.lookup("example.com")).address ? "ok" : "no"));
out.push("crypto:" + crypto.createHash("sha256").update("x").digest("hex").slice(0, 8));
out.push("zlib:" + zlib.gunzipSync(zlib.gzipSync("zz")).toString());
out.push("cpus:" + (os.cpus().length > 0));
console.log(out.join(" "));
JS
node core.mjs
NODE
)
CASE[npm-native]="$(apt_install build-essential python3 nodejs npm) rm -rf /tmp/nn && mkdir /tmp/nn && cd /tmp/nn && npm init -y >/dev/null && npm install --no-audit --no-fund --build-from-source better-sqlite3@11 bcrypt@5 >/tmp/nn.log 2>&1 || { tail -25 /tmp/nn.log; exit 1; }; node -e 'const D=require(\"better-sqlite3\"); const d=new D(\":memory:\"); d.exec(\"create table t(x)\"); d.prepare(\"insert into t values(?)\").run(5); const b=require(\"bcrypt\"); console.log(\"sqlite:\"+d.prepare(\"select x from t\").get().x, \"bcrypt:\"+b.compareSync(\"pw\", b.hashSync(\"pw\", 4)))'"
CASE[node-gyp]=$(cat <<'GYP'
rm -rf /tmp/addon && mkdir -p /tmp/addon && cd /tmp/addon
cat > binding.gyp <<'G'
{ "targets": [ { "target_name": "hello", "sources": [ "hello.cc" ] } ] }
G
cat > hello.cc <<'C'
#include <node_api.h>
static napi_value Hello(napi_env env, napi_callback_info info) { napi_value s; napi_create_string_utf8(env, "addon-ok", NAPI_AUTO_LENGTH, &s); return s; }
static napi_value Init(napi_env env, napi_value exports) { napi_value f; napi_create_function(env, "hello", NAPI_AUTO_LENGTH, Hello, NULL, &f); napi_set_named_property(env, exports, "hello", f); return exports; }
NAPI_MODULE(NODE_GYP_MODULE_NAME, Init)
C
# node-gyp 11+ needs Node 20+; Ubuntu 24.04 ships 18
npx --yes node-gyp@10 rebuild >/tmp/gyp.log 2>&1 || { tail -20 /tmp/gyp.log; exit 1; }
node -e 'console.log(require("./build/Release/hello.node").hello())'
GYP
)
CASE[npm-global]="npm install -g --no-audit --no-fund typescript >/tmp/ng.log 2>&1 || { tail -15 /tmp/ng.log; exit 1; }; tsc --version; cd /tmp && echo 'const n: number = 4; console.log(n * 2)' > t.ts && tsc t.ts && node t.js; npx --yes cowsay npx-ok | tail -2 | head -1"
CASE[express]="rm -rf /tmp/ex && mkdir /tmp/ex && cd /tmp/ex && npm init -y >/dev/null && npm install --no-audit --no-fund express >/tmp/ex.log 2>&1 || { tail /tmp/ex.log; exit 1; }; node -e 'require(\"express\")().get(\"/\",(q,s)=>s.send(\"express-ok\")).listen(3000)' & srv=\$!; sleep 2; curl -s http://localhost:3000/; echo; kill \$srv"
CASE[vite]="rm -rf /tmp/vt && cd /tmp && npm create --yes vite@5 vt -- --template vanilla >/tmp/vt.log 2>&1 && cd vt && npm install --no-audit --no-fund >>/tmp/vt.log 2>&1 && npx vite build >>/tmp/vt.log 2>&1 || { tail -25 /tmp/vt.log; exit 1; }; ls dist/index.html; npx vite --port 5173 --strictPort >/tmp/vd.log 2>&1 & srv=\$!; sleep 6; curl -s http://localhost:5173/ | grep -o '<title>[^<]*</title>' || { tail /tmp/vd.log; kill \$srv; exit 1; }; kill \$srv"

ORDER=(apt-update git python build-c node node-core npm-native node-gyp npm-global express vite go rust-apt java ruby-php-perl-lua editors-tools net-tools services gpg-ssh-keys sudo-users claude rustup bun uv nvm deno pip-heavy)
[ $# -gt 0 ] && ORDER=("$@")

pass=0; fail=0
printf '%-20s %-6s %8s  %s\n' CASE RESULT SECONDS "LAST LINE"
for c in "${ORDER[@]}"; do
  s=$(date +%s)
  guest "${CASE[$c]}" > "$LOGS/$c.log" 2>&1 && rc=0 || rc=$?
  e=$(( $(date +%s) - s ))
  last="$(grep -v '^lampara: platform blocked' "$LOGS/$c.log" | tail -1 | cut -c1-70)"
  if [ "$rc" = 0 ]; then pass=$((pass + 1)); r=PASS; else fail=$((fail + 1)); r="FAIL($rc)"; fi
  printf '%-20s %-6s %8s  %s\n' "$c" "$r" "$e" "$last"
done
echo "campaign: $pass passed, $fail failed (logs: $LOGS)"
