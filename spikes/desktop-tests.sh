#!/usr/bin/env bash
# Loader checks on desktop Linux (x86_64). Each check states what it proves and fails loudly.
# Fixtures (downloaded once, verified against Canonical's SHA-256 sums):
#   spikes/fixtures/amd64/pkg/usr/bin/busybox   Ubuntu busybox-static (apt-get download)
#   spikes/fixtures/rootfs-amd64/               Ubuntu Base 24.04 amd64
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FIX="$ROOT/spikes/fixtures"
RFS="$FIX/rootfs-amd64"
L="$ROOT/target/x86_64-unknown-linux-gnu/debug/gloader"

(cd "$ROOT" && cargo build -q -p loader --target x86_64-unknown-linux-gnu) || exit 1
# Android-like app filter: rseq and clone3 raise SIGSYS, as on a Huawei GOA-LX9 (Android 12).
AL="$ROOT/target/android_like"
cc -O2 -o "$AL" "$ROOT/spikes/platform-filter/android_like.c" || exit 1

pass=0 fail=0
check() { # name, expected-exit, expected-output-substring, command...
  local name="$1" want_rc="$2" want_out="$3"; shift 3
  local out rc
  out="$("$@" 2>&1)"; rc=$?
  if [[ "$rc" == "$want_rc" && "$out" == *"$want_out"* ]]; then
    pass=$((pass + 1)); printf 'PASS  %s\n' "$name"
  else
    fail=$((fail + 1)); printf 'FAIL  %s (exit %s, want %s)\n      %s\n' "$name" "$rc" "$want_rc" "${out//$'\n'/ | }"
  fi
}

check "usage without a program"                    2   "usage:"            "$L"
check "static Ubuntu busybox runs"                 0   "hello"             "$L" "$FIX/amd64/pkg/usr/bin/busybox" echo hello
check "exit status passes through"                 7   ""                  "$L" "$FIX/amd64/pkg/usr/bin/busybox" sh -c 'exit 7'
check "dynamic program (host ld.so)"               0   "/etc"              "$L" /bin/ls -d /etc
check "argv reaches the guest unchanged"           0   "['-c', 'a b', 'c']" "$L" /usr/bin/python3 -c 'import sys; print(sys.argv)' 'a b' c
check "environment reaches the guest"              0   "LAMPARA_T=1"       env LAMPARA_T=1 "$L" /usr/bin/env
check "rootfs: Ubuntu bash and ld.so from root"    4   "bash 5"            "$L" --root "$RFS" /bin/bash -c 'echo "bash $BASH_VERSION"; exit 4'
check "rootfs: '..' cannot leave the root"         0   ""                  "$L" --root "$RFS" /../../../../usr/bin/true
ln -sfn /usr/bin/true "$RFS/.t-abs"; ln -sfn "$HOME/.bashrc" "$RFS/.t-escape"
check "rootfs: absolute symlink resolves inside"   0   ""                  "$L" --root "$RFS" /.t-abs
check "rootfs: symlink to a host file is refused"  126 "errno 2"           "$L" --root "$RFS" /.t-escape
rm -f "$RFS/.t-abs" "$RFS/.t-escape"
# Guest runtime: path syscalls translated into the rootfs (seccomp + SIGSYS, ADR-0004/0005),
# checked in three modes: openat2 fast path; the component-walk fallback (forced); and the
# device profile (Android-like filter trapping rseq, clone3, openat2, faccessat2; ADR-0007).
runtime_checks() {
  local mode="$1"; shift
  local G=("$@")
  check "[$mode] runtime: libc comes from the rootfs"        0   "rootfs-amd64/usr/lib/x86_64-linux-gnu/libc.so.6" "${G[@]}" /bin/bash -c 'grep -m1 libc.so /proc/self/maps'
  check "[$mode] runtime: exec chain sees the Ubuntu root"   0   "PRETTY_NAME=\"Ubuntu 24.04" "${G[@]}" /bin/bash -c 'cat /etc/os-release'
  check "[$mode] runtime: cd and pwd show guest paths"       0   "/usr/lib"          "${G[@]}" /bin/bash -c 'cd /usr/lib && pwd'
  check "[$mode] runtime: /proc/self/exe names the guest"    0   "/usr/bin/readlink" "${G[@]}" /usr/bin/readlink /proc/self/exe
  check "[$mode] runtime: writes land inside the rootfs"     0   "inside"            "${G[@]}" /bin/bash -c 'echo inside > /tmp/.t-w && cat /tmp/.t-w && rm -f /tmp/.t-w 2>/dev/null; true'
  rm -f "$RFS/tmp/.t-w"
  check "[$mode] runtime: #! scripts run their interpreter"  0   "script /tmp/.t-s a" "${G[@]}" /bin/bash -c 'printf "#!/bin/sh\necho script \$0 \$1\n" > /tmp/.t-s; /tmp/.t-s a'
  rm -f "$RFS/tmp/.t-s"
  check "[$mode] runtime: 200 fork+exec cycles"              0   "n=200"             "${G[@]}" /bin/bash -c 'n=0; for i in $(seq 200); do /bin/true && n=$((n+1)); done; echo n=$n'
  check "[$mode] runtime: threads (sort --parallel=4)"       0   "300000"            "${G[@]}" /bin/bash -c 'seq 300000 | sort -rn --parallel=4 -S 8M | head -1'
  check "[$mode] runtime: guest signal handlers work"        0   "got-USR1"          "${G[@]}" /bin/bash -c 'trap "echo got-USR1" USR1; kill -USR1 $$'
  check "[$mode] runtime: guest cannot block SIGSYS"         0   "still-alive"       "${G[@]}" /usr/bin/perl -MPOSIX -e 'sigprocmask(SIG_BLOCK, POSIX::SigSet->new(31)); stat("/etc") or die; print "still-alive\\n"'
  check "[$mode] runtime: absolute symlinks stay in root (awk via /etc/alternatives)" 0 "42" "${G[@]}" /bin/bash -c "awk 'BEGIN{print 6*7}'"
  ln -sfn "$HOME/.bashrc" "$RFS/.t-escape"; ln -sfn /.t-loop "$RFS/.t-loop"
  check "[$mode] runtime: symlink to a host file is not followed out" 1 "No such file" "${G[@]}" /usr/bin/cat /.t-escape
  check "[$mode] runtime: symlink loop fails with ELOOP" 1 "Too many levels of symbolic links" "${G[@]}" /usr/bin/cat /.t-loop
  check "[$mode] runtime: '..' cannot climb out" 0 "PRETTY_NAME" "${G[@]}" /usr/bin/cat /../../../../etc/os-release
  rm -f "$RFS/.t-escape" "$RFS/.t-loop"
  check "[$mode] runtime: dpkg reads its database"           0   "coreutils"         "${G[@]}" /usr/bin/dpkg -l coreutils
  check "[$mode] runtime: absolute-path writes fail closed"  1   "Read-only file system" "${G[@]}" /usr/bin/rm /etc/hostname
}
runtime_checks fast     "$L" --root "$RFS"
runtime_checks fallback env LAMPARA_NO_OPENAT2=1 "$L" --root "$RFS"
runtime_checks device   "$AL" "$L" --root "$RFS"
G=("$L" --root "$RFS")

# Android's own filter traps with SIGSYS; the runtime must answer ENOSYS (found on device)
check "android-like filter: static busybox runs"   0   "hello"             "$AL" "$L" "$FIX/amd64/pkg/usr/bin/busybox" echo hello
check "android-like filter: blocked call reported" 0   "platform blocked syscall" env LAMPARA_DEBUG=1 "$AL" "$L" "$FIX/amd64/pkg/usr/bin/busybox" true
check "android-like filter: full runtime + rootfs" 0   "PRETTY_NAME=\"Ubuntu" "$AL" "${G[@]}" /bin/bash -c 'seq 1000 | sort -rn --parallel=4 | head -1 >/dev/null && cat /etc/os-release'
check "missing program reports ENOENT"             126 "errno 2"           "$L" /no/such/program
check "non-ELF file is rejected"                   126 "not an ELF"        "$L" /etc/hostname

printf '\n%d passed, %d failed\n' "$pass" "$fail"
[[ "$fail" == 0 ]]
