//! Netlink route sockets as Android 11+ allows them to apps.
//!
//! Programs list network interfaces over netlink: glibc's `getifaddrs` (Node's
//! `os.networkInterfaces()`, Python's psutil), `ip addr`, `hostname -I`. Android 11+ refuses
//! apps two steps: `bind()` on a route socket ("ip: bind: permission denied") and the
//! `RTM_GETLINK` request that lists interfaces. The address list (`RTM_GETADDR`) is still
//! allowed. So:
//!
//! - A route socket is moved to a reserved descriptor range (`filter::NETLINK_FD_*`), where its
//!   sends and receives trap; other sockets stay untouched.
//! - A refused `bind` is answered 0. The socket gets its kernel address from a no-op message
//!   (the kernel binds a socket on its first send), so `getsockname` and the replies'
//!   `nlmsg_pid` agree, as glibc checks.
//! - A refused `RTM_GETLINK` dump is answered by the runtime: `RTM_NEWLINK` messages built from
//!   the address list (interface numbers and IPv4 labels), the interface ioctls Android allows
//!   (name, flags, MTU), and `NLMSG_DONE`. The next receive on that socket returns them.
//!
//! `LAMPARA_NETLINK_LIKE_ANDROID=1` makes the runtime treat bind and RTM_GETLINK as refused,
//! so a desktop can test this path.

use core::sync::atomic::{AtomicBool, AtomicUsize, Ordering::*};

use syscall_abi::{self as sys, nr, syscall6};

use super::filter::{NETLINK_FD_HI, NETLINK_FD_LO};

const SLOTS: usize = (NETLINK_FD_HI - NETLINK_FD_LO) as usize;
const BUF: usize = 16 * 1024;

const NLMSG_DONE: u16 = 3;
const NLMSG_NOOP: u16 = 1;
const RTM_NEWLINK: u16 = 16;
const RTM_GETLINK: u16 = 18;
const RTM_NEWADDR: u16 = 20;
const RTM_GETADDR: u16 = 22;
const NLM_F_REQUEST: u16 = 1;
const NLM_F_MULTI: u16 = 2;
const NLM_F_DUMP: u16 = 0x300;
const IFLA_ADDRESS: u16 = 1;
const IFLA_IFNAME: u16 = 3;
const IFLA_MTU: u16 = 4;
const IFA_LABEL: u16 = 3;
const AF_NETLINK: usize = 16;
const AF_INET: usize = 2;
const NETLINK_ROUTE: usize = 0;
const SOCK_DGRAM: usize = 2;
const SOCK_RAW: usize = 3;
const SOCK_CLOEXEC: usize = 0o2_000_000;
const EACCES: isize = -13;

/// Testing: behave as on Android 11+ (bind and RTM_GETLINK refused).
static LIKE_ANDROID: AtomicBool = AtomicBool::new(false);

pub fn set_like_android(on: bool) {
    LIKE_ANDROID.store(on, Relaxed);
}

/// A synthesized reply waiting for the guest's next receive, per emulated descriptor.
struct Pending {
    len: AtomicUsize,
    buf: core::cell::UnsafeCell<[u8; BUF]>,
}
// SAFETY: a slot belongs to one descriptor; its sends and receives come from the guest code
// using it (netlink conversations are not shared between threads in practice).
unsafe impl Sync for Pending {}

static PENDING: [Pending; SLOTS] = [const { Pending { len: AtomicUsize::new(0), buf: core::cell::UnsafeCell::new([0; BUF]) } }; SLOTS];

fn slot(fd: usize) -> Option<&'static Pending> {
    let lo = NETLINK_FD_LO as usize;
    (lo..NETLINK_FD_HI as usize).contains(&fd).then(|| &PENDING[fd - lo])
}

fn sys6(n: usize, a: [usize; 6]) -> isize {
    // SAFETY: plain syscalls with our own buffers or the guest's arguments.
    unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

/// `socket(AF_NETLINK, type, NETLINK_ROUTE)`: the socket, moved into the emulated range.
pub fn socket(a: [usize; 6]) -> isize {
    let fd = sys6(nr::SOCKET, a);
    if fd < 0 || a[2] as u32 as usize != NETLINK_ROUTE {
        return fd;
    }
    const F_DUPFD: usize = 0;
    const F_DUPFD_CLOEXEC: usize = 1030;
    let cmd = if a[1] & SOCK_CLOEXEC != 0 { F_DUPFD_CLOEXEC } else { F_DUPFD };
    let moved = sys6(nr::FCNTL, [fd as usize, cmd, NETLINK_FD_LO as usize, 0, 0, 0]);
    if moved < 0 || moved as u32 >= NETLINK_FD_HI {
        if moved >= 0 {
            let _ = sys::close(moved as i32);
        }
        return fd; // range full: a plain socket (no emulation)
    }
    let _ = sys::close(fd as i32);
    if let Some(p) = slot(moved as usize) {
        p.len.store(0, Release);
    }
    moved
}

/// `bind` on an emulated route socket: refused by Android, answered 0 with the kernel's own
/// address assigned (a no-op message makes the kernel bind it).
pub fn bind(a: [usize; 6]) -> Option<isize> {
    slot(a[0])?;
    let r = if LIKE_ANDROID.load(Relaxed) { EACCES } else { sys6(nr::BIND, a) };
    if r != EACCES {
        return Some(r);
    }
    let mut msg = [0u8; 16];
    msg[0..4].copy_from_slice(&16u32.to_ne_bytes());
    msg[4..6].copy_from_slice(&NLMSG_NOOP.to_ne_bytes());
    msg[6..8].copy_from_slice(&NLM_F_REQUEST.to_ne_bytes());
    let mut kernel = [0u8; 12];
    kernel[0..2].copy_from_slice(&(AF_NETLINK as u16).to_ne_bytes());
    let _ = sys6(nr::SENDTO, [a[0], msg.as_ptr() as usize, 16, 0, kernel.as_ptr() as usize, 12]);
    Some(0)
}

/// The first netlink header of an outgoing message, from `sendto`'s buffer or `sendmsg`'s
/// first iovec: (length, type, flags, seq).
fn request(buf: usize, len: usize) -> Option<(u32, u16, u16, u32)> {
    if buf == 0 || len < 16 {
        return None;
    }
    // SAFETY: the guest passed a buffer of `len` bytes to send.
    let h = unsafe { core::slice::from_raw_parts(buf as *const u8, 16) };
    Some((
        u32::from_ne_bytes([h[0], h[1], h[2], h[3]]),
        u16::from_ne_bytes([h[4], h[5]]),
        u16::from_ne_bytes([h[6], h[7]]),
        u32::from_ne_bytes([h[8], h[9], h[10], h[11]]),
    ))
}

/// `sendto` / `sendmsg` / `write` on an emulated socket. RTM_GETLINK dumps refused by Android are
/// answered here; everything else goes to the kernel.
pub fn send(number: usize, a: [usize; 6]) -> Option<isize> {
    let p = slot(a[0])?;
    let (buf, len) = if number == nr::SENDTO || number == nr::WRITE {
        (a[1], a[2])
    } else {
        // struct msghdr: name, namelen, iov, iovlen, ...; first iovec: base, len
        // SAFETY: the guest passed a msghdr with at least one iovec.
        unsafe {
            let m = a[1] as *const usize;
            if m.is_null() || *m.add(3) == 0 {
                return None;
            }
            let iov = *m.add(2) as *const usize;
            (*iov, *iov.add(1))
        }
    };
    let (_, ty, flags, seq) = request(buf, len)?;
    if ty != RTM_GETLINK || flags & NLM_F_REQUEST == 0 {
        return None;
    }
    // One interface asked for by index (ifinfomsg.ifi_index), or 0 for all.
    let want = if len >= 24 {
        // SAFETY: the guest's buffer holds the ifinfomsg after the header.
        unsafe { (buf as *const u8).add(20).cast::<u32>().read_unaligned() }
    } else {
        0
    };
    let _ = flags;
    let r = if LIKE_ANDROID.load(Relaxed) { EACCES } else { sys6(number, a) };
    if r != EACCES {
        return Some(r);
    }
    let pid = portid(a[0]);
    // SAFETY: this descriptor's slot; filled before the guest's receive reads it.
    let out = unsafe { &mut *p.buf.get() };
    let n = synthesize_links(seq, pid, want, out);
    p.len.store(n, Release);
    Some(len as isize)
}

/// `recvfrom` / `recvmsg` / `read` on an emulated socket: a pending synthesized reply first.
pub fn recv(number: usize, a: [usize; 6]) -> Option<isize> {
    const MSG_PEEK: usize = 2;
    const MSG_TRUNC: usize = 0x20;
    let p = slot(a[0])?;
    let n = p.len.load(Acquire);
    if n == 0 {
        return None;
    }
    // SAFETY: this descriptor's slot, filled by `send`.
    let data = unsafe { &(&*p.buf.get())[..n] };
    let flags = match number {
        nr::RECVFROM => a[3],
        nr::RECVMSG => a[2],
        _ => 0, // read
    };
    let (dst, cap, name, namelen) = if number == nr::READ {
        (a[1], a[2], 0, 0)
    } else if number == nr::RECVFROM {
        (a[1], a[2], a[4], a[5])
    } else {
        // SAFETY: the guest passed a msghdr with at least one iovec.
        unsafe {
            let m = a[1] as *mut usize;
            if *m.add(3) == 0 {
                return Some(0);
            }
            let iov = *m.add(2) as *const usize;
            (*iov, *iov.add(1), *m, m.add(1) as usize)
        }
    };
    let copy = n.min(cap);
    // SAFETY: the guest's receive buffer of `cap` bytes.
    unsafe { core::ptr::copy_nonoverlapping(data.as_ptr(), dst as *mut u8, copy) };
    // The sender: the kernel (sockaddr_nl, pid 0).
    if name != 0 {
        let mut nl = [0u8; 12];
        nl[0..2].copy_from_slice(&(AF_NETLINK as u16).to_ne_bytes());
        // SAFETY: the guest's address buffer; its length lives at namelen.
        unsafe {
            if number == nr::RECVFROM {
                let lenp = namelen as *mut u32;
                let room = if lenp.is_null() { 0 } else { (*lenp as usize).min(12) };
                core::ptr::copy_nonoverlapping(nl.as_ptr(), name as *mut u8, room);
                if !lenp.is_null() {
                    *lenp = 12;
                }
            } else {
                let room = (*(namelen as *const u32) as usize).min(12);
                core::ptr::copy_nonoverlapping(nl.as_ptr(), name as *mut u8, room);
                *(namelen as *mut u32) = 12;
            }
        }
    }
    if number == nr::RECVMSG {
        // msg_flags (after control, controllen): truncation reported as the kernel would.
        // SAFETY: as above.
        unsafe {
            let m = a[1] as *mut usize;
            *m.add(5) = 0; // no control data
            *(m.add(6) as *mut i32) = if copy < n { MSG_TRUNC as i32 } else { 0 };
        }
    }
    if flags & MSG_PEEK == 0 {
        p.len.store(0, Release);
    }
    Some(if flags & MSG_TRUNC != 0 { n as isize } else { copy as isize })
}

/// The socket's netlink port id (its kernel address), for replies' nlmsg_pid.
fn portid(fd: usize) -> u32 {
    let mut nl = [0u8; 12];
    let mut len = 12u32;
    if sys6(nr::GETSOCKNAME, [fd, nl.as_mut_ptr() as usize, &mut len as *mut u32 as usize, 0, 0, 0]) != 0 {
        return 0;
    }
    u32::from_ne_bytes([nl[4], nl[5], nl[6], nl[7]])
}

/// One interface seen in the address list.
#[derive(Clone, Copy)]
struct Link {
    index: u32,
    name: [u8; 16],
}

/// RTM_NEWLINK messages for every interface with an address, then NLMSG_DONE; returns the
/// length written to `out`.
/// Every interface (index order), with names; returns the count. Uses only what Android 11+
/// allows apps: the address dump and SIOCGIFNAME probes (interfaces without an address).
fn gather(ctl: isize, links: &mut [Link; 64]) -> usize {
    let mut count = interfaces(links);
    if ctl >= 0 {
        for index in 1..=128u32 {
            if count == links.len() {
                break;
            }
            if links[..count].iter().any(|l| l.index == index) {
                continue;
            }
            let mut name = [0u8; 16];
            if_name(ctl as usize, index, &mut name);
            if name[0] != 0 {
                links[count] = Link { index, name };
                count += 1;
            }
        }
        for l in links[..count].iter_mut() {
            if l.name[0] == 0 {
                if_name(ctl as usize, l.index, &mut l.name);
            }
        }
    }
    links[..count].sort_unstable_by_key(|l| l.index);
    count
}

/// Interface names in index order, for /proc/net/dev (procfs.rs); returns the count.
pub fn names(out: &mut [[u8; 16]; 64]) -> usize {
    let mut links = [Link { index: 0, name: [0; 16] }; 64];
    let ctl = sys6(nr::SOCKET, [AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0, 0, 0, 0]);
    let count = gather(ctl, &mut links);
    if ctl >= 0 {
        let _ = sys::close(ctl as i32);
    }
    for (o, l) in out.iter_mut().zip(&links[..count]) {
        *o = l.name;
    }
    count
}

fn synthesize_links(seq: u32, pid: u32, want: u32, out: &mut [u8; BUF]) -> usize {
    let mut links = [Link { index: 0, name: [0; 16] }; 64];
    let ctl = sys6(nr::SOCKET, [AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0, 0, 0, 0]);
    let count = gather(ctl, &mut links);
    let mut n = 0;
    for l in links[..count].iter().filter(|l| want == 0 || l.index == want) {
        let mut name = l.name;
        if name[0] == 0 && ctl >= 0 {
            if_name(ctl as usize, l.index, &mut name);
        }
        let name_len = name.iter().position(|&b| b == 0).unwrap_or(15);
        let (flags, mtu) = if ctl >= 0 { if_flags_mtu(ctl as usize, &name) } else { (0, 0) };
        let is_lo = &name[..name_len] == b"lo";
        let flags = if flags == 0 { 0x1 | 0x40 | if is_lo { 0x8 } else { 0 } } else { flags }; // UP|RUNNING|LOOPBACK
        // IFF_LOWER_UP (carrier), beyond the ioctl's 16 bits: the kernel sets it with RUNNING.
        let flags = if flags & 0x40 != 0 { flags | 0x1_0000 } else { flags };
        // nlmsghdr(16) + ifinfomsg(16) + IFLA_IFNAME + IFLA_MTU + IFLA_ADDRESS
        let attr = |len: usize| (4 + len + 3) & !3;
        let total = 32 + attr(name_len + 1) + attr(4) + attr(6);
        if n + total + 20 > BUF {
            break;
        }
        let m = &mut out[n..n + total];
        m.fill(0);
        m[0..4].copy_from_slice(&(total as u32).to_ne_bytes());
        m[4..6].copy_from_slice(&RTM_NEWLINK.to_ne_bytes());
        m[6..8].copy_from_slice(&NLM_F_MULTI.to_ne_bytes());
        m[8..12].copy_from_slice(&seq.to_ne_bytes());
        m[12..16].copy_from_slice(&pid.to_ne_bytes());
        // ifinfomsg: family, pad, type, index, flags, change
        let arphrd: u16 = if is_lo { 772 } else { 1 };
        m[18..20].copy_from_slice(&arphrd.to_ne_bytes());
        m[20..24].copy_from_slice(&l.index.to_ne_bytes());
        m[24..28].copy_from_slice(&flags.to_ne_bytes());
        let mut o = 32;
        let mut put = |m: &mut [u8], ty: u16, data: &[u8]| {
            let len = 4 + data.len();
            m[o..o + 2].copy_from_slice(&(len as u16).to_ne_bytes());
            m[o + 2..o + 4].copy_from_slice(&ty.to_ne_bytes());
            m[o + 4..o + 4 + data.len()].copy_from_slice(data);
            o += (len + 3) & !3;
        };
        let mut nm = [0u8; 17];
        nm[..name_len].copy_from_slice(&name[..name_len]);
        put(m, IFLA_IFNAME, &nm[..name_len + 1]);
        put(m, IFLA_MTU, &mtu.to_ne_bytes());
        put(m, IFLA_ADDRESS, &[0u8; 6]); // Android hides hardware addresses from apps
        n += total;
    }
    if ctl >= 0 {
        let _ = sys::close(ctl as i32);
    }
    // NLMSG_DONE with a zero int payload.
    let done = &mut out[n..n + 20];
    done.fill(0);
    done[0..4].copy_from_slice(&20u32.to_ne_bytes());
    done[4..6].copy_from_slice(&NLMSG_DONE.to_ne_bytes());
    done[6..8].copy_from_slice(&NLM_F_MULTI.to_ne_bytes());
    done[8..12].copy_from_slice(&seq.to_ne_bytes());
    done[12..16].copy_from_slice(&pid.to_ne_bytes());
    n + 20
}

/// Interfaces (index, and IPv4 label as name when present) from an RTM_GETADDR dump, which
/// Android still allows.
fn interfaces(out: &mut [Link; 64]) -> usize {
    let fd = sys6(nr::SOCKET, [AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE, 0, 0, 0]);
    if fd < 0 {
        return 0;
    }
    let fd = fd as usize;
    let mut req = [0u8; 24];
    req[0..4].copy_from_slice(&24u32.to_ne_bytes());
    req[4..6].copy_from_slice(&RTM_GETADDR.to_ne_bytes());
    req[6..8].copy_from_slice(&(NLM_F_REQUEST | NLM_F_DUMP).to_ne_bytes());
    req[8..12].copy_from_slice(&1u32.to_ne_bytes());
    let mut kernel = [0u8; 12];
    kernel[0..2].copy_from_slice(&(AF_NETLINK as u16).to_ne_bytes());
    let mut count = 0;
    if sys6(nr::SENDTO, [fd, req.as_ptr() as usize, 24, 0, kernel.as_ptr() as usize, 12]) >= 0 {
        let mut buf = [0u8; 8192];
        'recv: loop {
            let r = sys6(nr::RECVFROM, [fd, buf.as_mut_ptr() as usize, buf.len(), 0, 0, 0]);
            if r <= 0 {
                break;
            }
            let mut off = 0;
            let r = r as usize;
            while off + 16 <= r {
                let len = u32::from_ne_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]]) as usize;
                let ty = u16::from_ne_bytes([buf[off + 4], buf[off + 5]]);
                if len < 16 || off + len > r {
                    break 'recv;
                }
                if ty == NLMSG_DONE || ty == 2 /* NLMSG_ERROR */ {
                    break 'recv;
                }
                if ty == RTM_NEWADDR && len >= 24 {
                    let index = u32::from_ne_bytes([buf[off + 20], buf[off + 21], buf[off + 22], buf[off + 23]]);
                    let mut label = [0u8; 16];
                    let mut a = off + 24;
                    while a + 4 <= off + len {
                        let alen = u16::from_ne_bytes([buf[a], buf[a + 1]]) as usize;
                        let aty = u16::from_ne_bytes([buf[a + 2], buf[a + 3]]);
                        if alen < 4 || a + alen > off + len {
                            break;
                        }
                        if aty == IFA_LABEL {
                            let s = &buf[a + 4..a + alen];
                            let s = &s[..s.iter().position(|&b| b == 0).unwrap_or(s.len()).min(15)];
                            label[..s.len()].copy_from_slice(s);
                        }
                        a += (alen + 3) & !3;
                    }
                    match out[..count].iter().position(|l| l.index == index) {
                        Some(i) => {
                            if out[i].name[0] == 0 {
                                out[i].name = label;
                            }
                        }
                        None if count < out.len() => {
                            out[count] = Link { index, name: label };
                            count += 1;
                        }
                        None => {}
                    }
                }
                off += (len + 3) & !3;
            }
        }
    }
    let _ = sys::close(fd as i32);
    count
}

/// SIOCGIFNAME: the interface's name from its index.
fn if_name(ctl: usize, index: u32, name: &mut [u8; 16]) {
    const SIOCGIFNAME: usize = 0x8910;
    let mut ifr = [0u8; 40];
    ifr[16..20].copy_from_slice(&index.to_ne_bytes());
    if sys6(nr::IOCTL, [ctl, SIOCGIFNAME, ifr.as_mut_ptr() as usize, 0, 0, 0]) == 0 {
        name.copy_from_slice(&ifr[..16]);
        name[15] = 0;
    }
}

/// SIOCGIFFLAGS and SIOCGIFMTU by name; (0, 0) where Android refuses them.
fn if_flags_mtu(ctl: usize, name: &[u8; 16]) -> (u32, u32) {
    const SIOCGIFFLAGS: usize = 0x8913;
    const SIOCGIFMTU: usize = 0x8921;
    let mut ifr = [0u8; 40];
    ifr[..16].copy_from_slice(name);
    let flags = if sys6(nr::IOCTL, [ctl, SIOCGIFFLAGS, ifr.as_mut_ptr() as usize, 0, 0, 0]) == 0 {
        u16::from_ne_bytes([ifr[16], ifr[17]]) as u32
    } else {
        0
    };
    let mut ifr2 = [0u8; 40];
    ifr2[..16].copy_from_slice(name);
    let mtu = if sys6(nr::IOCTL, [ctl, SIOCGIFMTU, ifr2.as_mut_ptr() as usize, 0, 0, 0]) == 0 {
        u32::from_ne_bytes([ifr2[16], ifr2[17], ifr2[18], ifr2[19]])
    } else {
        1500
    };
    (flags, mtu)
}
