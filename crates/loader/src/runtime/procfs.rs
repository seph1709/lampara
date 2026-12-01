//! A small `/proc` shim. Android's SELinux policy refuses apps some `/proc` files that Linux
//! tools read: on a Huawei GOA-LX9 (Android 12), `uptime` failed with "Cannot get system
//! uptime: Permission denied". `top`, `htop`, `w` and `ps` read the same family.
//!
//! When opening one of these files is refused, the runtime builds its content from calls
//! Android does allow (the boot clock, `sysinfo`, `uname`, the CPU affinity mask), writes it to
//! a scratch file in the rootfs, unlinks the name and returns the open descriptor: the guest
//! reads a normal file. `LAMPARA_SHIM_PROC=1` forces the shim so it is tested everywhere.
//!
//! Values Android hides entirely (per-CPU times, context switches) read as zero. The mount
//! tables are always replaced (`Shim::always`): Android's describe Android's filesystems.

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
    /// `/proc/mounts`: Ubuntu's view, with `/` the writable rootfs (always shimmed: Android's
    /// own table shows its read-only system partition as `/`).
    Mounts,
    /// `/proc/self/mountinfo`: the same view in mountinfo format.
    MountInfo,
    /// `/proc/<pid>/cmdline` (0: self): without the loader's own arguments, so `ps`, `pgrep -f`
    /// and `top` show `bash -i`, not `libgloader.so --root /data/... --tramp ... bash -i`.
    Cmdline(u32),
    /// `/proc/net/dev`: Android 10+ refuses apps /proc/net (ifconfig, netstat -i, psutil). The
    /// interfaces (netlink.rs, from what Android allows), with zero counters: Android hides them.
    NetDev,
}

impl Shim {
    /// Shimmed even when Android allows the file: the host's version would describe the wrong
    /// system.
    pub fn always(self) -> bool {
        matches!(self, Shim::Mounts | Shim::MountInfo | Shim::Cmdline(_))
    }
}

pub fn shim_for(path: &[u8]) -> Option<Shim> {
    Some(match path {
        b"/proc/uptime" => Shim::Uptime,
        b"/proc/loadavg" => Shim::Loadavg,
        b"/proc/stat" => Shim::Stat,
        b"/proc/version" => Shim::Version,
        b"/proc/net/dev" | b"/proc/self/net/dev" | b"/proc/thread-self/net/dev" => Shim::NetDev,
        b"/proc/mounts" | b"/proc/self/mounts" | b"/proc/thread-self/mounts" => Shim::Mounts,
        b"/proc/self/mountinfo" | b"/proc/thread-self/mountinfo" => Shim::MountInfo,
        b"/proc/self/cmdline" | b"/proc/thread-self/cmdline" => Shim::Cmdline(0),
        _ => return cmdline_of(path).map(Shim::Cmdline),
    })
}

/// `/proc/<digits>/cmdline` -> the pid.
fn cmdline_of(path: &[u8]) -> Option<u32> {
    let rest = path.strip_prefix(b"/proc/")?.strip_suffix(b"/cmdline")?;
    if rest.is_empty() || rest.len() > 9 || !rest.iter().all(u8::is_ascii_digit) {
        return None;
    }
    Some(rest.iter().fold(0u32, |v, &d| v * 10 + (d - b'0') as u32))
}

/// A process's real command line minus the loader's: argv[0] (the loader) and its options
/// (`--root X`, `--tramp X`, `--ids X`, `--feat X`), when argv[0] is the loader. Others are unchanged.
fn cmdline(pid: u32, out: &mut Text) {
    cmdline_as(pid, out, true)
}

/// The command line; with `as_given`, the program's argv[0] as it was given (`--argv0`), else
/// the program's path (for /proc/<pid>/exe).
fn cmdline_as(pid: u32, out: &mut Text, as_given: bool) {
    let mut path = Text::new();
    path.s(b"/proc/");
    if pid == 0 {
        path.s(b"self");
    } else {
        path.u(pid as u64);
    }
    path.s(b"/cmdline\0");
    let fd = sys6(nr::OPENAT, [AT_FDCWD as usize, path.bytes().as_ptr() as usize, (O_RDONLY | O_CLOEXEC) as usize, 0, 0, 0]);
    if fd < 0 {
        return;
    }
    let mut raw = [0u8; 4096];
    let mut n = 0;
    while n < raw.len() {
        let r = sys6(nr::READ, [fd as usize, raw[n..].as_mut_ptr() as usize, raw.len() - n, 0, 0, 0]);
        if r <= 0 {
            break;
        }
        n += r as usize;
    }
    let _ = sys::close(fd as i32);
    let raw = &raw[..n];
    let mut args = raw.split(|&b| b == 0);
    let first = args.next().unwrap_or(&[]);
    let base = first.rsplit(|&b| b == b'/').next().unwrap_or(first);
    if base != b"libgloader.so" && base != b"gloader" {
        out.s(raw);
        return;
    }
    let mut rest = args.peekable();
    let mut argv0: Option<&[u8]> = None;
    while let Some(a) = rest.peek() {
        if *a == b"--argv0" {
            rest.next();
            argv0 = rest.next();
        } else if matches!(*a, b"--root" | b"--tramp" | b"--ids" | b"--feat" | b"--origin") {
            rest.next();
            rest.next();
        } else {
            break;
        }
    }
    let mut first = true;
    for a in rest {
        if a.is_empty() && out.len == 0 {
            continue;
        }
        // The program's argv[0] as it was given (--argv0), in place of its path.
        let shown = if first && as_given { argv0.unwrap_or(a) } else { a };
        first = false;
        out.s(shown).s(b"\0");
    }
    // The kernel's own file ends in one NUL per argument; a trailing empty split is not one.
    if raw.last() == Some(&0) && out.len >= 2 && out.buf[out.len - 2] == 0 {
        out.len -= 1;
    }
}

/// The guest program a loader process runs (its first argument after the loader's own), for
/// `/proc/<pid>/exe`. Returns its length in `out`, 0 if unknown.
pub fn program_of(pid: u32, out: &mut [u8]) -> usize {
    let mut t = Text::new();
    cmdline_as(pid, &mut t, false);
    let first = t.bytes().split(|&b| b == 0).next().unwrap_or(&[]);
    let n = first.len().min(out.len());
    out[..n].copy_from_slice(&first[..n]);
    n
}

/// Fixed-size text builder (no allocation; safe in the signal handler).
struct Text {
    buf: [u8; 4096],
    len: usize,
}

impl Text {
    fn new() -> Text {
        Text {
            buf: [0; 4096],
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

/// The rootfs filesystem's name, from its statfs magic number.
fn fs_type(root_fd: i32) -> &'static [u8] {
    let mut st = [0u8; 120];
    sys6(
        nr::FSTATFS,
        [root_fd as usize, st.as_mut_ptr() as usize, 0, 0, 0, 0],
    );
    match u64::from_le_bytes(st[..8].try_into().unwrap_or([0; 8])) {
        0xEF53 => b"ext4",
        0xF2F5_2010 => b"f2fs",
        0x0102_1994 => b"tmpfs",
        0x9123_683E => b"btrfs",
        0x5846_5342 => b"xfs",
        0x6573_5546 => b"fuse",
        _ => b"rootfs",
    }
}

/// The rootfs device as "major:minor" (Linux's dev_t encoding), from fstat.
fn root_dev(root_fd: i32, out: &mut Text) {
    let mut st = [0u8; 256];
    sys6(
        nr::NEWFSTATAT,
        [
            root_fd as usize,
            c"".as_ptr() as usize,
            st.as_mut_ptr() as usize,
            AT_EMPTY_PATH as usize,
            0,
            0,
        ],
    );
    let dev = u64::from_le_bytes(st[..8].try_into().unwrap_or([0; 8]));
    let major = ((dev >> 8) & 0xfff) | ((dev >> 32) & !0xfff);
    let minor = (dev & 0xff) | ((dev >> 12) & !0xff);
    out.u(major).s(b":").u(minor);
}

fn content(shim: Shim, root_fd: i32, out: &mut Text) {
    match shim {
        Shim::Cmdline(pid) => cmdline(pid, out),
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
        Shim::Mounts => {
            out.s(b"/dev/root / ")
                .s(fs_type(root_fd))
                .s(b" rw,relatime 0 0\n");
            out.s(b"proc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n");
            out.s(b"sysfs /sys sysfs ro,nosuid,nodev,noexec,relatime 0 0\n");
            out.s(b"tmpfs /dev tmpfs rw,nosuid,relatime 0 0\n");
            out.s(b"devpts /dev/pts devpts rw,nosuid,noexec,relatime 0 0\n");
        }
        Shim::MountInfo => {
            out.s(b"21 1 ");
            root_dev(root_fd, out);
            out.s(b" / / rw,relatime shared:1 - ")
                .s(fs_type(root_fd))
                .s(b" /dev/root rw\n");
            out.s(b"22 21 0:22 / /proc rw,nosuid,nodev,noexec,relatime shared:2 - proc proc rw\n");
            out.s(b"23 21 0:23 / /sys ro,nosuid,nodev,noexec,relatime shared:3 - sysfs sysfs ro\n");
            out.s(b"24 21 0:24 / /dev rw,nosuid,relatime shared:4 - tmpfs tmpfs rw\n");
            out.s(b"25 24 0:25 / /dev/pts rw,nosuid,noexec,relatime shared:5 - devpts devpts rw\n");
        }
        Shim::NetDev => {
            out.s(b"Inter-|   Receive                                                |  Transmit\n");
            out.s(b" face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n");
            let mut names = [[0u8; 16]; 64];
            let count = super::netlink::names(&mut names);
            for name in &names[..count.min(30)] {
                let name = &name[..name.iter().position(|&b| b == 0).unwrap_or(15)];
                for _ in name.len()..6 {
                    out.s(b" ");
                }
                // The kernel's columns: %8 %7 %4 %4 %4 %5 %10 %9 | %8 %7 %4 %4 %4 %5 %7 %10
                out.s(name).s(b":       0       0    0    0    0     0          0         0");
                out.s(b"        0       0    0    0    0     0       0          0\n");
            }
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
    content(shim, root_fd, &mut text);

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
