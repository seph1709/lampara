#!/bin/sh
# Lampara on-device conformance check. Runs every check and reports all results in one go,
# so one run on a phone finds every problem instead of one per install.
# Runs inside the installed Ubuntu, under the runtime. LAMPARA_DEBUG=1 makes every program
# list the syscalls Android's app filter refuses on this device.

# Android's refusals are listed once, from one program; detail lines leave them out.
blocked="$(LAMPARA_DEBUG=1 /bin/true 2>&1 | sed -n 's/^lampara: platform blocked syscall \([0-9]*\).*/\1/p' | sort -un | tr '\n' ' ')"
pass=0
fail=0
ok()  { pass=$((pass + 1)); echo "PASS  $1"; }
bad() { fail=$((fail + 1)); echo "FAIL  $1"; }
try() { name="$1"; shift; if "$@" >/tmp/.diag.out 2>&1; then ok "$name"; else bad "$name"; grep -v '^lampara: platform blocked' /tmp/.diag.out | sed 's/^/      /' | head -8; fi; }

echo "== Lampara diagnose"
echo "kernel: $(uname -srm)"
echo "ubuntu: $(. /etc/os-release && echo "$PRETTY_NAME")"
echo "android refuses syscalls: ${blocked:-none} (answered ENOSYS; programs fall back)"

# A directory that exists only in the rootfs (Android has no such path), with a file, a
# symlink and a program, for the path syscall coverage program.
D=/.lampara-diag
rm -rf "$D" && mkdir -p "$D" && echo x > "$D/f" && ln -s f "$D/l" && cp /usr/bin/true "$D/true"

try "every path syscall reaches the rootfs (75 kernel calls)" /.lampara/path_coverage "$D"
try "renameat ignores a fifth register" sh -c "echo x > $D/a && /.lampara/renameat_garbage $D/a $D/b"
try "rename / mv" sh -c "echo x > $D/m && mv $D/m $D/n && test -e $D/n"
try "hard link (copy where Android refuses)" sh -c "ln $D/f $D/h && cmp -s $D/f $D/h"
try "symlink and readlink -f" sh -c "test \"\$(readlink -f $D/l)\" = $D/f"
try "statfs (df)" df -h /
try "root filesystem writable in /proc/mounts" sh -c "grep -qE '^[^ ]+ / [^ ]+ rw[, ]' /proc/mounts"
try "chmod and stat" sh -c "chmod 600 $D/f && test \"\$(stat -c %a $D/f)\" = 600"
try "mkdir -p / rm -r" sh -c "mkdir -p $D/x/y/z && rm -r $D/x && test ! -e $D/x"
try "root identity" sh -c "test \"\$(id -u)\" = 0"
try "su to another user" sh -c "su -s /bin/sh nobody -c id | grep -q nobody"
try "pipes, subshells, 50 fork+exec" sh -c 'n=0; for i in $(seq 50); do /bin/true && n=$((n+1)); done; test $n = 50'
try "threads (sort --parallel=4)" sh -c 'seq 100000 | sort -rn --parallel=4 | head -1 | grep -q 100000'
try "Unix socket in the rootfs" sh -c "perl -MIO::Socket::UNIX -e 'my \$s=IO::Socket::UNIX->new(Local=>\"$D/sock\",Listen=>1) or die \$!; my \$c=IO::Socket::UNIX->new(Peer=>\"$D/sock\") or die \$!; print \"ok\"'"
try "uptime (/proc/uptime, shimmed if Android refuses it)" uptime -p
try "load average (/proc/loadavg)" sh -c "test \"\$(wc -w < /proc/loadavg)\" = 5"
try "memory (free)" free -h
try "processes (ps)" sh -c "ps -e | grep -q bash"
try "process names (pidof, /proc/N/cmdline)" sh -c 'sleep 3 & p=$!; sleep 0.2; test "$(pidof sleep)" = "$p"; r=$?; kill $p; exit $r'
try "close every descriptor, then run a program (Python subprocess)" perl -e 'use POSIX; POSIX::close($_) for 3..1023; exec "/bin/true" or die "exec: $!"'
try "low file limit, then run a program" sh -c 'ulimit -n 256; /bin/true'
try "program data survives memory release (Bun programs, Claude Code)" /.lampara/dontneed_image
try "blocked signals stay blocked (terminal jobs, bash)" /.lampara/sigmask
try "system calls from small stacks (Go, coroutines)" /.lampara/small_stack
try "refused calls under an alternate signal stack (Bun, Claude Code)" /.lampara/altstack_nested
try "programs start from small spawn stacks (make, build tools)" /.lampara/spawn_stack 32 /bin/true
try "io_uring refused (its file operations would bypass Ubuntu's folder)" /.lampara/io_uring_refused
try "root writes read-only files and folders (dpkg, installers)" sh -c 'cd /tmp && rm -rf .diag-ro && mkdir .diag-ro && echo x > .diag-ro/f && chmod 400 .diag-ro/f && chmod 555 .diag-ro && echo y >> .diag-ro/f && mkdir .diag-ro/s && rmdir .diag-ro/s; r=$?; chmod 755 .diag-ro; rm -rf .diag-ro; exit $r'
try "shared memory in /dev/shm (Python multiprocessing)" sh -c 'echo x > /dev/shm/.diag && test -s /dev/shm/.diag; r=$?; rm -f /dev/shm/.diag; exit $r'
# Ubuntu's own (glibc) busybox lists interfaces over netlink, as glibc's getifaddrs does.
try "network interfaces (Node os.networkInterfaces, ip addr)" sh -c '/.lampara/busybox ip -o addr | grep -q inet'
try "interface list (ip link, if_nameindex)" sh -c '/.lampara/busybox ip -o link | grep -q "lo:"'

try "/proc links show Ubuntu paths" sh -c 'cd /etc && test "$(readlink /proc/self/cwd)" = /etc'
try "own files look owned by you (git, ssh, Claude Code check this)" sh -c 'echo x > /tmp/.diag-own; test "$(stat -c %u /tmp/.diag-own)" = "$(id -u)" && perl -e "open(my \$f, q(<), q(/tmp/.diag-own)); exit(((stat(\$f))[4]) == $(id -u) ? 0 : 1)"; r=$?; rm -f /tmp/.diag-own; exit $r'
try "open a path-only descriptor with extra flags (Bun programs)" perl -e 'my $p = "/etc/hostname"; my $n = (`uname -m` =~ /aarch64/) ? 56 : 257; my $fd = syscall($n, -100, $p, ($n == 56 ? 010400000 : 010100000)); exit($fd >= 0 ? 0 : 1)'
try "DNS lookup" getent hosts ports.ubuntu.com
try "apt package database consistent" apt-get check
try "dpkg database readable" sh -c "dpkg -l coreutils | grep -q '^ii'"

# Information only (not failures): what Android itself allows apps here.
info() { name="$1"; shift; if "$@" >/tmp/.diag.out 2>&1; then echo "INFO  $name: yes"; else echo "INFO  $name: no ($(head -1 /tmp/.diag.out))"; fi; }
try "servers on a normal port (9090)" perl -MIO::Socket::INET -e 'IO::Socket::INET->new(LocalPort => 9090, Listen => 1, ReuseAddr => 1) or die "$!\n"'
try "ports below 1024 move up 8000 (80 -> 8080)" sh -c 'perl -MIO::Socket::INET -e "IO::Socket::INET->new(LocalPort => 80, Listen => 1, ReuseAddr => 1)" 2>&1 | grep "reserved on Android"'
info "port 8080 free (another program may hold it)" perl -MIO::Socket::INET -e 'IO::Socket::INET->new(LocalPort => 8080, Listen => 1, ReuseAddr => 1) or die "$!: curl -sI http://127.0.0.1:8080 shows what holds it\n"'
try "/proc/net/dev (ifconfig, netstat -i, psutil)" sh -c 'grep -q "lo:" /proc/net/dev'
info "ping (ICMP)" sh -c 'command -v ping >/dev/null || exit 0; ping -c1 -W3 1.1.1.1'

rm -rf "$D" /tmp/.diag.out
echo
echo "RESULT $pass passed, $fail failed"
