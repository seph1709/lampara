//! Fixed-size, NUL-terminated paths (no allocation, safe in a signal handler) and the rules
//! that decide where a guest path points.

use core::ffi::CStr;
use core::sync::atomic::{AtomicU8, Ordering};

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
                return Ok(p);
            }
            if p.len + 1 >= PATH_MAX {
                return Err(Errno::ENAMETOOLONG);
            }
            p.buf[p.len] = b;
            p.len += 1;
        }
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
const HOST_TREES: [&[u8]; 5] = [b"/proc", b"/dev", b"/sys", b"/storage", b"/sdcard"];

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
    OPENAT2.load(Ordering::Relaxed) == 1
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
    if OPENAT2.load(Ordering::Relaxed) == 1 {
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
            return Ok(At::keep(&stack, depth, &name[..comp_len]));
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
                    stack[depth] = fd as i32;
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
                    return Ok(At::keep(&stack, depth, &name[..comp_len]));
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
                        stack[depth] = fd as i32;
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
