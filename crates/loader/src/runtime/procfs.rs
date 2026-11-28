//! A small `/proc` shim. Android's SELinux policy refuses apps some `/proc` files that Linux
//! tools read: on a Huawei GOA-LX9 (Android 12), `uptime` failed with "Cannot get system
//! uptime: Permission denied". `top`, `htop`, `w` and `ps` read the same family.
//!
//! When opening one of these files is refused, the runtime builds its content from calls
//! Android does allow (the boot clock, `sysinfo`, `uname`, the CPU affinity mask), writes it to
//! a scratch file in the rootfs, unlinks the name and returns the open descriptor: the guest
//! reads a normal file. `LAMPARA_SHIM_PROC=1` forces the shim so it is tested everywhere.
//!
//! Values Android hides entirely (per-CPU times, context switches) read as zero.

use core::sync::atomic::{AtomicBool, Ordering};

use syscall_abi::consts::*;
use syscall_abi::{self as sys, nr, syscall6, Errno};

static FORCE: AtomicBool = AtomicBool::new(false);

pub fn force(on: bool) {
    FORCE.store(on, Ordering::Relaxed);
}

pub fn forced() -> bool {
    FORCE.load(Ordering::Relaxed)
}

/// The files the shim can stand in for.
#[derive(Clone, Copy, Debug)]
pub enum Shim {
    Uptime,
    Loadavg,
    Stat,
    Version,
}

pub fn shim_for(path: &[u8]) -> Option<Shim> {
    Some(match path {
        b"/proc/uptime" => Shim::Uptime,
        b"/proc/loadavg" => Shim::Loadavg,
        b"/proc/stat" => Shim::Stat,
        b"/proc/version" => Shim::Version,
        _ => return None,
    })
}

/// Fixed-size text builder (no allocation; safe in the signal handler).
struct Text {
    buf: [u8; 2048],
    len: usize,
}

impl Text {
    fn new() -> Text {
        Text {
            buf: [0; 2048],
            len: 0,
        }
    }
    fn s(&mut self, b: &[u8]) -> &mut Text {
        let n = b.len().min(self.buf.len() - self.len);
        self.buf[self.len..self.len + n].copy_from_slice(&b[..n]);
        self.len += n;
        self
    }
    fn u(&mut self, mut v: u64) -> &mut Text {
        let mut d = [0u8; 20];
        let mut i = d.len();
        loop {
            i -= 1;
            d[i] = b'0' + (v % 10) as u8;
            v /= 10;
            if v == 0 {
                break;
            }
        }
        let digits = d;
        self.s(&digits[i..])
    }
    /// `whole.hundredths`
    fn fixed2(&mut self, whole: u64, hundredths: u64) -> &mut Text {
        self.u(whole).s(b".");
        if hundredths < 10 {
            self.s(b"0");
        }
        self.u(hundredths)
    }
    fn bytes(&self) -> &[u8] {
        &self.buf[..self.len]
    }
}

fn sys6(n: usize, a: [usize; 6]) -> isize {
    // SAFETY: plain syscalls Android allows to apps, with pointers to our own buffers.
    unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

/// (seconds, nanoseconds) of a clock.
fn clock(id: usize) -> (u64, u64) {
    let mut ts = [0i64; 2];
    sys6(
        nr::CLOCK_GETTIME,
        [id, ts.as_mut_ptr() as usize, 0, 0, 0, 0],
    );
    (ts[0] as u64, ts[1] as u64)
}

const CLOCK_REALTIME: usize = 0;
const CLOCK_BOOTTIME: usize = 7;

fn content(shim: Shim, out: &mut Text) {
    match shim {
        Shim::Uptime => {
            let (s, ns) = clock(CLOCK_BOOTTIME);
            out.fixed2(s, ns / 10_000_000).s(b" 0.00\n");
        }
        Shim::Loadavg => {
            // struct sysinfo: uptime, loads[3] (scaled by 65536), ..., procs (u16 at 80).
            let mut si = [0u8; 128];
            sys6(nr::SYSINFO, [si.as_mut_ptr() as usize, 0, 0, 0, 0, 0]);
            let word = |i: usize| u64::from_le_bytes(si[i..i + 8].try_into().unwrap_or([0; 8]));
            for k in 0..3 {
                let load = word(8 + 8 * k);
                out.fixed2(load >> 16, ((load & 0xffff) * 100) >> 16)
                    .s(b" ");
            }
            let procs = u16::from_le_bytes([si[80], si[81]]) as u64;
            out.s(b"1/").u(procs.max(1)).s(b" 0\n");
        }
        Shim::Stat => {
            let mut mask = [0u8; 128];
            let n = sys6(
                nr::SCHED_GETAFFINITY,
                [0, mask.len(), mask.as_mut_ptr() as usize, 0, 0, 0],
            );
            let cpus = if n > 0 {
                mask[..n as usize]
                    .iter()
                    .map(|b| b.count_ones() as u64)
                    .sum::<u64>()
                    .max(1)
            } else {
                1
            };
            out.s(b"cpu  0 0 0 0 0 0 0 0 0 0\n");
            for c in 0..cpus {
                out.s(b"cpu").u(c).s(b" 0 0 0 0 0 0 0 0 0 0\n");
            }
            let (now, _) = clock(CLOCK_REALTIME);
            let (up, _) = clock(CLOCK_BOOTTIME);
            out.s(b"intr 0\nctxt 0\nbtime ").u(now.saturating_sub(up));
            out.s(b"\nprocesses 0\nprocs_running 1\nprocs_blocked 0\nsoftirq 0\n");
        }
        Shim::Version => {
            // struct utsname: six 65-byte fields: sysname, nodename, release, version, ...
            let mut u = [0u8; 390];
            sys6(nr::UNAME, [u.as_mut_ptr() as usize, 0, 0, 0, 0, 0]);
            let field = |i: usize| {
                let f = &u[65 * i..65 * (i + 1)];
                &f[..f.iter().position(|&b| b == 0).unwrap_or(f.len())]
            };
            let (sysname, release, version) = (field(0), field(2), field(3));
            out.s(sysname)
                .s(b" version ")
                .s(release)
                .s(b" (lampara) ")
                .s(version)
                .s(b"\n");
        }
    }
}

/// Builds the stand-in file and returns an open descriptor positioned at its start.
/// `flags` are the guest's open flags (only `O_CLOEXEC` is kept).
pub fn open(root_fd: i32, shim: Shim, flags: u32) -> Result<i32, Errno> {
    let mut text = Text::new();
    content(shim, &mut text);

    // A scratch name in the rootfs, unique per process and call.
    let _ = sys6(
        nr::MKDIRAT,
        [
            root_fd as usize,
            c".lampara".as_ptr() as usize,
            0o755,
            0,
            0,
            0,
        ],
    );
    let _ = sys6(
        nr::MKDIRAT,
        [
            root_fd as usize,
            c".lampara/run".as_ptr() as usize,
            0o700,
            0,
            0,
            0,
        ],
    );
    let mut name = Text::new();
    let pid = sys6(nr::GETPID, [0; 6]) as u64;
    let (_, ns) = clock(CLOCK_BOOTTIME);
    name.s(b".lampara/run/proc-").u(pid).s(b"-").u(ns).s(b"\0");

    let cloexec = flags & O_CLOEXEC;
    let fd = sys::check(sys6(
        nr::OPENAT,
        [
            root_fd as usize,
            name.bytes().as_ptr() as usize,
            (O_RDWR | O_CREAT | O_EXCL | cloexec) as usize,
            0o400,
            0,
            0,
        ],
    ))? as i32;
    let _ = sys6(
        nr::UNLINKAT,
        [root_fd as usize, name.bytes().as_ptr() as usize, 0, 0, 0, 0],
    );
    let written = sys::write_all(fd, text.bytes());
    let rewound = sys::check(sys6(nr::LSEEK, [fd as usize, 0, 0, 0, 0, 0]));
    if let Err(e) = written.and(rewound.map(|_| ())) {
        let _ = sys::close(fd);
        return Err(e);
    }
    Ok(fd)
}
