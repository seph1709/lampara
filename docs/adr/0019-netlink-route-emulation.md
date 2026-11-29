# ADR-0019: Netlink route sockets answered where Android 11+ refuses them

Status: accepted

## Context

Programs list network interfaces over netlink route sockets: glibc's `getifaddrs` and
`if_nameindex` (Node's `os.networkInterfaces()`, Python's psutil, Next.js and Vite printing
their network address), iproute2 and busybox `ip`, `hostname -I`. Android 11+ (SELinux,
`untrusted_app`) refuses apps two steps of that conversation: `bind()` on a route socket
(the phone showed "ip: bind: permission denied") and the `RTM_GETLINK` request that lists
interfaces. `RTM_GETADDR` (addresses) and the interface ioctls (`SIOCGIFNAME`,
`SIOCGIFFLAGS`, `SIOCGIFMTU`) stay allowed.

## Decision

- `socket(AF_NETLINK, *, NETLINK_ROUTE)` (already trapped by argument) is moved to a reserved
  descriptor range, 800–815. The filter traps `sendto`, `sendmsg`, `recvfrom`, `recvmsg`,
  `write` and `read` only on that range (a new range condition), so no other I/O traps.
- A refused `bind` returns 0. The socket is bound by the kernel itself through a no-op
  message (a socket binds on first send), so `getsockname` and the replies' `nlmsg_pid`
  agree, as glibc checks.
- A refused `RTM_GETLINK` is answered by the runtime: `RTM_NEWLINK` per interface, built from
  the address dump (index, IPv4 label), `SIOCGIFNAME` probes of indexes 1–128 (interfaces
  without addresses), and the flag and MTU ioctls; then `NLMSG_DONE`. The next receive on that
  descriptor returns it. A request for one index is answered with that interface only.
  Hardware addresses are zero (Android hides them from apps).
- Where the kernel allows a step, it is used unchanged.

`LAMPARA_NETLINK_LIKE_ANDROID=1` makes the runtime treat both steps as refused, so the desktop
suite compares the answer with a native run (`spikes/regress/ifaddrs.c`, all three modes).

## Consequences

- Interface listing works for every program, not one tool. The cost is a trap per send and
  receive on route sockets only, which are short conversations.
- Link statistics (`IFLA_STATS`) and operstate are not synthesized; tools show zero counters.
- Sixteen route sockets at once per process are emulated; more fall back to plain sockets.
