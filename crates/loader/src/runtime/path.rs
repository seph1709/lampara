//! Fixed-size, NUL-terminated paths (no allocation, safe in a signal handler) and the rules
//! that decide where a guest path points.

use core::ffi::CStr;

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
const HOST_TREES: [&[u8]; 3] = [b"/proc", b"/dev", b"/sys"];

pub fn place(path: &[u8]) -> Place {
    if path.first() != Some(&b'/') {
        return Place::Relative;
    }
    for tree in HOST_TREES {
        if path.starts_with(tree) && matches!(path.get(tree.len()), None | Some(b'/')) {
            return Place::Host;
        }
    }
    Place::Root
}

/// Opens `path` inside the rootfs, with `..` and absolute symlinks confined to it.
pub fn open_in_root(root_fd: i32, path: &CStr, flags: u32, mode: u32) -> Result<i32, Errno> {
    let creates = flags & O_CREAT != 0 || flags & O_TMPFILE_BASE != 0;
    let how = sys::OpenHow {
        flags: flags as u64,
        // openat2 rejects a mode without O_CREAT/O_TMPFILE; glibc may pass leftovers.
        mode: if creates { (mode & 0o7777) as u64 } else { 0 },
        resolve: RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS,
    };
    sys::openat2(root_fd, path, &how)
}

/// The host path a descriptor refers to (`/proc/self/fd/N`).
pub fn fd_path(fd: i32, out: &mut PathBuf) -> Result<(), Errno> {
    let mut link = PathBuf::new();
    link.push(b"/proc/self/fd/")?;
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
    link.push(&digits[i..])?;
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
