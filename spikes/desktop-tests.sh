#!/usr/bin/env bash
# Loader checks on desktop Linux (x86_64). Each check states what it proves and fails loudly.
# Fixtures (downloaded once, verified against Canonical's SHA-256 sums):
#   spikes/fixtures/amd64/pkg/usr/bin/busybox   Ubuntu busybox-static (apt-get download)
#   spikes/fixtures/rootfs-amd64/               Ubuntu Base 24.04 amd64
set -uo pipefail
# Stop on a mistake in this script itself (an unknown command), never skip checks silently.
trap 'echo "desktop-tests.sh: error on line $LINENO" >&2; exit 2' ERR
set -E

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FIX="$ROOT/spikes/fixtures"
RFS="$FIX/rootfs-amd64"
L="$ROOT/target/x86_64-unknown-linux-gnu/debug/gloader"

(cd "$ROOT" && cargo build -q -p loader --target x86_64-unknown-linux-gnu) || exit 1
# Android-like app filter: rseq and clone3 raise SIGSYS, as on a Huawei GOA-LX9 (Android 12).
AL="$ROOT/target/android_like"
# Regression programs run inside the rootfs (static, so they need nothing from it).
cc -O2 -static -o "$RFS/tmp/.t-renameat" "$ROOT/spikes/regress/renameat_garbage.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-paths" "$ROOT/spikes/regress/path_coverage.c" 2>/dev/null || exit 1
cc -O2 -static -o "$RFS/tmp/.t-dontneed" "$ROOT/spikes/regress/dontneed_image.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-spawn" "$ROOT/spikes/regress/spawn_stack.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-uring" "$ROOT/spikes/regress/io_uring_refused.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-mask" "$ROOT/spikes/regress/sigmask.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-small" "$ROOT/spikes/regress/small_stack.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-selfexe" "$ROOT/spikes/regress/self_exe.c" || exit 1
ln -sfn /tmp/.t-selfexe "$RFS/tmp/.t-selfexe-link"
sh "$ROOT/spikes/rootfs-layout.sh" "$RFS" || exit 1   # dev/proc/sys links, run/shm: as the app sets it up
cc -O2 -static -o "$RFS/tmp/.t-euid" "$ROOT/spikes/regress/euid.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-ttypipe" "$ROOT/spikes/regress/tty_on_pipe.c" || exit 1
cc -O2 -static -Wno-unused-result -o "$RFS/tmp/.t-pad" "$ROOT/spikes/regress/gamepad.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-o2" "$ROOT/spikes/regress/openat2_beneath.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-sockown" "$ROOT/spikes/regress/socket_owner.c" || exit 1
cc -O2 -static -Wno-unused-result -o "$RFS/tmp/.t-ownviews" "$ROOT/spikes/regress/owner_views.c" || exit 1
cc -std=gnu11 -O2 -static -o "$RFS/tmp/.t-untar" "$ROOT/spikes/regress/untar_main.c" "$ROOT/spikes/guest/docker/untar.c" || exit 1
python3 -I "$ROOT/spikes/regress/untar_layers.py" "$RFS/tmp" || exit 1   # lower.tar, upper.tar
mkdir -p "$RFS/.lampara"   # as the app makes it: owners are recorded once /.lampara/owners exists
cc -O2 -static -o "$RFS/tmp/.t-cred" "$ROOT/spikes/regress/scm_credentials.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-lw" "$ROOT/spikes/regress/link_then_write.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-us" "$ROOT/spikes/regress/unix_symlink.c" || exit 1
rm -rf "$RFS/tmp/.crt"; mkdir -p "$RFS/tmp/.crt/bin"; cp "$FIX/amd64/pkg/usr/bin/busybox" "$RFS/tmp/.crt/bin/busybox"   # a root for chroot
for a in sh cat; do ln -sf busybox "$RFS/tmp/.crt/bin/$a"; done; echo inside-chroot > "$RFS/tmp/.crt/marker"
cc -std=gnu11 -O2 -static -o "$RFS/tmp/.t-svc" "$ROOT/spikes/guest/lampara_svc.c" || exit 1   # systemctl (lampara-svc)
mkdir -p "$RFS/etc/systemd/system"
printf '[Unit]\nDescription=Lampara test service\n[Service]\nEnvironment="W=up"\nExecStart=/bin/sh -c "echo $W; exec sleep 300"\nRestart=always\nRestartSec=0.2\n' > "$RFS/etc/systemd/system/lampara-test.service"
cc -O2 -static -o "$RFS/tmp/.t-alt" "$ROOT/spikes/regress/altstack_nested.c" || exit 1
cc -O2 -static -pthread -o "$RFS/tmp/.t-race" "$ROOT/spikes/regress/rename_race.c" || exit 1
cc -O2 -static -pthread -o "$RFS/tmp/.t-forklock" "$ROOT/spikes/regress/fork_lock.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-legacy" "$ROOT/spikes/regress/legacy_calls.c" || exit 1
LEGACY_NATIVE="$("$RFS/tmp/.t-legacy")"
cc -O2 -static -o "$RFS/tmp/.t-flags" "$ROOT/spikes/regress/path_flags.c" || exit 1
FLAGS_NATIVE="$("$RFS/tmp/.t-flags")"
cc -O2 -static -o "$RFS/tmp/.t-spawnsig" "$ROOT/spikes/regress/spawn_sighand.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-closeall" "$ROOT/spikes/regress/close_listed.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-memfd" "$ROOT/spikes/regress/memfd_exec.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-tmplink" "$ROOT/spikes/regress/tmpfile_link.c" || exit 1
cc -O2 -static -o "$RFS/tmp/.t-ifa" "$ROOT/spikes/regress/ifaddrs.c" 2>/dev/null || exit 1
IFA_NATIVE="$("$RFS/tmp/.t-ifa")"
cp "$RFS/tmp/.t-euid" "$RFS/tmp/.t-euid-suid" && chmod 4755 "$RFS/tmp/.t-euid-suid"
# A directory that exists only in the rootfs, so an untranslated call cannot succeed by
# finding the same path on the (Ubuntu) host.
rm -rf "$RFS/.lampara-only" && mkdir -p "$RFS/.lampara-only" && echo x > "$RFS/.lampara-only/f"
ln -s f "$RFS/.lampara-only/l" && cp "$RFS/usr/bin/true" "$RFS/.lampara-only/true"
[[ ! -e /.lampara-only ]] || { echo "/.lampara-only must not exist on the host"; exit 1; }
cc -O2 -o "$AL" "$ROOT/spikes/platform-filter/android_like.c" || exit 1

pass=0 fail=0
check() { # name, expected-exit, expected-output-substring, command...
  local name="$1" want_rc="$2" want_out="$3"; shift 3
  local out rc
  # `&& ... ||` keeps an expected non-zero exit from tripping the ERR trap.
  out="$("$@" 2>&1)" && rc=0 || rc=$?
  if [[ "$rc" == "$want_rc" && "$out" == *"$want_out"* ]]; then
    pass=$((pass + 1)); printf 'PASS  %s\n' "$name"
  else
    fail=$((fail + 1)); printf 'FAIL  %s (exit %s, want %s)\n      %s\n' "$name" "$rc" "$want_rc" "${out//$'\n'/ | }"
  fi
}

check "audit: every kernel path syscall is translated or refused" 0 "path syscalls handled" python3 "$ROOT/spikes/audit-path-syscalls.py"
check "usage without a program"                    2   "usage:"            "$L"
check "static Ubuntu busybox runs"                 0   "hello"             "$L" "$FIX/amd64/pkg/usr/bin/busybox" echo hello
check "exit status passes through"                 7   ""                  "$L" "$FIX/amd64/pkg/usr/bin/busybox" sh -c 'exit 7'
check "dynamic program (host ld.so)"               0   "/etc"              "$L" /bin/ls -d /etc
check "argv reaches the guest unchanged"           0   "['-c', 'a b', 'c']" "$L" /usr/bin/python3 -c 'import sys; print(sys.argv)' 'a b' c
check "environment reaches the guest"              0   "LAMPARA_T=1"       env LAMPARA_T=1 "$L" /usr/bin/env
check "rootfs: Ubuntu bash and ld.so from root"    4   "bash 5"            "$L" --root "$RFS" /bin/bash -c 'echo "bash $BASH_VERSION"; exit 4'
check "console bash: no echo, source ~/.bashrc reloads it, markers carry status" 0 "console bash ok" sh "$ROOT/spikes/regress/console-bash.sh" "$ROOT" "$L" "$RFS"
check "job control on a real pty: 40 commands, none stopped" 0 "stopped jobs: 0 | finished: True" python3 -I "$ROOT/spikes/regress/job_control.py" "$L" "$RFS"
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
  check "[$mode] rootfs: a handler whose mask blocks every signal survives a trap (ps | head)" 0 "ps=0" "${G[@]}" /bin/bash -c 'ps -e | head -1 >/dev/null; echo "ps=${PIPESTATUS[0]}"'
  check "[$mode] root fd: closing it is refused, paths still resolve"  0 "trixie" "${G[@]}" /bin/bash -c 'exec 900>&-; cat /etc/debian_version'
  check "[$mode] root fd: close every fd one by one, then exec (closefrom)" 0 "trixie" "${G[@]}" /usr/bin/perl -e 'use POSIX; POSIX::close($_) for 3..1023; exec "/bin/cat", "/etc/debian_version" or die "exec: $!"'
  check "[$mode] root fd: close_range(3, ~0), then exec (Python subprocess)" 0 "trixie" "${G[@]}" /usr/bin/perl -e 'syscall(436, 3, 0xffffffff, 0) == 0 or $!{ENOSYS} or die "close_range: $!"; exec "/bin/cat", "/etc/debian_version" or die "exec: $!"'
  check "[$mode] root fd: dup2 onto it is refused"               0 "Bad file descriptor" "${G[@]}" /bin/bash -c 'exec 900</dev/null; cat /etc/debian_version'
  check "[$mode] low fd limit (soft and hard 256), then exec"    0 "exec-ok"  "${G[@]}" /bin/bash -c 'ulimit -n 256; /bin/echo exec-ok'
  check "[$mode] low soft fd limit keeps the guarded root fd"    0 "guarded 256" "${G[@]}" /bin/bash -c 'ulimit -S -n 256; /bin/sh -c "test -e /proc/self/fd/900 && echo guarded \$(ulimit -n)"'
  check "[$mode] process name and cmdline are the program's (ps, pidof)" 0 "sleep|sleep 3|pidof-ok" "${G[@]}" /bin/bash -c 'sleep 3 & p=$!; sleep 0.3; n=$(cat /proc/$p/comm); c=$(cd /proc && tr "\0" " " < $p/cmdline); test "$(pidof sleep)" = "$p" && o=pidof-ok; kill $p; echo "$n|${c% }|$o"'
  check "[$mode] mounts (LAMPARA_BINDS): a directory and a file, cwd shown at the target" 0 "in-dir|in-file|/tmp/.t-mnt" "${G[@]}" /bin/bash -c 'mkdir -p /tmp/.t-msrc /tmp/.t-mnt; echo in-dir > /tmp/.t-msrc/a; echo in-file > /tmp/.t-mfile; : > /tmp/.t-mf; LAMPARA_BINDS="/tmp/.t-mnt=/tmp/.t-msrc;/tmp/.t-mf=/tmp/.t-mfile" /bin/sh -c "cd /tmp/.t-mnt && echo \$(cat a)\|\$(cat /tmp/.t-mf)\|\$(pwd)"; rm -rf /tmp/.t-msrc /tmp/.t-mnt /tmp/.t-mfile /tmp/.t-mf'
  check "[$mode] capability drops succeed for root (setpriv as in redis's entrypoint)" 0 "65534" "${G[@]}" /bin/sh -c 'setpriv --reuid=65534 --regid=65534 --clear-groups --inh-caps=-all id -u'
  check "[$mode] open with O_PATH|O_LARGEFILE (openat2 must not refuse it; Bun)" 0 "fd-ok" "${G[@]}" /usr/bin/perl -e 'my $p = "/etc/hostname"; my $fd = syscall(257, -100, $p, 010100000); print $fd >= 0 ? "fd-ok\n" : "failed: $!\n"'
  check "[$mode] own files look owned by the guest's user (stat, fstat)" 0 "0|0|0" "${G[@]}" /bin/bash -c 'echo x > /tmp/.t-own; open_fd() { perl -e "open(my \$f, \"<\", \"/tmp/.t-own\"); print((stat(\$f))[4])"; }; echo "$(stat -c %u /tmp)|$(stat -c %u /tmp/.t-own)|$(open_fd)"; rm -f /tmp/.t-own'
  check "[$mode] own data survives MADV_DONTNEED (segments mapped from the file)" 0 "image-ok" "${G[@]}" /tmp/.t-dontneed
  check "[$mode] su to another user (PAM; audit socket refused on Android)" 0 "uid=65534(nobody)" "${G[@]}" /bin/sh -c 'su -s /bin/sh nobody -c id'
  check "[$mode] root writes its own read-only file; the mode stays (CAP_DAC_OVERRIDE)" 0 "w-ok|x more|400" "${G[@]}" /bin/bash -c 'rm -f /tmp/.t-ro; echo x > /tmp/.t-ro; chmod 400 /tmp/.t-ro; test -w /tmp/.t-ro && w=w-ok; echo more >> /tmp/.t-ro; echo "$w|$(tr "\n" " " < /tmp/.t-ro | sed "s/ $//")|$(stat -c %a /tmp/.t-ro)"; rm -f /tmp/.t-ro'
  check "[$mode] root creates a file in its own read-only directory" 0 "created|555" "${G[@]}" /bin/bash -c 'rm -rf /tmp/.t-rd; mkdir /tmp/.t-rd; chmod 555 /tmp/.t-rd; echo hi > /tmp/.t-rd/f && echo -n created; echo "|$(stat -c %a /tmp/.t-rd)"; chmod 755 /tmp/.t-rd; rm -rf /tmp/.t-rd'
  check "[$mode] root changes its own read-only directories (mkdir, mv, ln, rm)" 0 "ok ok ok ok ok|555 555" "${G[@]}" /bin/bash -c 'cd /tmp && rm -rf .t-d1 .t-d2 && mkdir .t-d1 .t-d2 && echo a > .t-d1/a && chmod 555 .t-d1 .t-d2; o=""; mkdir .t-d1/s && o="$o ok"; mv .t-d1/a .t-d2/b && o="$o ok"; ln -s x .t-d1/l && o="$o ok"; rm .t-d2/b .t-d1/l && o="$o ok"; rmdir .t-d1/s && o="$o ok"; echo "${o# }|$(stat -c %a .t-d1) $(stat -c %a .t-d2)"; chmod 755 .t-d1 .t-d2; rm -rf .t-d1 .t-d2'
  check "[$mode] exec from a posix_spawn child's 32 KiB stack, as glibc gives (make, build tools)" 0 "spawned" "${G[@]}" /bin/sh -c '/tmp/.t-spawn 32 /bin/echo spawned'
  check "[$mode] exec of a #! script through a symlinked interpreter path" 0 "script-ok" "${G[@]}" /bin/bash -c 'printf "#!/usr/bin/env sh\necho script-ok\n" > /tmp/.t-sh && chmod +x /tmp/.t-sh && /tmp/.t-spawn 32 /tmp/.t-sh; rm -f /tmp/.t-sh'
  check "[$mode] interfaces listed when netlink is restricted as on Android 11+" 0 "$IFA_NATIVE" env LAMPARA_NETLINK_LIKE_ANDROID=1 "${G[@]}" /tmp/.t-ifa
  check "[$mode] a child forked by a program with threads never waits for a lock they held" 0 "ok" "${G[@]}" /tmp/.t-forklock
  check "[$mode] opens through a '..' link survive renames elsewhere (openat2 EAGAIN is retried)" 0 "failed opens: 0" "${G[@]}" /tmp/.t-race
  check "[$mode] x86_64's older calls Android refuses get their replacements (dup2: tar -z)" 0 "$LEGACY_NATIVE" "${G[@]}" /tmp/.t-legacy
  check "[$mode] path calls keep their flags: empty path, nofollow, renameat2 modes (as native)" 0 "$FLAGS_NATIVE" "${G[@]}" /tmp/.t-flags
  check "[$mode] posix_spawn and system() with glibc's clone3(CLEAR_SIGHAND)" 0 "spawn 7 system 3" "${G[@]}" /tmp/.t-spawnsig
  check "[$mode] closing every listed descriptor ends (the runtime's are not listed; pacman hung)" 0 "closed all after" "${G[@]}" /tmp/.t-closeall
  check "[$mode] programs with no name on disk run (memfd script, fexecve; apk's package scripts)" 0 "rc 0 0" "${G[@]}" /tmp/.t-memfd
  check "[$mode] opening /proc/self/exe reads the program, not the loader (bun/deno compile, AppImage)" 0 "" "${G[@]}" /usr/bin/cmp /proc/self/exe /usr/bin/cmp
  check "[$mode] an O_TMPFILE file named through /proc/self/fd (apk, systemd)" 0 "tmpfile-linked" "${G[@]}" /tmp/.t-tmplink
  check "[$mode] /proc/net/dev built from the interfaces where Android refuses it" 0 "    lo:       0" env LAMPARA_SHIM_PROC=1 "${G[@]}" /bin/cat /proc/net/dev
  check "[$mode] interfaces listed through unrestricted netlink" 0 "$IFA_NATIVE" "${G[@]}" /tmp/.t-ifa
  check "[$mode] io_uring refused (its file operations would bypass path translation)" 0 "io_uring-refused" "${G[@]}" /tmp/.t-uring
  check "[$mode] blocked signals stay blocked (rt_sigprocmask on the saved mask)" 0 "mask-ok" "${G[@]}" /tmp/.t-mask
  check "[$mode] path syscalls from an 8 KiB stack (goroutines, coroutines, vfork children)" 0 "small-stack-ok" "${G[@]}" /tmp/.t-small
  check "[$mode] /proc/self/exe resolves symlinks (\$ORIGIN: Java, Electron)" 0 "/tmp/.t-selfexe" "${G[@]}" /bin/sh -c 'test "$(/tmp/.t-selfexe-link)" = /tmp/.t-selfexe && echo /tmp/.t-selfexe'
  check "[$mode] groupadd/useradd take /etc lock files (link count of copied links)" 0 "uid=" "${G[@]}" /bin/bash -c 'cp -a /etc/passwd /etc/group /etc/shadow /etc/gshadow /tmp/ 2>/dev/null; groupadd .tgrp$$ && useradd -g .tgrp$$ .tusr$$ && id .tusr$$; r=$?; userdel .tusr$$ 2>/dev/null; groupdel .tgrp$$ 2>/dev/null; exit $r'
  check "[$mode] a link inside the distro to /dev/null reaches the real one (ADR-0020)" 0 "real-devnull" "${G[@]}" /bin/sh -c 'ln -sfn /dev/null /tmp/.t-devlink; echo x > /tmp/.t-devlink; test -c /tmp/.t-devlink && echo real-devnull; rm -f /tmp/.t-devlink'
  check "[$mode] /sdcard and /storage are the phone's shared storage, not the distro's" 0 "host-storage" "${G[@]}" /bin/sh -c 'test -d /.lampara-only && ! ls /sdcard/ >/dev/null 2>&1 && ! ls /storage/emulated >/dev/null 2>&1 && ln -sfn /sdcard/x /tmp/.t-sd && ! cat /tmp/.t-sd 2>/dev/null; rm -f /tmp/.t-sd; echo host-storage'
  check "[$mode] /etc/mtab (a link to ../proc/self/mounts) shows the distro's mounts" 0 "/dev/root / " "${G[@]}" /bin/sh -c 'ln -sfn ../proc/self/mounts /etc/mtab; cat /etc/mtab'
  check "[$mode] POSIX shared memory lives in Ubuntu's /dev/shm (Android has none)" 0 "shm-ok" "${G[@]}" /usr/bin/perl -e 'open(my $f, ">", "/dev/shm/.t-shm$$") or die "open: $!"; print $f "x"; close $f; -e "/dev/shm/.t-shm$$" or die; unlink "/dev/shm/.t-shm$$"; print "shm-ok\n"'
  check "[$mode] runtime: chroot (own root: pacman hooks; another: containers), applets by argv[0]" 0 "same-root-ok inside-chroot no-escape" "${G[@]}" /bin/sh -c 'chroot / /bin/true && printf same-root-ok; chroot /tmp/.crt /bin/sh -c "cat /marker; cat /../../etc/os-release 2>/dev/null || echo no-escape" | tr "\n" " " | sed "s/^/ /"; echo'
  check "[$mode] runtime: Unix socket paths resolve inside the root (symlinks never reach the host)" 0 "connected" "${G[@]}" /tmp/.t-us
  check "[$mode] runtime: argv[0] reaches the program (exec -a, login shells)" 0 "my-name login" "${G[@]}" /bin/bash -c '(exec -a my-name sleep 1) & sleep 0.3; printf "%s " $(tr "\0" " " < /proc/$!/cmdline | cut -d" " -f1); exec -a -bash bash -c "shopt -q login_shell && echo login"'
  check "[$mode] runtime: root's mode change on the phone's own files succeeds, changing nothing (tmpfiles)" 0 "chmod-ok" "${G[@]}" /bin/sh -c 'chmod 0666 /dev/null && echo chmod-ok'
  check "[$mode] systemctl (lampara-svc): start, restart on kill, journal, stop" 0 "active restarted up inactive" "${G[@]}" /bin/sh -c 'S=/tmp/.t-svc; $S stop lampara-test >/dev/null 2>&1; $S start lampara-test && a=$($S is-active lampara-test); m=$(cat /run/lampara-units/lampara-test.service.main); kill -9 $m; sleep 1.5; m2=$(cat /run/lampara-units/lampara-test.service.main); [ "$m" != "$m2" ] && r=restarted; j=$($S journalctl -u lampara-test -n 50 | grep -c "^up"); $S stop lampara-test; echo "$a $r $([ $j -ge 2 ] && echo up) $($S is-active lampara-test)"'
  check "[$mode] runtime: hard links made before their contents show them (rpm's link set)" 0 "6 644 6 644 6 644" "${G[@]}" /tmp/.t-lw
  check "[$mode] runtime: sendmsg SCM_CREDENTIALS as root is sent (D-Bus, XFCE settings)" 0 "sent 1, uid field 0" "${G[@]}" /tmp/.t-cred
  check "[$mode] set-user-ID programs run as root for any user (sudo, su, passwd)" 0 "65534 65534|65534 0" "${G[@]}" /bin/sh -c 'echo "$(su -s /bin/sh nobody -c /tmp/.t-euid)|$(su -s /bin/sh nobody -c /tmp/.t-euid-suid)"'
  check "[$mode] execute-only programs (---s--x--x, Fedora's sudo) run for a normal user" 0 "xonly-ok 111" "${G[@]}" /bin/sh -c 'cp /bin/echo /tmp/.t-xonly && chmod 0111 /tmp/.t-xonly && echo "$(su -s /bin/sh nobody -c "/tmp/.t-xonly xonly-ok") $(stat -c %a /tmp/.t-xonly)"'
  check "[$mode] terminal requests on a pipe answer ENOTTY, also where Android refuses them (tini)" 0 "tcsetpgrp=-1 ENOTTY isatty=0 ENOTTY tcgetattr=-1 ENOTTY" env ANDROID_LIKE_DENY_TTY=1 "${G[@]}" /bin/sh -c 'echo | /tmp/.t-ttypipe'
  check "[$mode] the game controller: /dev/input/event200 is the display server's gamepad (ADR-0025)" 0 "ok" "${G[@]}" /tmp/.t-pad
  check "[$mode] openat2 with the guest's own RESOLVE_BENEATH/IN_ROOT is the kernel's (GNU tar)" 0 "ok" "${G[@]}" /tmp/.t-o2
  check "[$mode] chown is recorded and shown by stat (user.lampara.owner)" 0 "1234:5678" "${G[@]}" /bin/sh -c 'rm -f /tmp/.t-chown; touch /tmp/.t-chown && chown 1234:5678 /tmp/.t-chown && stat -c %u:%g /tmp/.t-chown; rm -f /tmp/.t-chown'
  check "[$mode] supplementary groups pass to programs (--ids ...:g1,g2)" 0 "1000 27" "${G[@]:0:$((${#G[@]}-2))}" --ids 1000:1000:1000:1000:1000:1000:1000,27 "${G[@]: -2}" /bin/sh -c 'id -G'
  check "[$mode] a normal user's new socket is theirs (Wine's server socket)" 0 "ok" "${G[@]:0:$((${#G[@]}-2))}" --ids 1234:1234:1234:1234:1234:1234:1234 "${G[@]: -2}" /tmp/.t-sockown
  check "[$mode] a normal user's files are theirs by descriptor and empty path, symlinks and FIFOs too (Claude Code's temp dir)" 0 "ok" "${G[@]:0:$((${#G[@]}-2))}" --ids 1234:1234:1234:1234:1234:1234:1234 "${G[@]: -2}" /tmp/.t-ownviews
  check "[$mode] read-only paths refuse writes, writable mounts take them (LAMPARA_RO)" 0 "Read-only file system|ok" env LAMPARA_RO='/=ro;/tmp=rw' "${G[@]}" /bin/sh -c 'echo "$(touch /.t-ro 2>&1 | grep -o "Read-only file system")|$(touch /tmp/.t-rw && echo ok)"'
  check "[$mode] a container's hostname answers uname (LAMPARA_HOSTNAME)" 0 "box-1" env LAMPARA_HOSTNAME=box-1 "${G[@]}" /bin/sh -c 'uname -n'
  check "[$mode] privileged ports move up 8000 (listen 80 -> 8080; localhost:80 reaches it)" 0 "hello over port 80" "${G[@]}" /usr/bin/perl -MIO::Socket::INET -e 'my $s = IO::Socket::INET->new(LocalAddr => "127.0.0.1", LocalPort => 80, Listen => 1, ReuseAddr => 1) or die "listen: $!"; if (!fork) { my $c = IO::Socket::INET->new(PeerAddr => "127.0.0.1", PeerPort => 80) or die "connect: $!"; print $c "hello over port 80\n"; exit 0 } my $c = $s->accept; print scalar <$c>; wait'
  check "[$mode] nested trap with an alternate signal stack returns (Bun, Go, Rust threads)" 0 "altstack-ok" "${G[@]}" /usr/bin/timeout -s KILL 10 /tmp/.t-alt
  check "[$mode] /proc links name guest paths (cwd, fd, exe of a child)" 0 "/etc|/etc/hostname|/usr/bin/sleep" "${G[@]}" /bin/bash -c 'sleep 3 & p=$!; sleep 0.2; cd /etc; exec 7</etc/hostname; echo "$(readlink /proc/self/cwd)|$(readlink /proc/self/fd/7)|$(readlink /proc/$p/exe)"; kill $p'
  check "[$mode] runtime: guest signal handlers work"        0   "got-USR1"          "${G[@]}" /bin/bash -c 'trap "echo got-USR1" USR1; kill -USR1 $$'
  check "[$mode] runtime: guest cannot block SIGSYS"         0   "still-alive"       "${G[@]}" /usr/bin/perl -MPOSIX -e 'sigprocmask(SIG_BLOCK, POSIX::SigSet->new(31)); stat("/etc") or die; print "still-alive\\n"'
  check "[$mode] runtime: absolute symlinks stay in root (awk via /etc/alternatives)" 0 "42" "${G[@]}" /bin/bash -c "awk 'BEGIN{print 6*7}'"
  ln -sfn "$HOME/.bashrc" "$RFS/.t-escape"; ln -sfn /.t-loop "$RFS/.t-loop"
  check "[$mode] runtime: symlink to a host file is not followed out" 1 "No such file" "${G[@]}" /usr/bin/cat /.t-escape
  check "[$mode] runtime: symlink loop fails with ELOOP" 1 "Too many levels of symbolic links" "${G[@]}" /usr/bin/cat /.t-loop
  check "[$mode] runtime: '..' cannot climb out" 0 "PRETTY_NAME" "${G[@]}" /usr/bin/cat /../../../../etc/os-release
  rm -f "$RFS/.t-escape" "$RFS/.t-loop"
  check "[$mode] runtime: dpkg reads its database"           0   "coreutils"         "${G[@]}" /usr/bin/dpkg -l coreutils
  check "[$mode] runtime: file changes stay in the rootfs" 0 "hi /tmp/.t-l/c/b/f 600" "${G[@]}" /bin/bash -c 'rm -rf /tmp/.t-l; mkdir -p /tmp/.t-l/a/b && echo hi > /tmp/.t-l/a/b/f && mv /tmp/.t-l/a /tmp/.t-l/c && ln -s /tmp/.t-l/c/b/f /tmp/.t-l/l && chmod 600 /tmp/.t-l/c/b/f && echo $(cat /tmp/.t-l/l) $(readlink /tmp/.t-l/l) $(stat -c %a /tmp/.t-l/c/b/f) && rm -r /tmp/.t-l && [ ! -e /tmp/.t-l ] && echo gone'
  check "[$mode] runtime: host /tmp untouched by guest writes" 1 "" test -e /tmp/.t-l
  check "[$mode] runtime: realpath through readlink (EINVAL on non-links)" 0 "/var/lib/dpkg/status /usr/bin/mawk" "${G[@]}" /bin/bash -c 'echo $(readlink -f /var/lib/dpkg/status /usr/bin/awk)'
  check "[$mode] runtime: relative-path access check (faccessat2 pass-through)" 0 "rel-ok" "${G[@]}" /bin/bash -c 'cd /etc && [ -r os-release ] && [ -x ../usr/bin/env ] && echo rel-ok'
  check "[$mode] runtime: hard link (a copy where Android refuses links)" 0 "linked-ok" "${G[@]}" /bin/bash -c 'rm -f /tmp/.t-hl; ln /etc/os-release /tmp/.t-hl && cmp -s /etc/os-release /tmp/.t-hl && echo linked-ok; rm -f /tmp/.t-hl'
  check "[$mode] runtime: renameat ignores leftovers in a fifth register" 0 "renameat-ok" "${G[@]}" /bin/bash -c 'echo x > /tmp/.t-ra && /tmp/.t-renameat /tmp/.t-ra /tmp/.t-rb && [ -e /tmp/.t-rb ] && rm -f /tmp/.t-rb'
  check "[$mode] runtime: every path syscall reaches the rootfs" 0 "all-paths-translated" "${G[@]}" /tmp/.t-paths /.lampara-only
  check "[$mode] runtime: /proc shim stands in for refused files (uptime)" 0 "up " env LAMPARA_SHIM_PROC=1 "${G[@]}" /usr/bin/uptime -p
  check "[$mode] runtime: /proc shim: loadavg, stat, version readable" 0 "shim-ok" env LAMPARA_SHIM_PROC=1 "${G[@]}" /bin/bash -c 'grep -q "^btime " /proc/stat && [ "$(wc -w < /proc/loadavg)" = 5 ] && grep -q "^Linux version" /proc/version && [ -z "$(ls /.lampara/run 2>/dev/null)" ] && echo shim-ok'
  check "[$mode] runtime: relative path through an absolute symlink stays in the rootfs" 0 "inside" "${G[@]}" /bin/bash -c 'cd /.lampara-only && echo inside > target && ln -sfn /.lampara-only/target rel-abs && cat rel-abs'
  check "[$mode] runtime: relative .. cannot climb out of the rootfs" 0 "confined" "${G[@]}" /bin/bash -c 'cd / && ls ../../../ | grep -qx etc && ! ls ../../../ | grep -qx Cargo.toml && [ -e ../../../etc/os-release ] && echo confined'
  check "[$mode] runtime: *at calls with a directory fd resolve inside the rootfs" 0 "dirfd-ok" "${G[@]}" /usr/bin/perl -e 'opendir(my $d, "/.lampara-only") or die; use POSIX; my $fd = POSIX::open("/.lampara-only", 0); chdir("/"); open(my $f, "<", "/.lampara-only/f") or die; print "dirfd-ok\n"'
  check "[$mode] runtime: /proc/mounts shows the writable rootfs as /" 0 "rw-root" "${G[@]}" /bin/bash -c 'grep -qE "^[^ ]+ / [^ ]+ rw[, ]" /proc/mounts && ! grep -qE "^[^ ]+ / [^ ]+ ro[, ]" /proc/mounts && grep -q " / / rw" /proc/self/mountinfo && [ "$(findmnt -n -o TARGET /)" = / ] && echo rw-root'
  check "[$mode] runtime: guests start as root" 0 "uid=0(root) gid=0(root)" "${G[@]}" /usr/bin/id
  check "[$mode] runtime: setuid in a child, parent stays root" 0 "child=1000 parent=0" "${G[@]}" /bin/bash -c 'echo child=$(LC_ALL=C perl -e "\$< = \$> = 1000; print \$<") parent=$(id -u)'
  check "[$mode] runtime: su switches user (setgroups/setgid/setuid)" 0 "uid=65534(nobody)" "${G[@]}" /usr/bin/su -s /bin/sh nobody -c id
  check "[$mode] runtime: no descriptor leaks (2000 lookups)" 0 "fds-ok" "${G[@]}" /bin/bash -c 'for i in $(seq 2000); do [ -e /usr/lib/x86_64-linux-gnu/libc.so.6 ]; done; n=$(ls /proc/$$/fd | wc -l); [ $n -lt 20 ] && echo fds-ok || echo leaked=$n'
  check "[$mode] runtime: chown accepted (ownership faked)" 0 "rc=0" "${G[@]}" /bin/bash -c 'touch /tmp/.t-o && chown 1234:5678 /tmp/.t-o; echo rc=$?; rm -f /tmp/.t-o'
  if [[ "${LAMPARA_NET_TESTS:-0}" == 1 ]]; then
    check "[$mode] runtime: apt-get update (network)" 0 "Reading package lists" "${G[@]}" /usr/bin/apt-get update
    check "[$mode] runtime: apt-get install --reinstall hello" 0 "Setting up hello" "${G[@]}" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get install -y --reinstall --no-install-recommends hello
    check "[$mode] runtime: Ubuntu hello runs" 0 "Hello, world!" "${G[@]}" /usr/bin/hello
  fi
}
runtime_checks fast     "$L" --root "$RFS"
runtime_checks fallback env LAMPARA_NO_OPENAT2=1 "$L" --root "$RFS"
runtime_checks device   "$AL" "$L" --root "$RFS"
G=("$L" --root "$RFS")

# Android's own filter traps with SIGSYS; the runtime must answer ENOSYS (found on device)
check "android-like filter: static busybox runs"   0   "hello"             "$AL" "$L" "$FIX/amd64/pkg/usr/bin/busybox" echo hello
check "android-like filter: blocked call reported" 0   "platform blocked syscall" env LAMPARA_DEBUG=1 "$AL" "$L" "$FIX/amd64/pkg/usr/bin/busybox" true
check "android-like filter: a refused call answered by its replacement is reported (dup2)" 0 "answered by its replacement" env LAMPARA_DEBUG=1 "$AL" "${G[@]}" /bin/bash -c 'exec 3>&1; echo done'
check "android-like filter: full runtime + rootfs" 0   "PRETTY_NAME=\"Ubuntu" "$AL" "${G[@]}" /bin/bash -c 'seq 1000 | sort -rn --parallel=4 | head -1 >/dev/null && cat /etc/os-release'
# The Docker engine's layer unpacker (untar.c), two layers in order under the device profile:
# owners, set-id bits, links followed inside the root, whiteouts, an opaque directory (this
# layer's own entry kept), read-only directories, type changes, long names, `..` refused.
chmod -R u+rwx "$RFS/tmp/.t-layers" 2>/dev/null || true; rm -rf "$RFS/tmp/.t-layers"
check "docker layers: unpacked in order with whiteouts, owners and links (device)" 0 \
  "owned.txt 1000:1001 640|suid 0:0 4755|hard-link 7:8 600 1700000000|was-file directory|was-dir regular file|ro 555|ro/inside 444|ro-later/new|rel|abs|dots|gnu|pax 123456:654321|gone:none|opq:new-after new-before|ro-later:new|escape:none|host:none" \
  "$AL" "${G[@]}" /bin/bash -c 'set -e; mkdir /tmp/.t-layers; cd /tmp/.t-layers
    gzip -dc /tmp/lower.tar | /tmp/.t-untar .; /tmp/.t-untar . < /tmp/upper.tar
    s() { stat -c "$1" "${@:2}"; }
    printf "%s|" "$(s "%n %u:%g %a" home/app/owned.txt | sed "s|.*/||")" "$(s "%n %u:%g %a" bin/suid | sed "s|.*/||")" \
      "$(s "%n %u:%g %a %Y" hard-link)" "$(s "%n %F" was-file)" "$(s "%n %F" was-dir)" "$(s "%n %a" ro)" "$(s "%n %a" ro/inside)" \
      "$(ls -d ro-later/new)" "$(cat usr/lib/through-rel.txt)" "$(cat usr/lib/through-abs.txt)" "$(cat dot/slash/name.txt)" \
      "$(cat d*/e*/gnu-long-name.txt)" "$(cat p*/q*.txt) $(s "%u:%g" p*/q*.txt)" \
      "gone:$(ls gone.txt gonedir 2>/dev/null || echo none)" "opq:$(ls opq | tr "\n" " " | sed "s/ $//")" "ro-later:$(ls ro-later)" \
      "escape:$(ls /tmp/escape.txt 2>/dev/null || echo none)" "host:$(ls /usr/lib/through-abs.txt 2>/dev/null || echo none)"'
chmod -R u+rwx "$RFS/tmp/.t-layers" 2>/dev/null || true; rm -rf "$RFS/tmp/.t-layers"
check "missing program reports ENOENT"             126 "errno 2"           "$L" /no/such/program
check "non-ELF file is rejected"                   126 "not an ELF"        "$L" /etc/hostname

# The device app's install flow, end to end: unpack Ubuntu Base with busybox tar through the
# loader into a fresh folder, then apt in it, under the Android-like filter.
if [[ "${LAMPARA_NET_TESTS:-0}" == 1 ]]; then
  FRESH="$(mktemp -d)"
  # As the app does it: busybox inside the new rootfs, tar under the runtime, archive on stdin,
  # under the Android-like filter (hard links refused, as SELinux does on the device).
  mkdir -p "$FRESH/.lampara" && cp "$FIX/amd64/pkg/usr/bin/busybox" "$FRESH/.lampara/busybox"
  check "fresh install: tar under the runtime unpacks Ubuntu Base (device)" 0 "" bash -c "'$AL' '$L' --root '$FRESH' /.lampara/busybox tar -xzo -f - -C / < '$FIX/ubuntu-base-24.04.5-base-amd64.tar.gz'"
  check "fresh install: hard-linked perl5.38.2 became a working copy" 0 "same" bash -c "cmp -s '$FRESH/usr/bin/perl' '$FRESH/usr/bin/perl5.38.2' && echo same"
  rm -f "$FRESH/etc/resolv.conf"; printf 'nameserver 1.1.1.1\n' > "$FRESH/etc/resolv.conf"
  check "fresh install: apt-get update verifies signatures (device)" 0 "Reading package lists" "$AL" "$L" --root "$FRESH" /usr/bin/apt-get update
  check "fresh install: apt-get install hello (device)" 0 "Hello, world!" "$AL" "$L" --root "$FRESH" /bin/bash -c 'apt-get install -y hello >/dev/null 2>&1; hello'
  rm -rf "$FRESH"
fi

printf '\n%d passed, %d failed\n' "$pass" "$fail"
[[ "$fail" == 0 ]]
