# ADR-0016: Interfaces that bypass path translation

Date: 2026-11-28. Status: accepted.

## Context

The runtime translates paths where they cross the system-call boundary (ADR-0004). Any
interface that names a file without going through a trapped system call bypasses it. The
package campaign found one: Node 18's `fs.promises` (libuv on io_uring) wrote
`/tmp/x2.txt` to the **host's** `/tmp`. Meanwhile npm's `package.json` and logs never
appeared in Ubuntu's `/tmp`, so `npm install` failed.

## Decision

`io_uring_setup` is trapped and answered with ENOSYS, as by a kernel without io_uring.
libuv, liburing and other users fall back to ordinary system calls, which are translated.
Android blocks io_uring for apps on most versions anyway, so nothing that runs on the platform
loses a feature. Checked in all three desktop modes by `spikes/regress/io_uring_refused.c`.

## Known bypasses, not yet closed

- **Paths through `/proc/self/root`, `/proc/self/cwd` and `/proc/self/fd/N` followed by more
  components.** `/proc` passes through, so the kernel resolves these on the host:
  `/proc/self/root/etc` is the host's `/etc`. They're rare in programs; closing them means
  translating `/proc/<pid>/{root,cwd,fd/N}/...` prefixes in the resolver.
- **Unix datagram sockets addressed by path in `sendto`/`sendmsg`.** Only `bind`/`connect`
  are translated. Covering this means trapping `sendto` with a destination address and every
  `sendmsg`, both hot calls, so it needs an argument-check design first.

Neither is a security boundary: the Android app sandbox is (ADR-0004). They matter for
correctness: a program's files belong in its Ubuntu.
