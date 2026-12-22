//! Fixed-size, NUL-terminated paths (no allocation, safe in a signal handler) and the rules
//! that decide where a guest path points.

use core::ffi::CStr;
use core::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};

use syscall_abi::consts::*;
use syscall_abi::{self as sys, nr, syscall6, Errno};

/// `PATH_MAX`, including the terminating NUL.
pub const PATH_MAX: usize = 4096;

/// A path in a fixed buffer, always NUL-terminated at `len`.
pub struct PathBuf {
    buf: [u8; PATH_MAX],
    len: usize,
}

impl PathBuf {
    pub const fn new() -> PathBuf {
        PathBuf {
            buf: [0; PATH_MAX],
            len: 0,
        }
    }

    pub fn from_cstr(s: &CStr) -> Result<PathBuf, Errno> {
        let mut p = PathBuf::new();
        p.push(s.to_bytes())?;
        Ok(p)
    }

    /// Copies a NUL-terminated string from guest memory.
    ///
    /// # Safety
    /// `ptr` must be readable up to its NUL or `PATH_MAX` bytes. A bad guest pointer faults
    /// here instead of returning `EFAULT` (a known gap of this version).
    pub unsafe fn from_guest(ptr: usize) -> Result<PathBuf, Errno> {
        if ptr == 0 {
            return Err(Errno::EFAULT);
        }
        let mut p = PathBuf::new();
        let src = ptr as *const u8;
        loop {
            // SAFETY: see contract.
            let b = unsafe { src.add(p.len).read_volatile() };
            if b == 0 {
                p.redirect_cgroup();
                p.unhost();
                return Ok(p);
            }
            if p.len + 1 >= PATH_MAX {
                return Err(Errno::ENAMETOOLONG);
            }
            p.buf[p.len] = b;
            p.len += 1;
        }
    }

    /// An Android program's own view (ADR-0024): it names the distribution by its host path
    /// (/data/data/<app>/files/<distro>/...), as /proc/self/exe and /proc/self/fd show it to
    /// it; that prefix is the rootfs itself.
    fn unhost(&mut self) {
        if !super::configured() || !super::config().android || super::chrooted() {
            return;
        }
        let root = super::config().root.bytes();
        let n = root.len();
        if n < 2 || !self.bytes().starts_with(root) || !matches!(self.bytes().get(n), None | Some(b'/')) {
            return;
        }
        if self.len == n {
            self.buf[0] = b'/';
            self.len = 1;
        } else {
            self.buf.copy_within(n..self.len, 0);
            self.len -= n;
        }
    }

    /// /sys/fs/cgroup to the cgroup view `LAMPARA_CGROUP` names (see `set_cgroup`).
    fn redirect_cgroup(&mut self) {
        let n = CGROUP_LEN.load(Ordering::Relaxed);
        const PREFIX: &[u8] = b"/sys/fs/cgroup";
        if n == 0 || !self.bytes().starts_with(PREFIX) || !matches!(self.bytes().get(PREFIX.len()), None | Some(b'/')) {
            return;
        }
        let rest = self.len - PREFIX.len();
        if n + rest + 1 >= PATH_MAX {
            return;
        }
        // SAFETY: see `Cgroup`.
        let dir = unsafe { &*CGROUP.0.get() };
        self.buf.copy_within(PREFIX.len()..self.len, n);
        self.buf[..n].copy_from_slice(&dir[..n]);
        self.len = n + rest;
        self.buf[self.len] = 0;
    }

    /// Empties the path in place (no 4 KiB temporary on the stack).
    pub fn clear(&mut self) {
        self.len = 0;
        self.buf[0] = 0;
    }

    /// Like `from_guest`, filling this buffer in place (no 4 KiB temporary on the stack).
    ///
    /// # Safety
    /// As `from_guest`.
    pub unsafe fn load_guest(&mut self, ptr: usize) -> Result<(), Errno> {
        if ptr == 0 {
            return Err(Errno::EFAULT);
        }
        self.clear();
        let src = ptr as *const u8;
        loop {
            // SAFETY: see contract.
            let b = unsafe { src.add(self.len).read_volatile() };
            if b == 0 {
                self.buf[self.len] = 0;
                self.redirect_cgroup();
                return Ok(());
            }
            if self.len + 1 >= PATH_MAX {
                return Err(Errno::ENAMETOOLONG);
            }
            self.buf[self.len] = b;
            self.len += 1;
        }
    }

    /// Raw writable buffer, for a syscall to fill; `set_len` afterwards.
    pub fn raw(&mut self) -> &mut [u8; PATH_MAX] {
        &mut self.buf
    }

    pub fn set_len(&mut self, len: usize) {
        self.len = len.min(PATH_MAX - 1);
        self.buf[self.len] = 0;
    }

    pub fn push(&mut self, bytes: &[u8]) -> Result<(), Errno> {
        if self.len + bytes.len() + 1 > PATH_MAX {
            return Err(Errno::ENAMETOOLONG);
        }
        self.buf[self.len..self.len + bytes.len()].copy_from_slice(bytes);
        self.len += bytes.len();
        self.buf[self.len] = 0;
        Ok(())
    }

    pub fn bytes(&self) -> &[u8] {
        &self.buf[..self.len]
    }

    pub fn as_cstr(&self) -> &CStr {
        // The buffer always has a NUL at `len` and no NUL before it.
        CStr::from_bytes_until_nul(&self.buf[..=self.len]).unwrap_or(c"")
    }

    pub fn as_ptr(&self) -> usize {
        self.buf.as_ptr() as usize
    }
}

/// Where a guest path points.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Place {
    /// Relative (or empty): resolved by the kernel from the directory fd or the working
    /// directory, both of which are already inside the rootfs.
    Relative,
    /// One of the host's virtual filesystems, used as they are.
    Host,
    /// An absolute path into the rootfs.
    Root,
}

/// Host virtual filesystems that a guest sees directly.
/// `/storage` and `/sdcard` are the phone's shared storage (Downloads, DCIM, Documents): used
/// as they are, like Android's own apps see them, once the app has storage access.
/// Android's own system (`/system`, `/vendor`, `/apex` and the rest, ADR-0024): read-only
/// trees no Linux distribution uses, where the phone's drivers live (its Vulkan driver), with
/// the linker and configuration they load through.
const HOST_TREES: [&[u8]; 12] = [
    b"/proc",
    b"/dev",
    b"/sys",
    b"/storage",
    b"/sdcard",
    b"/system",
    b"/vendor",
    b"/apex",
    b"/odm",
    b"/product",
    b"/system_ext",
    b"/linkerconfig",
];

pub fn place(path: &[u8]) -> Place {
    if path.first() != Some(&b'/') {
        return Place::Relative;
    }
    // /dev/shm is the distro's own (rootfs/dev/shm): Android has no /dev/shm, and POSIX shared
    // memory and semaphores (Python's multiprocessing locks, Chromium) live there.
    if is_shm(path) {
        return Place::Root;
    }
    for tree in HOST_TREES {
        if path.starts_with(tree) && matches!(path.get(tree.len()), None | Some(b'/')) {
            return Place::Host;
        }
    }
    // An Android program resolves its own host path (its linker's realpath, ADR-0024): the
    // directories above the rootfs (/data, /data/data, ...) are the host's.
    if super::configured() && super::config().android && !super::chrooted() {
        let root = super::config().root.bytes();
        if path.len() > 1 && root.starts_with(path) && root.get(path.len()) == Some(&b'/') {
            return Place::Host;
        }
    }
    Place::Root
}

fn is_shm(path: &[u8]) -> bool {
    path.starts_with(b"/dev/shm") && matches!(path.get(8), None | Some(b'/'))
}

/// Whether the walk, standing in the rootfs's own root, has reached one of the host's trees:
/// `proc`, `sys`, or `dev` other than `dev/shm` (the distro's own). Reached by a link inside
/// the distro (/etc/mtab -> ../proc/self/mounts, a link to /dev/null) or by `..`; the rest of
/// the path is the host's to resolve (ADR-0020). The rootfs keeps empty, read-only `dev`,
/// `proc` and `sys` directories, as a container's image does, so tools that resolve paths
/// themselves (systemd) see ordinary directories.
fn host_tree_at_root(comp: &[u8], rest: &[u8]) -> bool {
    match comp {
        b"proc" | b"sys" | b"storage" | b"sdcard" => true,
        b"system" | b"vendor" | b"apex" | b"odm" | b"product" | b"system_ext" | b"linkerconfig" => true,
        b"dev" => {
            let skip = rest.iter().position(|&b| b != b'/').unwrap_or(rest.len());
            let next = &rest[skip..];
            !(next.starts_with(b"shm") && matches!(next.get(3), None | Some(b'/')))
        }
        _ => false,
    }
}

/// Whether `openat2` with `RESOLVE_IN_ROOT` works here: 0 unknown, 1 yes, 2 no.
/// Set by [`probe`] at start-up, outside the signal handler: on kernels before 5.6, or where
/// Android's app filter traps `openat2`, calling it from inside the handler would kill the
/// process (the platform's `SIGSYS` arrives while `SIGSYS` is blocked).
static OPENAT2: AtomicU8 = AtomicU8::new(0);
/// Whether `faccessat2` (Linux 5.8) works here, same encoding.
static FACCESSAT2: AtomicU8 = AtomicU8::new(0);

/// Decides which kernel features the resolver may use. `force_fallback` (from
/// `LAMPARA_NO_OPENAT2=1`) tests the fallback paths on kernels that have everything.
pub fn probe(root_fd: i32, force_fallback: bool) {
    let how = sys::OpenHow {
        flags: (O_PATH | O_CLOEXEC) as u64,
        mode: 0,
        resolve: RESOLVE_IN_ROOT,
    };
    let openat2 = !force_fallback
        && match sys::openat2(root_fd, c".", &how) {
            Ok(fd) => {
                let _ = sys::close(fd);
                true
            }
            Err(_) => false,
        };
    OPENAT2.store(if openat2 { 1 } else { 2 }, Ordering::Relaxed);
    // SAFETY: faccessat2 with an empty path on a descriptor we own; no memory written.
    let faccessat2 = !force_fallback
        && sys::check(unsafe {
            syscall6(
                nr::FACCESSAT2,
                root_fd as usize,
                c"".as_ptr() as usize,
                0,
                AT_EMPTY_PATH as usize,
                0,
                0,
            )
        })
        .is_ok();
    FACCESSAT2.store(if faccessat2 { 1 } else { 2 }, Ordering::Relaxed);
    let bad = usize::MAX; // -1: an invalid descriptor
    let statx = usable(nr::STATX, [bad, 0, 0, 0, 0, 0]);
    let renameat2 = usable(nr::RENAMEAT2, [bad, 0, bad, 0, 0, 0]);
    let fchmodat2 = usable(nr::FCHMODAT2, [bad, 0, 0, 0, 0, 0]);
    FEATURES[Feature::Statx as usize].store(if statx { 1 } else { 2 }, Ordering::Relaxed);
    FEATURES[Feature::Renameat2 as usize].store(if renameat2 { 1 } else { 2 }, Ordering::Relaxed);
    FEATURES[Feature::Fchmodat2 as usize].store(if fchmodat2 { 1 } else { 2 }, Ordering::Relaxed);
}

/// The probe's answers as five digits (1 usable, 2 not): openat2, faccessat2, statx,
/// renameat2, fchmodat2. Passed to every program the session starts (`--feat`), which then
/// skips probing: on Android each refused probe was itself a platform trap, on every start.
pub fn features_text(out: &mut [u8; 6]) -> &[u8] {
    let all = [
        OPENAT2.load(Ordering::Relaxed),
        FACCESSAT2.load(Ordering::Relaxed),
        FEATURES[Feature::Statx as usize].load(Ordering::Relaxed),
        FEATURES[Feature::Renameat2 as usize].load(Ordering::Relaxed),
        FEATURES[Feature::Fchmodat2 as usize].load(Ordering::Relaxed),
    ];
    for (o, v) in out.iter_mut().zip(all) {
        *o = b'0' + v;
    }
    out[5] = 0;
    &out[..6]
}

/// Restores what `features_text` wrote; false (and nothing changed) if it is not five 1s/2s.
pub fn restore_features(text: &[u8]) -> bool {
    if text.len() != 5 || !text.iter().all(|&b| b == b'1' || b == b'2') {
        return false;
    }
    let v = |i: usize| text[i] - b'0';
    OPENAT2.store(v(0), Ordering::Relaxed);
    FACCESSAT2.store(v(1), Ordering::Relaxed);
    FEATURES[Feature::Statx as usize].store(v(2), Ordering::Relaxed);
    FEATURES[Feature::Renameat2 as usize].store(v(3), Ordering::Relaxed);
    FEATURES[Feature::Fchmodat2 as usize].store(v(4), Ordering::Relaxed);
    true
}

/// Syscalls the handler may need that older kernels or Android's filter may lack.
#[derive(Clone, Copy, Debug)]
pub enum Feature {
    Statx = 0,
    Renameat2 = 1,
    Fchmodat2 = 2,
}
/// 1 allowed, 2 refused; index by `Feature`.
static FEATURES: [AtomicU8; 3] = [AtomicU8::new(0), AtomicU8::new(0), AtomicU8::new(0)];

pub fn have(f: Feature) -> bool {
    FEATURES[f as usize].load(Ordering::Relaxed) == 1
}

/// A syscall is usable unless it answers ENOSYS (missing, or Android's filter trapped it and
/// the platform handler answered ENOSYS). Probed with arguments that fail harmlessly.
fn usable(n: usize, a: [usize; 6]) -> bool {
    // SAFETY: called with an invalid descriptor and null pointers: the kernel rejects the
    // call before touching memory.
    let r = unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) };
    r != -(Errno::ENOSYS.0 as isize)
}

pub fn have_openat2() -> bool {
    // The kernel knows nothing of a container's mounts: with mounts, every path is walked here.
    OPENAT2.load(Ordering::Relaxed) == 1 && BIND_N.load(Ordering::Relaxed) == 0
}

pub fn have_faccessat2() -> bool {
    FACCESSAT2.load(Ordering::Relaxed) == 1
}

/// The flags as `openat` would act on them, for `openat2`, which rejects what `openat`
/// quietly ignores: unknown bits, and anything beside `O_CLOEXEC`, `O_DIRECTORY` and
/// `O_NOFOLLOW` with `O_PATH`. Bun opens settings files with `O_PATH | O_LARGEFILE`; passed
/// as is, every one failed with EINVAL (Claude Code's installer then quietly did nothing).
fn openat_flags(flags: u32) -> u32 {
    // VALID_OPEN_FLAGS: the same bits on x86_64 and aarch64 (only their names differ).
    const VALID: u32 = 0o37_777_703;
    let flags = flags & VALID;
    if flags & O_PATH != 0 {
        flags & (O_PATH | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW)
    } else {
        flags
    }
}

/// Opens a host path reached through a link in the rootfs, with the /proc stand-ins a spelled
/// /proc path gets (procfs.rs): /etc/mtab reads the distro's mount table, not Android's.
fn open_host(root_fd: i32, at: &At, flags: u32, mode: u32) -> Result<i32, Errno> {
    let name = &at.name[..at.name.iter().position(|&b| b == 0).unwrap_or(at.name.len())];
    let shim = super::procfs::shim_for(name);
    if let Some(shim) = shim {
        if super::procfs::forced() || shim.always() {
            return super::procfs::open(root_fd, shim, flags);
        }
    }
    // SAFETY: openat with a NUL-terminated host path in `at`.
    let r = sys::check(unsafe {
        syscall6(nr::OPENAT, AT_FDCWD as isize as usize, at.name_ptr(), flags as usize, mode as usize, 0, 0)
    })
    .map(|fd| fd as i32);
    match (r, shim) {
        (Err(Errno::EACCES) | Err(Errno::EPERM), Some(shim)) => super::procfs::open(root_fd, shim, flags),
        (r, _) => r,
    }
}

/// Opens `path` inside the rootfs, with `..` and absolute symlinks confined to it: one
/// `openat2(RESOLVE_IN_ROOT)` where the kernel has it, else the component walk in [`resolve`].
pub fn open_in_root(root_fd: i32, path: &CStr, flags: u32, mode: u32) -> Result<i32, Errno> {
    // An open descriptor's file (a program with no name in the rootfs, handler.rs fd_program):
    // reopened through the host's /proc, not looked up in the rootfs.
    if let Some(d) = path.to_bytes().strip_prefix(b"/proc/self/fd/") {
        if !d.is_empty() && d.len() < 10 && d.iter().all(u8::is_ascii_digit) {
            // SAFETY: openat on a NUL-terminated path.
            return sys::check(unsafe {
                syscall6(nr::OPENAT, AT_FDCWD as isize as usize, path.as_ptr() as usize, (flags & !O_CREAT) as usize, 0, 0, 0)
            })
            .map(|fd| fd as i32);
        }
    }
    let creates = flags & O_CREAT != 0 || flags & O_TMPFILE_BASE != 0;
    let mode = if creates { mode & 0o7777 } else { 0 };
    if have_openat2() {
        let how = sys::OpenHow {
            flags: openat_flags(flags) as u64,
            // openat2 rejects a mode without O_CREAT/O_TMPFILE; glibc may pass leftovers.
            mode: mode as u64,
            resolve: RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS,
        };
        // EAGAIN: the kernel saw a rename or mount race during a RESOLVE_IN_ROOT lookup and
        // asks the caller to retry (apt renames files all the time; a program start failed
        // with "cannot open ld-linux (errno 11)" while another install ran).
        let mut r = sys::openat2(root_fd, path, &how);
        for _ in 0..8 {
            if r != Err(Errno::EAGAIN) {
                break;
            }
            r = sys::openat2(root_fd, path, &how);
        }
        match r {
            // A path that the kernel resolved into the rootfs's empty, read-only dev/proc/sys
            // (a link into the host's trees) fails there: the walk below sends it to the host.
            // Other failures come out of the walk the same.
            Err(Errno::ENOENT) | Err(Errno::EACCES) => {}
            r => return r,
        }
    }
    let follow = flags & O_NOFOLLOW == 0;
    let at = resolve(root_fd, path.to_bytes(), follow)?;
    if at.is_host() {
        return open_host(root_fd, &at, flags, mode);
    }
    // The walk already followed every symlink it should; O_NOFOLLOW stops the kernel from
    // following one that appeared since (it would resolve against the host root).
    let flags = flags | O_NOFOLLOW;
    // SAFETY: openat on a directory descriptor we own, with a NUL-terminated name.
    let r = sys::check(unsafe {
        syscall6(
            nr::OPENAT,
            at.dir as usize,
            at.name_ptr(),
            flags as usize,
            mode as usize,
            0,
            0,
        )
    })
    .map(|fd| fd as i32);
    at.release();
    r
}

/// The last component of a resolved path and the directory that holds it.
pub struct At {
    /// Directory descriptor (`O_PATH`); owned unless it is the root descriptor itself.
    pub dir: i32,
    owned: bool,
    name: [u8; NAME_MAX + 1],
}

impl At {
    pub fn name_ptr(&self) -> usize {
        self.name.as_ptr() as usize
    }

    pub fn release(self) {
        if self.owned {
            let _ = sys::close(self.dir);
        }
    }
}

const NAME_MAX: usize = 255;
/// Symlinks followed in one resolution, as the kernel's limit.
const MAX_LINKS: usize = 40;
/// Directory depth kept open during a walk.
const MAX_DEPTH: usize = 128;

/// Walks an absolute guest path from the rootfs one component at a time, as
/// `RESOLVE_IN_ROOT` does in the kernel: `..` never climbs above the root, a symlink's
/// absolute target restarts at the root, relative targets continue where the link was, and at
/// most 40 links are followed. The final component is resolved through symlinks when
/// `follow_last`, and returned unresolved otherwise (or when it does not exist yet, so the
/// caller can create it).
///
/// Not atomic against concurrent renames in the rootfs; Lampara's runtime is a compatibility
/// layer inside the app sandbox, not a security boundary (ADR-0005).
pub fn resolve(root_fd: i32, path: &[u8], follow_last: bool) -> Result<At, Errno> {
    // Mounts apply to the guest's paths: the loader's own lookups before `start` stored the
    // configuration (which names the session's root, the mounts' base) see none.
    let binds = BIND_N.load(Ordering::Relaxed) > 0 && super::configured();
    // The kernel's own walk first, checked (see fast_parent): one open instead of one per
    // component. Not with a container's mounts, whose walk switches directories.
    if !binds {
        if let Some(at) = fast_parent(root_fd, path, follow_last) {
            return Ok(at);
        }
    }
    resolve_inner(root_fd, path, follow_last, binds)
}

/// The walk; with `binds`, a directory that is a mount target is entered at its source.
fn resolve_inner(root_fd: i32, path: &[u8], follow_last: bool, binds: bool) -> Result<At, Errno> {
    let mut stack = [root_fd; MAX_DEPTH];
    let mut depth = 0usize;
    let close_all = |stack: &[i32; MAX_DEPTH], depth: usize| {
        for &fd in &stack[1..=depth] {
            let _ = sys::close(fd);
        }
    };

    // `todo` holds the components still to walk; symlink targets are spliced in front.
    let mut todo = PathBuf::new();
    todo.push(path)?;
    let mut pos = 0usize;
    let mut links = 0usize;
    let mut target = [0u8; PATH_MAX];

    loop {
        let bytes = todo.bytes();
        while pos < bytes.len() && bytes[pos] == b'/' {
            pos += 1;
        }
        let start = pos;
        while pos < bytes.len() && bytes[pos] != b'/' {
            pos += 1;
        }
        let comp = &bytes[start..pos];
        let rest_start = pos;
        let is_last = bytes[pos..].iter().all(|&b| b == b'/');

        if comp.is_empty() {
            // Path was "/" (or ended in "/." / "/.."): the current directory itself.
            return Ok(At::keep(&stack, depth, b"."));
        }
        if depth == 0 && host_tree_at_root(comp, &bytes[pos..]) {
            // The host's own tree from here: "/" + this component + the rest.
            let rest = &bytes[start..];
            if rest.len() + 1 > NAME_MAX {
                return Err(Errno::ENAMETOOLONG);
            }
            let mut host = [0u8; NAME_MAX + 1];
            host[0] = b'/';
            host[1..1 + rest.len()].copy_from_slice(rest);
            return At::host(&host[..1 + rest.len()]);
        }
        if comp == b"." {
            if is_last {
                return Ok(At::keep(&stack, depth, b"."));
            }
            continue;
        }
        if comp == b".." {
            if depth > 0 {
                let _ = sys::close(stack[depth]);
                depth -= 1;
            }
            if is_last {
                return Ok(At::keep(&stack, depth, b"."));
            }
            continue;
        }
        if comp.len() > NAME_MAX {
            close_all(&stack, depth);
            return Err(Errno::ENAMETOOLONG);
        }
        let mut name = [0u8; NAME_MAX + 1];
        name[..comp.len()].copy_from_slice(comp);
        let comp_len = comp.len();

        if is_last && !follow_last {
            return Ok(final_at(binds, &stack, depth, &name[..comp_len]));
        }

        // An inner component is nearly always a plain directory: open it first, one syscall.
        // Only when that fails as "not a directory" (a symlink, under O_NOFOLLOW) is the link
        // read. Asking readlinkat first cost two syscalls per directory on every path.
        if !is_last {
            if depth + 1 >= MAX_DEPTH {
                close_all(&stack, depth);
                return Err(Errno::ENAMETOOLONG);
            }
            // SAFETY: openat on our directory descriptor with a NUL-terminated name.
            let fd = sys::check(unsafe {
                syscall6(
                    nr::OPENAT,
                    stack[depth] as usize,
                    name.as_ptr() as usize,
                    (O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) as usize,
                    0,
                    0,
                    0,
                )
            });
            match fd {
                Ok(fd) => {
                    depth += 1;
                    stack[depth] = if binds { mount_switch(fd as i32) } else { fd as i32 };
                    continue;
                }
                Err(Errno::ENOTDIR) => {} // a symlink, or a file: the link check decides
                Err(e) => {
                    close_all(&stack, depth);
                    return Err(e);
                }
            }
        }

        // SAFETY: readlinkat on our directory descriptor; writes at most PATH_MAX - 1 bytes.
        let link = sys::check(unsafe {
            syscall6(
                nr::READLINKAT,
                stack[depth] as usize,
                name.as_ptr() as usize,
                target.as_mut_ptr() as usize,
                PATH_MAX - 1,
                0,
                0,
            )
        });
        match link {
            Ok(n) => {
                links += 1;
                if links > MAX_LINKS {
                    close_all(&stack, depth);
                    return Err(Errno::ELOOP);
                }
                let target = &target[..n];
                if target.first() == Some(&b'/') {
                    close_all(&stack, depth);
                    depth = 0;
                }
                // todo = target + rest, spliced in place (a second path buffer here made the
                // walk need 13 KiB of stack: too much for a posix_spawn child's).
                let rest_len = todo.bytes().len() - rest_start;
                if target.len() + rest_len + 1 > PATH_MAX {
                    close_all(&stack, depth);
                    return Err(Errno::ENAMETOOLONG);
                }
                let buf = todo.raw();
                buf.copy_within(rest_start..rest_start + rest_len, target.len());
                buf[..target.len()].copy_from_slice(target);
                todo.set_len(target.len() + rest_len);
                pos = 0;

            }
            // Not a symlink (EINVAL), or does not exist (ENOENT): a final component is
            // returned as it is; an inner one must be a directory to go on.
            Err(e) if e == Errno::EINVAL || (e == Errno::ENOENT && is_last) => {
                if is_last {
                    return Ok(final_at(binds, &stack, depth, &name[..comp_len]));
                }
                if depth + 1 >= MAX_DEPTH {
                    close_all(&stack, depth);
                    return Err(Errno::ENAMETOOLONG);
                }
                // SAFETY: openat on our directory descriptor with a NUL-terminated name.
                let fd = sys::check(unsafe {
                    syscall6(
                        nr::OPENAT,
                        stack[depth] as usize,
                        name.as_ptr() as usize,
                        (O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) as usize,
                        0,
                        0,
                        0,
                    )
                });
                match fd {
                    Ok(fd) => {
                        depth += 1;
                        stack[depth] = if binds { mount_switch(fd as i32) } else { fd as i32 };
                    }
                    Err(e) => {
                        close_all(&stack, depth);
                        return Err(e);
                    }
                }
            }
            Err(e) => {
                close_all(&stack, depth);
                return Err(e);
            }
        }
    }
}

// ------------------------------------------------------------------ container mounts (ADR-0023)
//
// A container's volumes and bind mounts (`LAMPARA_BINDS`: "target=source;…", targets inside
// the container's root, sources inside the session's original root). The walk enters a
// directory that is a mount target (same device and inode as the target in the container's
// root) at the mount's source instead: no path bookkeeping on the walk's small stack, and it
// holds through symlinks and `..`. Set once at the loader's start, before the guest runs.

const MAX_BINDS: usize = 16;
const BIND_PATH: usize = 512;
static BIND_N: AtomicUsize = AtomicUsize::new(0);
struct BindTable {
    target: [[u8; BIND_PATH]; MAX_BINDS],
    tlen: [usize; MAX_BINDS],
    source: [[u8; BIND_PATH]; MAX_BINDS],
    slen: [usize; MAX_BINDS],
}
struct Binds(core::cell::UnsafeCell<BindTable>);
// SAFETY: written only by set_binds, before the guest runs; read-only afterwards.
unsafe impl Sync for Binds {}
static BINDS: Binds = Binds(core::cell::UnsafeCell::new(BindTable {
    target: [[0; BIND_PATH]; MAX_BINDS],
    tlen: [0; MAX_BINDS],
    source: [[0; BIND_PATH]; MAX_BINDS],
    slen: [0; MAX_BINDS],
}));
// Each target's (device, inode) in the container's root, found on first use (inode 0: not yet).
static BIND_DEV: [AtomicU64; MAX_BINDS] = [const { AtomicU64::new(0) }; MAX_BINDS];
static BIND_INO: [AtomicU64; MAX_BINDS] = [const { AtomicU64::new(0) }; MAX_BINDS];

fn table() -> &'static BindTable {
    // SAFETY: see `Binds`.
    unsafe { &*BINDS.0.get() }
}

/// Parses `LAMPARA_BINDS`. Before the guest runs only.
pub fn set_binds(text: &[u8]) {
    // SAFETY: see `Binds`: no reader exists yet.
    let t = unsafe { &mut *BINDS.0.get() };
    let mut n = 0;
    for item in text.split(|&b| b == b';') {
        let Some(eq) = item.iter().position(|&b| b == b'=') else { continue };
        let (tg, src) = (&item[..eq], &item[eq + 1..]);
        if n == MAX_BINDS || tg.first() != Some(&b'/') || src.first() != Some(&b'/') || tg.len() >= BIND_PATH || src.len() >= BIND_PATH {
            continue;
        }
        let tg = if tg.len() > 1 && tg.last() == Some(&b'/') { &tg[..tg.len() - 1] } else { tg };
        let src = if src.len() > 1 && src.last() == Some(&b'/') { &src[..src.len() - 1] } else { src };
        t.target[n][..tg.len()].copy_from_slice(tg);
        t.tlen[n] = tg.len();
        t.source[n][..src.len()].copy_from_slice(src);
        t.slen[n] = src.len();
        n += 1;
    }
    BIND_N.store(n, Ordering::Relaxed);
}

// ------------------------------------------------------------------ the cgroup view (ADR-0023)
//
// Android gives apps no cgroups. Lampara's engine keeps the memory controller itself (each
// container's memory measured, and the container killed at its limit, as the kernel's OOM
// killer would) and writes the cgroup v2 files that show it into a directory:
// `LAMPARA_CGROUP` names it, and /sys/fs/cgroup reads from there (the system's view, or in a
// container its own cgroup, as with a cgroup namespace). Set once at the loader's start.

static CGROUP_LEN: AtomicUsize = AtomicUsize::new(0);
struct Cgroup(core::cell::UnsafeCell<[u8; 256]>);
// SAFETY: written only by set_cgroup, before the guest runs; read-only afterwards.
unsafe impl Sync for Cgroup {}
static CGROUP: Cgroup = Cgroup(core::cell::UnsafeCell::new([0; 256]));

/// Parses `LAMPARA_CGROUP` (an absolute path). Before the guest runs only.
pub fn set_cgroup(text: &[u8]) {
    let t = if text.len() > 1 && text.last() == Some(&b'/') { &text[..text.len() - 1] } else { text };
    if t.first() != Some(&b'/') || t.len() >= 256 {
        return;
    }
    // SAFETY: see `Cgroup`: no reader exists yet.
    unsafe { (&mut *CGROUP.0.get())[..t.len()].copy_from_slice(t) };
    CGROUP_LEN.store(t.len(), Ordering::Relaxed);
}

// ------------------------------------------------------------------ read-only paths (ADR-0023)
//
// `docker run --read-only` and read-only volumes (`-v x:/y:ro`): `LAMPARA_RO`, "path=ro;path=rw;…"
// (container paths). A write under a path whose longest listed prefix is `ro` is refused with
// EROFS, as a read-only mount answers; volumes and tmpfs under a read-only root stay writable.
// Without it both were accepted and ignored. Set once at the loader's start.

const MAX_RO: usize = 24;
static RO_N: AtomicUsize = AtomicUsize::new(0);
struct RoTable {
    path: [[u8; BIND_PATH]; MAX_RO],
    len: [usize; MAX_RO],
    ro: [bool; MAX_RO],
}
struct Ro(core::cell::UnsafeCell<RoTable>);
// SAFETY: written only by set_read_only, before the guest runs; read-only afterwards.
unsafe impl Sync for Ro {}
static RO: Ro = Ro(core::cell::UnsafeCell::new(RoTable { path: [[0; BIND_PATH]; MAX_RO], len: [0; MAX_RO], ro: [false; MAX_RO] }));

/// Parses `LAMPARA_RO`. Before the guest runs only.
pub fn set_read_only(text: &[u8]) {
    // SAFETY: see `Ro`: no reader exists yet.
    let t = unsafe { &mut *RO.0.get() };
    let mut n = 0;
    for item in text.split(|&b| b == b';') {
        let Some(eq) = item.iter().position(|&b| b == b'=') else { continue };
        let (p, how) = (&item[..eq], &item[eq + 1..]);
        if n == MAX_RO || p.first() != Some(&b'/') || p.len() >= BIND_PATH || (how != b"ro" && how != b"rw") {
            continue;
        }
        let p = if p.len() > 1 && p.last() == Some(&b'/') { &p[..p.len() - 1] } else { p };
        t.path[n][..p.len()].copy_from_slice(p);
        t.len[n] = p.len();
        t.ro[n] = how == b"ro";
        n += 1;
    }
    RO_N.store(n, Ordering::Relaxed);
}

pub fn read_only_active() -> bool {
    RO_N.load(Ordering::Relaxed) != 0
}

/// Whether a write at the absolute container path `p` is refused (its longest listed prefix
/// is read-only). `.` and `..` are taken out first, as the kernel's walk would.
pub fn read_only(p: &[u8]) -> bool {
    let n = RO_N.load(Ordering::Relaxed);
    if n == 0 {
        return false;
    }
    // Lexically normal form in a local buffer.
    let mut norm = [0u8; PATH_MAX];
    let mut len = 0;
    for comp in p.split(|&b| b == b'/') {
        match comp {
            b"" | b"." => {}
            b".." => {
                while len > 0 && norm[len - 1] != b'/' {
                    len -= 1;
                }
                len = len.saturating_sub(1);
            }
            c => {
                if len + 1 + c.len() > norm.len() {
                    return false;
                }
                norm[len] = b'/';
                norm[len + 1..len + 1 + c.len()].copy_from_slice(c);
                len += 1 + c.len();
            }
        }
    }
    let path: &[u8] = if len == 0 { b"/" } else { &norm[..len] };
    // SAFETY: see `Ro`.
    let t = unsafe { &*RO.0.get() };
    let mut best: Option<(usize, bool)> = None;
    for i in 0..n {
        let q = &t.path[i][..t.len[i]];
        let under = q == b"/" || path == q || (path.starts_with(q) && path.get(q.len()) == Some(&b'/'));
        if under && best.is_none_or(|(l, _)| q.len() > l) {
            best = Some((q.len(), t.ro[i]));
        }
    }
    best.is_some_and(|(_, ro)| ro)
}

/// (device, inode) of `dir/name` (`name` may be "" with AT_EMPTY_PATH in `flags`).
fn file_id(dir: i32, name: *const u8, flags: u32) -> Option<(u64, u64)> {
    let mut st = [0u8; 256];
    // SAFETY: fstatat into our buffer, with a NUL-terminated name.
    let r = unsafe { syscall6(nr::NEWFSTATAT, dir as usize, name as usize, st.as_mut_ptr() as usize, flags as usize, 0, 0) };
    if r != 0 {
        return None;
    }
    Some((u64::from_ne_bytes(st[0..8].try_into().ok()?), u64::from_ne_bytes(st[8..16].try_into().ok()?)))
}

/// The target of mount `i` as (device, inode) in the container's root, found once.
fn target_id(i: usize) -> Option<(u64, u64)> {
    let ino = BIND_INO[i].load(Ordering::Relaxed);
    if ino != 0 {
        return Some((BIND_DEV[i].load(Ordering::Relaxed), ino));
    }
    let t = table();
    let at = resolve_inner(super::config().root_fd, &t.target[i][..t.tlen[i]], true, false).ok()?;
    let id = file_id(at.dir, at.name.as_ptr(), 0);
    at.release();
    let (dev, ino) = id?;
    BIND_DEV[i].store(dev, Ordering::Relaxed);
    BIND_INO[i].store(ino, Ordering::Relaxed);
    Some((dev, ino))
}

/// The source directory of mount `i` (`O_PATH`), from the session's original root.
fn source_dir(i: usize) -> Option<i32> {
    source_open(i, O_DIRECTORY, 0)
}

/// Opens mount `i`'s source (`O_PATH | extra`), or its parent directory when `parent` > 0
/// (`parent` is then the length of the source's path up to its last '/').
fn source_open(i: usize, extra: u32, parent: usize) -> Option<i32> {
    let t = table();
    let root = super::config().origin.bytes();
    let mut host = [0u8; 1024];
    let (r, s) = (root.len(), if parent > 0 { parent } else { t.slen[i] });
    if r + s + 1 > host.len() {
        return None;
    }
    host[..r].copy_from_slice(root);
    host[r..r + s].copy_from_slice(&t.source[i][..s]);
    // SAFETY: openat on a NUL-terminated host path.
    sys::check(unsafe {
        syscall6(nr::OPENAT, AT_FDCWD as isize as usize, host.as_ptr() as usize, (O_PATH | O_CLOEXEC | extra) as usize, 0, 0, 0)
    })
    .ok()
    .map(|fd| fd as i32)
}

fn mount_of(id: (u64, u64)) -> Option<usize> {
    (0..BIND_N.load(Ordering::Relaxed)).find(|&i| target_id(i) == Some(id))
}

/// A directory just entered: the mount's source when it is a mount target (the target's
/// descriptor is closed), else itself.
fn mount_switch(fd: i32) -> i32 {
    let Some(id) = file_id(fd, b"\0".as_ptr(), AT_EMPTY_PATH) else { return fd };
    match mount_of(id).and_then(source_dir) {
        Some(src) => {
            let _ = sys::close(fd);
            src
        }
        None => fd,
    }
}

/// The walk's result for a final component: the mount's source itself when the component is a
/// mount target (`ls /data`, `chdir("/data")`), else the component in its directory.
// ------------------------------------------------------------------ the kernel's walk, checked
//
// Walking a path one component at a time (resolve_inner) keeps symlinks inside the rootfs, but
// costs an open and a close per component: a file deep in node_modules took some 25 system
// calls for each path call, and unpacking n8n's image (155,000 files) took 98 s where tar alone
// takes 12. Kernels before 5.6 have no openat2 (RESOLVE_IN_ROOT) to do it in one call; Android
// 12 phones run 5.4. So the kernel walks the parent directory itself, in one open, and the
// result is accepted only if it is still inside the rootfs: its real path (/proc/self/fd) is
// read back and must lie under the rootfs's own. An absolute symlink (resolved by the kernel
// against Android's root) or a `..` climbing out lands outside it, and the component walk
// decides instead. Relative links within the rootfs (/lib -> usr/lib) are taken as the kernel
// followed them. A last component to follow that is a symlink takes the walk too.

/// The real path of `fd` (its /proc/self/fd link), into `out`.
fn link_of(fd: i32, out: &mut [u8]) -> Option<usize> {
    let mut l = [0u8; 32];
    let p = b"/proc/self/fd/";
    l[..p.len()].copy_from_slice(p);
    let mut n = p.len();
    let mut d = [0u8; 10];
    let mut k = 0;
    let mut v = fd as u32;
    loop {
        d[k] = b'0' + (v % 10) as u8;
        k += 1;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    while k > 0 {
        k -= 1;
        l[n] = d[k];
        n += 1;
    }
    // SAFETY: readlink into the caller's buffer, at most its length - 1 bytes.
    let r = unsafe { syscall6(nr::READLINKAT, AT_FDCWD as isize as usize, l.as_ptr() as usize, out.as_mut_ptr() as usize, out.len() - 1, 0, 0) };
    if r <= 0 { None } else { Some(r as usize) }
}

// The rootfs's real path, read once per root (its device and inode; a container's chroot
// changes it).
struct RootCanon {
    dev: u64,
    ino: u64,
    len: usize,
    path: [u8; PATH_MAX],
}
struct RootCache(core::cell::UnsafeCell<RootCanon>);
// SAFETY: accessed only while ROOT_LOCK is held.
unsafe impl Sync for RootCache {}
static ROOT_CANON: RootCache = RootCache(core::cell::UnsafeCell::new(RootCanon { dev: 0, ino: 0, len: 0, path: [0; PATH_MAX] }));
static ROOT_LOCK: core::sync::atomic::AtomicBool = core::sync::atomic::AtomicBool::new(false);

/// Whether the host path `p` lies inside the rootfs `root_fd` names: the length of the
/// rootfs's own path in it (`p[len]` is the `/` after it).
fn inside_root(root_fd: i32, p: &[u8]) -> Option<usize> {
    let (dev, ino) = file_id(root_fd, b"\0".as_ptr(), AT_EMPTY_PATH)?;
    // The wait is bounded: a child forked while another thread held the lock has it held for
    // ever (spikes/regress/fork_lock.c). The path is then read without the cache.
    let mut tries = 0;
    while ROOT_LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        tries += 1;
        if tries == 1000 {
            return inside_root_uncached(root_fd, p);
        }
        core::hint::spin_loop();
    }
    // SAFETY: under ROOT_LOCK.
    let c = unsafe { &mut *ROOT_CANON.0.get() };
    if c.len == 0 || c.dev != dev || c.ino != ino {
        c.len = link_of(root_fd, &mut c.path).unwrap_or(0);
        c.dev = dev;
        c.ino = ino;
    }
    let r = under(&c.path[..c.len], p);
    ROOT_LOCK.store(false, Ordering::Release);
    r
}

#[inline(never)]
fn inside_root_uncached(root_fd: i32, p: &[u8]) -> Option<usize> {
    let mut buf = [0u8; PATH_MAX];
    let n = link_of(root_fd, &mut buf)?;
    under(&buf[..n], p)
}

/// The length of `root` when `p` lies under it.
fn under(root: &[u8], p: &[u8]) -> Option<usize> {
    let n = root.len();
    (n > 1 && p.len() > n && p.starts_with(root) && p[n] == b'/').then_some(n)
}

#[inline(never)]
fn fast_parent(root_fd: i32, path: &[u8], follow_last: bool) -> Option<At> {
    if path.first() != Some(&b'/') {
        return None;
    }
    // A trailing `/` names the same entry (the walk takes it so too) and follows a final link.
    let end = path.iter().rposition(|&b| b != b'/')? + 1;
    let follow_last = follow_last || end < path.len();
    let path = &path[..end];
    let slash = path.iter().rposition(|&b| b == b'/')?;
    let name = &path[slash + 1..];
    // The parent as the kernel walks it from the root: `.` and empty components (`./usr/`,
    // `a//b`, a relative path joined to the working directory) are skipped by the kernel too;
    // only `..` may leave a directory, so it takes the component walk.
    let parent = {
        let mut p = &path[..slash];
        while let Some((&b'/', rest)) = p.split_first() {
            p = rest;
        }
        p
    };
    if parent.is_empty() || name.is_empty() || name.len() > NAME_MAX || name == b"." || name == b".." {
        return None; // one component: the walk is one call already
    }
    // No `..`; `.` and empty components are skipped as the kernel skips them.
    if parent.split(|&b| b == b'/').any(|c| c == b"..") {
        return None;
    }
    if parent.split(|&b| b == b'/').all(|c| c.is_empty() || c == b".") {
        return None; // only `.`: the root itself is the parent
    }
    // One buffer: the relative parent for the open, then the opened directory's real path.
    let mut buf = [0u8; PATH_MAX];
    if parent.len() >= PATH_MAX {
        return None;
    }
    buf[..parent.len()].copy_from_slice(parent);
    buf[parent.len()] = 0;
    // SAFETY: openat on the root descriptor with our NUL-terminated relative path.
    let fd = unsafe { syscall6(nr::OPENAT, root_fd as usize, buf.as_ptr() as usize, (O_PATH | O_DIRECTORY | O_CLOEXEC) as usize, 0, 0, 0) };
    if fd < 0 {
        return None; // the walk gives the right error (or finds the way)
    }
    let fd = fd as i32;
    // Inside the rootfs, and not in its `proc`, `sys` or `dev` (reached by the path or by a
    // relative link), which stand for the host's: the walk switches to those.
    let ok = match link_of(fd, &mut buf) {
        Some(n) => match inside_root(root_fd, &buf[..n]) {
            Some(r) => {
                let rel = &buf[r + 1..n];
                let c = rel.iter().position(|&b| b == b'/').unwrap_or(rel.len());
                !host_tree_at_root(&rel[..c], &rel[c..])
            }
            None => false,
        },
        None => false,
    };
    if !ok {
        let _ = sys::close(fd);
        return None;
    }
    let mut z = [0u8; NAME_MAX + 1];
    z[..name.len()].copy_from_slice(name);
    if follow_last {
        let mut st = [0u8; 256];
        // SAFETY: fstatat into our buffer with a NUL-terminated name.
        let r = unsafe { syscall6(nr::NEWFSTATAT, fd as usize, z.as_ptr() as usize, st.as_mut_ptr() as usize, AT_SYMLINK_NOFOLLOW as usize, 0, 0) };
        let mode = u32::from_ne_bytes([st[STAT_MODE_OFF], st[STAT_MODE_OFF + 1], st[STAT_MODE_OFF + 2], st[STAT_MODE_OFF + 3]]);
        if r == 0 && mode & 0o170000 == 0o120000 {
            let _ = sys::close(fd);
            return None; // a link to follow: the walk resolves it inside the rootfs
        }
    }
    Some(At::here(fd, true, name))
}

/// `st_mode` in `struct stat`.
#[cfg(target_arch = "x86_64")]
const STAT_MODE_OFF: usize = 24;
#[cfg(target_arch = "aarch64")]
const STAT_MODE_OFF: usize = 16;

fn final_at(binds: bool, stack: &[i32; MAX_DEPTH], depth: usize, name: &[u8]) -> At {
    if binds && name.len() < NAME_MAX && name != b"." {
        let mut z = [0u8; NAME_MAX + 1];
        z[..name.len()].copy_from_slice(name);
        if let Some(i) = file_id(stack[depth], z.as_ptr(), AT_SYMLINK_NOFOLLOW).and_then(mount_of) {
            // A directory: itself. A file (`-v ./app.conf:/etc/app.conf`): its name in its
            // source's directory, so it may be opened, replaced or removed there.
            let at = match source_dir(i) {
                Some(src) => Some(At::here(src, true, b".")),
                None => {
                    let t = table();
                    let src = &t.source[i][..t.slen[i]];
                    let cut = src.iter().rposition(|&b| b == b'/').unwrap_or(0);
                    let base = &src[cut + 1..];
                    if base.is_empty() || base.len() > NAME_MAX {
                        None
                    } else {
                        source_open(i, O_DIRECTORY, cut.max(1)).map(|d| At::here(d, true, base))
                    }
                }
            };
            if let Some(at) = at {
                for &fd in &stack[1..=depth] {
                    let _ = sys::close(fd);
                }
                return at;
            }
        }
    }
    At::keep(stack, depth, name)
}

/// Appends a host path as the guest names it to `out`: inside a mount's source, the mount's
/// target; inside the root, its guest path (`to_guest`). False if it is neither.
pub fn push_guest(host: &[u8], out: &mut PathBuf) -> bool {
    let t = table();
    let root = super::config().origin.bytes();
    for i in 0..BIND_N.load(Ordering::Relaxed) {
        let src = &t.source[i][..t.slen[i]];
        if host.len() >= root.len() + src.len() && host.starts_with(root) && host[root.len()..].starts_with(src) {
            let rest = &host[root.len() + src.len()..];
            if rest.is_empty() || rest[0] == b'/' {
                return out.push(&t.target[i][..t.tlen[i]]).is_ok() && out.push(rest).is_ok();
            }
        }
    }
    match to_guest(super::root_path().bytes(), host) {
        Some(g) => out.push(g).is_ok(),
        None => false,
    }
}

impl At {
    /// Returns the walk's current directory with `name`, closing every directory opened
    /// below it (only the returned one stays open, and only if it is not the root).
    fn keep(stack: &[i32; MAX_DEPTH], depth: usize, name: &[u8]) -> At {
        for &fd in &stack[1..depth.max(1)] {
            let _ = sys::close(fd);
        }
        At::here(stack[depth], depth > 0, name)
    }

    /// A host path (`dir` is AT_FDCWD): where a link in the rootfs led into /proc, /dev, /sys.
    fn host(path: &[u8]) -> Result<At, Errno> {
        if path.len() > NAME_MAX {
            return Err(Errno::ENAMETOOLONG);
        }
        Ok(At::here(AT_FDCWD, false, path))
    }

    pub fn is_host(&self) -> bool {
        self.dir == AT_FDCWD
    }

    fn here(dir: i32, owned: bool, name: &[u8]) -> At {
        let mut n = [0u8; NAME_MAX + 1];
        n[..name.len()].copy_from_slice(name);
        At {
            dir,
            owned,
            name: n,
        }
    }
}

/// `/proc/self/fd/<fd>`: a path the kernel resolves to the descriptor's file.
pub fn fd_link(fd: i32, out: &mut PathBuf) -> Result<(), Errno> {
    *out = PathBuf::new();
    out.push(b"/proc/self/fd/")?;
    let mut digits = [0u8; 10];
    let mut i = digits.len();
    let mut n = fd as u32;
    loop {
        i -= 1;
        digits[i] = b'0' + (n % 10) as u8;
        n /= 10;
        if n == 0 {
            break;
        }
    }
    out.push(&digits[i..])
}

/// The host path a descriptor refers to.
pub fn fd_path(fd: i32, out: &mut PathBuf) -> Result<(), Errno> {
    let mut link = PathBuf::new();
    fd_link(fd, &mut link)?;
    *out = PathBuf::new();
    // SAFETY: readlinkat writes at most PATH_MAX - 1 bytes into `out`'s buffer.
    let len = sys::check(unsafe {
        syscall6(
            nr::READLINKAT,
            AT_FDCWD as isize as usize,
            link.as_ptr(),
            out.buf.as_mut_ptr() as usize,
            PATH_MAX - 1,
            0,
            0,
        )
    })?;
    out.len = len;
    out.buf[len] = 0;
    Ok(())
}

/// Turns a host path inside the rootfs into the guest's view of it (`<root>/a/b` -> `/a/b`).
/// Returns `None` for a host path outside the rootfs.
pub fn to_guest<'a>(root: &[u8], host: &'a [u8]) -> Option<&'a [u8]> {
    if !host.starts_with(root) {
        return None;
    }
    match host.get(root.len()) {
        None => Some(b"/"),
        Some(b'/') => Some(&host[root.len()..]),
        Some(_) => None,
    }
}
