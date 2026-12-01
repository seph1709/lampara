//! x86_64's older system calls, where Android's app filter refuses them.
//!
//! x86_64 kept calls that newer ones replaced (`dup2` by `dup3`, `pipe` by `pipe2`, `poll` by
//! `ppoll`, ...); arm64 never had them. Bionic uses only the newer ones, and Android's app filter
//! allows what bionic uses, so some of the older ones raise SIGSYS on x86_64 Android (emulators,
//! Chromebooks): busybox `tar -z` could not connect gzip to tar ("can't duplicate file
//! descriptor: Function not implemented") and no distribution could be unpacked. glibc and musl
//! still issue them on x86_64. Each is answered here with its replacement, with the older call's
//! exact meaning; anything else Android refuses stays ENOSYS.
//!
//! Path calls (`open`, `stat`, `access`, ...) never get here: the runtime's own filter traps them
//! first and serves them through the `*at` calls.
//!
//! On both architectures: `accept`. Bionic implements it with `accept4`, so Android's allowlist
//! (bionic's SYSCALLS.TXT and SECCOMP_ALLOWLIST_*.TXT) has no `accept` anywhere, while glibc
//! calls it. Xwayland's listening socket stayed readable and every refused accept was retried:
//! "_XSERVTransSocketUNIXAccept: accept() failed" a million times in six seconds, a black
//! desktop on the phone. Answered as `accept4(fd, addr, len, 0)`, the same call.

#[cfg(target_arch = "x86_64")]
use syscall_abi::{syscall6, Errno};

#[cfg(target_arch = "x86_64")]
fn sys(n: usize, a: [usize; 6]) -> isize {
    // SAFETY: the replacement call, with the guest's own arguments or our own buffers.
    unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

#[cfg(target_arch = "x86_64")]
mod x86 {
    // x86_64 numbers (asm/unistd_64.h).
    pub const POLL: usize = 7;
    pub const PIPE: usize = 22;
    pub const SELECT: usize = 23;
    pub const DUP2: usize = 33;
    pub const PAUSE: usize = 34;
    pub const ALARM: usize = 37;
    pub const FORK: usize = 57;
    pub const VFORK: usize = 58;
    pub const GETPGRP: usize = 111;
    pub const TIME: usize = 201;
    pub const EPOLL_CREATE: usize = 213;
    pub const EPOLL_WAIT: usize = 232;
    pub const INOTIFY_INIT: usize = 253;
    pub const SIGNALFD: usize = 282;
    pub const EVENTFD: usize = 284;

    pub const ACCEPT: usize = 43;
    pub const ACCEPT4: usize = 288;
    pub const FCNTL: usize = 72;
    pub const PPOLL: usize = 271;
    pub const PIPE2: usize = 293;
    pub const PSELECT6: usize = 270;
    pub const DUP3: usize = 292;
    pub const SETITIMER: usize = 38;
    pub const CLONE: usize = 56;
    pub const GETPGID: usize = 121;
    pub const CLOCK_GETTIME: usize = 228;
    pub const EPOLL_CREATE1: usize = 291;
    pub const EPOLL_PWAIT: usize = 281;
    pub const INOTIFY_INIT1: usize = 294;
    pub const SIGNALFD4: usize = 289;
    pub const EVENTFD2: usize = 290;
}

/// The older call's answer through its replacement, or None (stays ENOSYS).
#[cfg(target_arch = "x86_64")]
pub fn answer(number: usize, a: [usize; 6]) -> Option<isize> {
    use x86::*;
    const SIGCHLD: usize = 17;
    let ms_to_ts = |ms: i64, ts: &mut [i64; 2]| {
        ts[0] = ms / 1000;
        ts[1] = (ms % 1000) * 1_000_000;
    };
    Some(match number {
        ACCEPT => sys(ACCEPT4, [a[0], a[1], a[2], 0, 0, 0]),
        DUP2 => {
            if a[0] as u32 == a[1] as u32 {
                // dup2(fd, fd) is fd if it is open (dup3 refuses equal descriptors).
                const F_GETFD: usize = 1;
                let r = sys(FCNTL, [a[0], F_GETFD, 0, 0, 0, 0]);
                if r < 0 { r } else { a[1] as u32 as isize }
            } else {
                sys(DUP3, [a[0], a[1], 0, 0, 0, 0])
            }
        }
        PIPE => sys(PIPE2, [a[0], 0, 0, 0, 0, 0]),
        POLL => {
            // poll's timeout is milliseconds, negative for none.
            let mut ts = [0i64; 2];
            let t = a[2] as i32 as i64;
            let tp = if t < 0 { 0 } else { ms_to_ts(t, &mut ts); ts.as_ptr() as usize };
            sys(PPOLL, [a[0], a[1], tp, 0, 8, 0])
        }
        SELECT => {
            // select's timeval in, timespec for pselect6; the time left goes back as select
            // reports it on Linux.
            let tv = a[4] as *mut i64;
            let mut ts = [0i64; 2];
            let tp = if tv.is_null() {
                0
            } else {
                // SAFETY: the guest's struct timeval.
                unsafe {
                    ts[0] = tv.read_unaligned();
                    ts[1] = tv.add(1).read_unaligned() * 1000;
                }
                ts.as_mut_ptr() as usize
            };
            let r = sys(PSELECT6, [a[0], a[1], a[2], a[3], tp, 0]);
            if !tv.is_null() {
                // SAFETY: as above.
                unsafe {
                    tv.write_unaligned(ts[0]);
                    tv.add(1).write_unaligned(ts[1] / 1000);
                }
            }
            r
        }
        EPOLL_WAIT => sys(EPOLL_PWAIT, [a[0], a[1], a[2], a[3], 0, 8]),
        EPOLL_CREATE => {
            if a[0] as i32 <= 0 { -(Errno::EINVAL.0 as isize) } else { sys(EPOLL_CREATE1, [0; 6]) }
        }
        INOTIFY_INIT => sys(INOTIFY_INIT1, [0; 6]),
        EVENTFD => sys(EVENTFD2, [a[0], 0, 0, 0, 0, 0]),
        SIGNALFD => sys(SIGNALFD4, [a[0], a[1], a[2], 0, 0, 0]),
        PAUSE => sys(PPOLL, [0, 0, 0, 0, 8, 0]), // sleeps until a signal: EINTR, as pause
        ALARM => {
            // struct itimerval { interval, value }, each a timeval.
            let new = [0i64, 0, a[0] as u32 as i64, 0];
            let mut old = [0i64; 4];
            const ITIMER_REAL: usize = 0;
            let r = sys(SETITIMER, [ITIMER_REAL, new.as_ptr() as usize, old.as_mut_ptr() as usize, 0, 0, 0]);
            if r < 0 { r } else { (old[2] + if old[3] >= 500_000 || (old[2] == 0 && old[3] > 0) { 1 } else { 0 }) as isize }
        }
        // fork and vfork as a plain fork (a vfork child may always run as a fork child).
        FORK | VFORK => sys(CLONE, [SIGCHLD, 0, 0, 0, 0, 0]),
        GETPGRP => sys(GETPGID, [0; 6]),
        TIME => {
            let mut ts = [0i64; 2];
            const CLOCK_REALTIME: usize = 0;
            let r = sys(CLOCK_GETTIME, [CLOCK_REALTIME, ts.as_mut_ptr() as usize, 0, 0, 0, 0]);
            if r < 0 {
                r
            } else {
                if a[0] != 0 {
                    // SAFETY: the guest's time_t.
                    unsafe { (a[0] as *mut i64).write_unaligned(ts[0]) };
                }
                ts[0] as isize
            }
        }
        _ => return None,
    })
}

/// arm64 has none of x86_64's older calls; `accept` is refused as on every architecture.
#[cfg(target_arch = "aarch64")]
pub fn answer(number: usize, a: [usize; 6]) -> Option<isize> {
    const ACCEPT: usize = 202;
    const ACCEPT4: usize = 242;
    if number != ACCEPT {
        return None;
    }
    // SAFETY: accept4 with the guest's own arguments and no flags: accept's exact meaning.
    Some(unsafe { syscall_abi::syscall6(ACCEPT4, a[0], a[1], a[2], 0, 0, 0) })
}
