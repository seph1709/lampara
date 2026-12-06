//! The guest runtime: the part of Lampara that lives inside every guest process.
//!
//! A seccomp filter traps the syscalls that take a path (see `filter.rs`); the `SIGSYS`
//! handler (see `handler.rs`) translates the path into the rootfs and issues the real call.
//! Every other syscall runs untouched (ADR-0004).
//!
//! **One trampoline per session.** The runtime's own syscalls go through a tiny `syscall;
//! ret` stub at a random page chosen when the session starts. The filter allows trapped
//! syscalls only from that page. Every process in the session maps the stub at the same
//! address (the loader receives it as `--tramp`), so the filter, installed once and inherited
//! across `fork` and `execve`, stays valid for the whole process tree and filters never stack.
//!
//! This is a compatibility layer, not a security boundary: the Android app sandbox is.

mod arch;
mod filter;
mod gamepad;
mod handler;
pub mod identity;
mod legacy;
mod netlink;
mod path;
mod stacks;
pub mod procfs;

use core::cell::UnsafeCell;
use core::ffi::CStr;
use core::sync::atomic::{AtomicBool, Ordering};

use syscall_abi::consts::*;
use syscall_abi::{self as sys, nr, syscall6, Errno};

pub use handler::open_program;
pub use path::{open_in_root, probe, PathBuf};

/// Signal number of `SIGSYS` on both supported architectures.
const SIGSYS: usize = 31;
/// The rootfs directory's descriptor number in every guest process, out of the guest's way.
/// Fixed, so the filter can guard it (ADR-0011).
const ROOT_FD: usize = 900;
/// ROOT_FD as it appears in /proc/self/fd, left out of a guest's listing (handler.rs).
pub(crate) const ROOT_FD_NAME: &[u8] = b"900";

/// Session-wide settings, written once before the handler is installed, then only read.
pub struct Config {
    /// Descriptor of the rootfs directory (`O_PATH`): `ROOT_FD`, unless a low hard limit forbids it.
    pub root_fd: i32,
    /// Canonical host path of the rootfs, no trailing slash.
    pub root: PathBuf,
    /// The session's original root (the distribution), which a chroot does not move and every
    /// program after it inherits (`--origin`): where container mounts' sources are.
    pub origin: PathBuf,
    /// Host path of the loader executable, for re-entering it on `execve`.
    pub loader: PathBuf,
    /// The guest path of the running program, answered for `/proc/self/exe` (its host path
    /// for an Android program).
    pub exe: PathBuf,
    /// An Android program (its interpreter is Android's linker, ADR-0024): it sees host paths
    /// for itself and its descriptors, as Android's linker needs to choose its namespaces.
    pub android: bool,
    /// Page address of the session trampoline.
    pub trampoline: usize,
}

struct Global(UnsafeCell<Option<Config>>);
// SAFETY: written once by the single thread that exists before the guest starts, read-only
// afterwards (including from signal handlers on other threads).
unsafe impl Sync for Global {}
static CONFIG: Global = Global(UnsafeCell::new(None));

/// The root after a `chroot` (handler::chroot): the process's own, unlike the session's.
struct Chroot(UnsafeCell<Option<PathBuf>>);
// SAFETY: written by `chroot`, which a process calls before it runs anything inside the new root;
// a thread reading it while another moves the root may see either (as with any chroot race).
unsafe impl Sync for Chroot {}
static CHROOT: Chroot = Chroot(UnsafeCell::new(None));

/// The host path of the process's root: the session's, or where `chroot` moved it.
/// Whether this process moved its root (`chroot`, a container).
pub fn chrooted() -> bool {
    // SAFETY: see `Chroot`.
    unsafe { &*CHROOT.0.get() }.is_some()
}

pub fn root_path() -> &'static PathBuf {
    // SAFETY: see `Chroot`.
    match unsafe { &*CHROOT.0.get() } {
        Some(p) => p,
        None => &config().root,
    }
}

/// Moves the process's root path (its descriptor is moved by the caller).
pub fn set_root_path(p: PathBuf) {
    // SAFETY: see `Chroot`.
    unsafe { *CHROOT.0.get() = Some(p) };
}

struct Origin(UnsafeCell<Option<PathBuf>>);
// SAFETY: written once by the loader's single thread before `start`.
unsafe impl Sync for Origin {}
static ORIGIN: Origin = Origin(UnsafeCell::new(None));

/// The session's original root given by the program that started this one (`--origin`).
pub fn set_origin(path: &[u8]) {
    let mut p = PathBuf::new();
    if p.push(path).is_ok() {
        // SAFETY: see `Origin`.
        unsafe { *ORIGIN.0.get() = Some(p) };
    }
}

/// Whether `start` has stored the configuration (the loader's own early lookups run before).
pub fn configured() -> bool {
    // SAFETY: see `Global`.
    unsafe { &*CONFIG.0.get() }.is_some()
}

/// The session configuration. Only called after `start` stored it.
pub fn config() -> &'static Config {
    // SAFETY: see `Global`; `start` stores it before any reader can run.
    match unsafe { &*CONFIG.0.get() } {
        Some(c) => c,
        None => sys::exit_group(127),
    }
}

/// Maps the trampoline page at `addr` and routes this process's syscalls through it.
/// Must be the first thing a loader does when it joins an existing session, because the
/// inherited filter traps path syscalls from anywhere else.
pub fn join_trampoline(addr: usize, page: usize) -> Result<(), Errno> {
    map_trampoline(addr, page)?;
    // SAFETY: the page now holds the trampoline code, executable.
    unsafe { sys::use_trampoline(addr) };
    Ok(())
}

fn map_trampoline(addr: usize, page: usize) -> Result<(), Errno> {
    // SAFETY: MAP_FIXED_NOREPLACE never replaces an existing mapping.
    let at = unsafe {
        sys::mmap(
            addr,
            page,
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE,
            -1,
            0,
        )
    }?;
    if at != addr {
        return Err(Errno::EEXIST);
    }
    // SAFETY: the page was just mapped writable and is ours alone.
    unsafe {
        core::ptr::copy_nonoverlapping(
            sys::TRAMPOLINE_CODE.as_ptr(),
            addr as *mut u8,
            sys::TRAMPOLINE_CODE.len(),
        );
        sys::mprotect(addr, page, PROT_READ | PROT_EXEC)?;
    }
    Ok(())
}

/// Picks a random page for a new session's trampoline and maps it. The range stays inside a
/// 39-bit address space, the smallest used by arm64 Android kernels.
fn new_trampoline(random: u64, page: usize) -> Result<usize, Errno> {
    const LO: u64 = 0x10_0000_0000;
    const SPAN: u64 = 0x20_0000_0000;
    let mut r = random;
    for _ in 0..16 {
        let addr = ((LO + r % SPAN) as usize) & !(page - 1);
        match map_trampoline(addr, page) {
            Ok(()) => return Ok(addr),
            Err(Errno::EEXIST) => r = r.rotate_left(17) ^ 0x9e37_79b9_7f4a_7c15,
            Err(e) => return Err(e),
        }
    }
    Err(Errno::EEXIST)
}

static DEBUG: AtomicBool = AtomicBool::new(false);

/// Kernel features as an earlier program of the session probed them (`--feat`).
pub fn restore_features(text: &[u8]) -> bool {
    path::restore_features(text)
}

/// Testing: netlink as on Android 11+ (`LAMPARA_NETLINK_LIKE_ANDROID=1`).
pub fn netlink_like_android(on: bool) {
    netlink::set_like_android(on);
}

/// Port rewrites for a container's programs (`LAMPARA_PORTS`, "80:8081,443:8443"): a bind to
/// the first port of a pair binds the second, and a local connect to it reaches the second.
pub fn set_port_map(text: &[u8]) {
    handler::set_port_map(text);
}

/// A container's own loopback address (`LAMPARA_IP`): its servers listen there and its
/// loopback connections go there, so containers can use the same ports (handler.rs).
pub fn set_own_ip(text: &[u8]) {
    handler::set_own_ip(text);
}

/// A container's mounts (`LAMPARA_BINDS`, "target=source;…"; path.rs).
pub fn set_binds(text: &[u8]) {
    path::set_binds(text);
}

/// The cgroup view (`LAMPARA_CGROUP`; path.rs).
pub fn set_cgroup(text: &[u8]) {
    path::set_cgroup(text);
}

/// A container's read-only paths (`LAMPARA_RO`, "path=ro;path=rw;…"; path.rs).
pub fn set_read_only(text: &[u8]) {
    path::set_read_only(text);
}

/// A container's own hostname (`LAMPARA_HOSTNAME`): what uname answers it, as in its own UTS
/// namespace on Docker.
pub fn set_hostname(text: &[u8]) {
    handler::set_hostname(text);
}

/// Reports platform-blocked syscalls on stderr (`LAMPARA_DEBUG=1`).
pub fn set_debug(on: bool) {
    DEBUG.store(on, Ordering::Relaxed);
}

/// Called by the handler when it refuses a call itself (chroot elsewhere, mount, ...):
/// reported with `LAMPARA_DEBUG=1`, so a program that hits one is found by name instead of by
/// a vague failure (pacman's hooks failed on chroot with only "command failed").
fn note_refusal(number: usize, errno: u32) {
    if !DEBUG.load(Ordering::Relaxed) {
        return;
    }
    let mut line = [0u8; 96];
    let mut n = 0;
    let put = |b: &[u8], line: &mut [u8; 96], n: &mut usize| {
        line[*n..*n + b.len()].copy_from_slice(b);
        *n += b.len();
    };
    put(b"lampara: refused syscall ", &mut line, &mut n);
    let mut digits = [0u8; 20];
    for v in [number, errno as usize] {
        let mut d = 0;
        let mut x = v;
        loop {
            digits[d] = b'0' + (x % 10) as u8;
            d += 1;
            x /= 10;
            if x == 0 {
                break;
            }
        }
        while d > 0 {
            d -= 1;
            line[n] = digits[d];
            n += 1;
        }
        if v == number {
            put(b" with errno ", &mut line, &mut n);
        }
    }
    put(b"\n", &mut line, &mut n);
    let _ = sys::write_all(2, &line[..n]);
}

/// Called by the handler when Android's filter, not ours, trapped a syscall: `translated` when
/// the runtime answered it through its replacement (legacy.rs), else it got ENOSYS.
fn note_platform_block(number: usize, translated: bool) {
    if !DEBUG.load(Ordering::Relaxed) {
        return;
    }
    let mut line = [0u8; 96]; // prefix 34 + up to 20 digits + suffix up to 30
    let prefix = b"lampara: platform blocked syscall ";
    line[..prefix.len()].copy_from_slice(prefix);
    let mut n = prefix.len();
    let mut digits = [0u8; 20];
    let mut d = 0;
    let mut v = number;
    loop {
        digits[d] = b'0' + (v % 10) as u8;
        d += 1;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    while d > 0 {
        d -= 1;
        line[n] = digits[d];
        n += 1;
    }
    let suffix: &[u8] = if translated { b", answered by its replacement\n" } else { b", answered ENOSYS\n" };
    line[n..n + suffix.len()].copy_from_slice(suffix);
    n += suffix.len();
    let _ = sys::write_all(2, &line[..n]);
}

/// Installs the `SIGSYS` handler alone. Every guest gets it, with or without a rootfs, so a
/// syscall that Android's app filter refuses fails with `ENOSYS` instead of killing the
/// process. Must run before the loader's own first syscall that the platform might refuse.
pub fn install_platform_handler() -> Result<(), Errno> {
    handler::install(SIGSYS)
}

/// Moves the root descriptor to `ROOT_FD`, the same number in every process of the session
/// (or as high as a low hard limit allows)
/// (the filter guards that number; see ADR-0011), and returns it.
///
/// A soft `RLIMIT_NOFILE` at or below `ROOT_FD` (`ulimit -n 256`) is raised for the one `dup3`
/// and put back: a descriptor above the limit stays valid. Before, such a limit made every
/// later program start fail with EINVAL.
pub fn park_root_fd(fd: i32) -> Result<i32, Errno> {
    if fd as usize == ROOT_FD {
        return Ok(fd);
    }
    const RLIMIT_NOFILE: usize = 7;
    let mut lim = [0u64; 2]; // soft, hard
    // SAFETY: prlimit64 on ourselves, reading into `lim`.
    let got = unsafe {
        syscall6(nr::PRLIMIT64, 0, RLIMIT_NOFILE, 0, lim.as_mut_ptr() as usize, 0, 0)
    } >= 0;
    let raise = got && lim[0] <= ROOT_FD as u64 && lim[1] > ROOT_FD as u64;
    if raise {
        let wider = [ROOT_FD as u64 + 1, lim[1]];
        // SAFETY: prlimit64 on ourselves with a valid new limit.
        unsafe { syscall6(nr::PRLIMIT64, 0, RLIMIT_NOFILE, wider.as_ptr() as usize, 0, 0, 0) };
    }
    // SAFETY: dup3 of a descriptor we own onto the runtime's reserved number.
    let r = sys::check(unsafe { syscall6(nr::DUP3, fd as usize, ROOT_FD, O_CLOEXEC as usize, 0, 0, 0) });
    if raise {
        // SAFETY: restores the limit read above.
        unsafe { syscall6(nr::PRLIMIT64, 0, RLIMIT_NOFILE, lim.as_ptr() as usize, 0, 0, 0) };
    }
    if r.is_ok() {
        let _ = sys::close(fd);
        return Ok(ROOT_FD as i32);
    }
    // A hard limit at or below ROOT_FD (`ulimit -n 256` lowers both): no descriptor can be
    // that high in this process, so take the highest one it allows. The filter's guard is
    // for ROOT_FD, so here the guest could close the root (rare: only under such a limit).
    let top = if got { lim[0].min(ROOT_FD as u64) as usize } else { 64 };
    // SAFETY: fcntl(F_DUPFD_CLOEXEC) on a descriptor we own.
    let high = unsafe {
        syscall6(nr::FCNTL, fd as usize, F_DUPFD_CLOEXEC as usize, top.saturating_sub(1).max(3), 0, 0, 0)
    };
    if high < 0 {
        return Ok(fd); // no higher slot free: stay where it is
    }
    let _ = sys::close(fd);
    Ok(high as i32)
}

/// The program's path with every symlink resolved, as the kernel reports `/proc/self/exe`.
/// Programs find their files relative to it (`$ORIGIN` in library paths: Java's
/// `libjli.so`, Electron apps, VS Code's server): given the path as typed
/// (`/usr/bin/javac`, a symlink), they looked in the wrong place.
///
/// An Android program (`android`: its interpreter is Android's linker, ADR-0024) gets its host
/// path instead: Android's linker chooses the library namespaces it may load from by the
/// program's path (`dir.system = /data` in /linkerconfig), and a distribution path matched no
/// rule, so the phone's Vulkan loader could not reach the ART module's libnativeloader.so.
fn resolved_exe(root_fd: i32, exe: &CStr, root: &PathBuf, android: bool) -> Result<PathBuf, Errno> {
    if let Ok(fd) = open_in_root(root_fd, exe, O_PATH | O_CLOEXEC, 0) {
        let mut host = PathBuf::new();
        let found = path::fd_path(fd, &mut host);
        let _ = sys::close(fd);
        if found.is_ok() && android {
            return Ok(host);
        }
        if found.is_ok() {
            if let Some(guest) = path::to_guest(root.bytes(), host.bytes()) {
                let mut out = PathBuf::new();
                out.push(guest)?;
                return Ok(out);
            }
        }
    }
    PathBuf::from_cstr(exe)
}

/// Whether `path` names Android's own system (a host tree: /system, /apex...), as an Android
/// program's interpreter does.
pub fn is_host_path(path: &[u8]) -> bool {
    path::place(path) == path::Place::Host
}

/// How this process joins the runtime.
#[derive(Clone, Copy, Debug)]
pub enum Session {
    /// First process: create the trampoline and install the filter.
    New { random: u64 },
    /// Started by the runtime's `execve`: trampoline already joined, filter inherited.
    Joined { trampoline: usize },
}

/// Stores the configuration, installs the `SIGSYS` handler and, for a new session, the
/// trampoline and filter. After this, the guest may run.
pub fn start(
    session: Session,
    root_fd: i32,
    loader_path: &CStr,
    exe: &CStr,
    android: bool,
    page: usize,
) -> Result<(), Errno> {
    let trampoline = match session {
        Session::New { random } => new_trampoline(random, page)?,
        Session::Joined { trampoline } => trampoline,
    };

    let mut root = PathBuf::new();
    path::fd_path(root_fd, &mut root)?;
    let exe = resolved_exe(root_fd, exe, &root, android)?;
    let mut origin = PathBuf::new();
    // SAFETY: written by set_origin before start, single-threaded.
    match unsafe { &*ORIGIN.0.get() } {
        Some(o) => origin.push(o.bytes())?,
        None => origin.push(root.bytes())?,
    }
    let config = Config {
        root_fd,
        root,
        origin,
        loader: PathBuf::from_cstr(loader_path)?,
        exe,
        android,
        trampoline,
    };
    // SAFETY: single-threaded, before the handler exists (see `Global`).
    unsafe { *CONFIG.0.get() = Some(config) };

    handler::install(SIGSYS)?;
    if let Session::New { .. } = session {
        // SAFETY: the trampoline page holds the stub.
        unsafe { sys::use_trampoline(trampoline) };
        filter::install(trampoline, ROOT_FD)?;
    }
    Ok(())
}
