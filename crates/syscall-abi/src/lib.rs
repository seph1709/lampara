//! Raw Linux system calls for the code that runs before, or instead of, a C library: the
//! loader and the guest runtime.
//!
//! One source of truth for syscall numbers and constants on the two architectures Lampara
//! supports (aarch64 for phones, x86_64 for the emulator and x86 devices). Everything here is
//! `no_std`, allocation-free and position-independent.
//!
//! Return convention: the kernel returns `-errno` in `-4095..=-1` on failure. The wrappers turn
//! that into [`Result<usize, Errno>`].

#![cfg_attr(not(test), no_std)]

#[cfg(not(any(target_arch = "x86_64", target_arch = "aarch64")))]
compile_error!("syscall-abi supports only x86_64 and aarch64");

#[cfg(test)]
mod abi_check;
mod arch;
pub mod consts;

pub use arch::{nr, unified};

/// A kernel error number (a positive `errno` value).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Errno(pub u32);

impl Errno {
    pub const EINTR: Errno = Errno(4);
    pub const EIO: Errno = Errno(5);
    pub const EBADF: Errno = Errno(9);
    pub const EPROTONOSUPPORT: Errno = Errno(93);
    pub const ECONNREFUSED: Errno = Errno(111);
    pub const EADDRINUSE: Errno = Errno(98);
    pub const ENOEXEC: Errno = Errno(8);
    pub const ENOMEM: Errno = Errno(12);
    pub const EINVAL: Errno = Errno(22);
    pub const ENOSYS: Errno = Errno(38);
    pub const ENOENT: Errno = Errno(2);
    pub const EFAULT: Errno = Errno(14);
    pub const EEXIST: Errno = Errno(17);
    pub const ERANGE: Errno = Errno(34);
    pub const ENAMETOOLONG: Errno = Errno(36);
    pub const EROFS: Errno = Errno(30);
    pub const E2BIG: Errno = Errno(7);
    pub const ELOOP: Errno = Errno(40);
    pub const ENOTDIR: Errno = Errno(20);
    pub const EAGAIN: Errno = Errno(11);
    pub const EOPNOTSUPP: Errno = Errno(95);
    pub const EPERM: Errno = Errno(1);
    pub const EACCES: Errno = Errno(13);
    pub const ENOTTY: Errno = Errno(25);
}

#[inline(always)]
fn result(ret: isize) -> Result<usize, Errno> {
    if (-4095..0).contains(&ret) {
        Err(Errno((-ret) as u32))
    } else {
        Ok(ret as usize)
    }
}

pub use arch::{syscall1, syscall3, syscall4, syscall6, use_trampoline, TRAMPOLINE_CODE};

/// Raw result to `Result`: public for callers that issue `syscall6` themselves.
#[inline(always)]
pub fn check(ret: isize) -> Result<usize, Errno> {
    result(ret)
}

/// `write(fd, buf, len)`.
#[inline]
pub fn write(fd: i32, buf: &[u8]) -> Result<usize, Errno> {
    // SAFETY: the kernel only reads `buf.len()` bytes from a valid slice.
    result(unsafe { syscall3(nr::WRITE, fd as usize, buf.as_ptr() as usize, buf.len()) })
}

/// Writes all of `buf`, retrying on short writes and `EINTR`. Errors are ignored by callers
/// that only report diagnostics, so this returns the first hard error.
pub fn write_all(fd: i32, mut buf: &[u8]) -> Result<(), Errno> {
    while !buf.is_empty() {
        match write(fd, buf) {
            Ok(0) => return Err(Errno::EIO),
            Ok(n) => buf = &buf[n..],
            Err(Errno::EINTR) => {}
            Err(e) => return Err(e),
        }
    }
    Ok(())
}

/// `openat(dirfd, path, flags, mode)`. `path` must be NUL-terminated.
#[inline]
pub fn openat(dirfd: i32, path: &core::ffi::CStr, flags: u32, mode: u32) -> Result<i32, Errno> {
    // SAFETY: `path` is a valid NUL-terminated string for the duration of the call.
    result(unsafe {
        syscall4(
            nr::OPENAT,
            dirfd as isize as usize,
            path.as_ptr() as usize,
            flags as usize,
            mode as usize,
        )
    })
    .map(|fd| fd as i32)
}

/// `struct open_how` for `openat2`.
#[repr(C)]
#[derive(Debug, Default)]
pub struct OpenHow {
    pub flags: u64,
    pub mode: u64,
    pub resolve: u64,
}

/// `openat2(dirfd, path, how)` (Linux 5.6+). `ENOSYS` on older kernels.
#[inline]
pub fn openat2(dirfd: i32, path: &core::ffi::CStr, how: &OpenHow) -> Result<i32, Errno> {
    // SAFETY: `path` and `how` are valid for the duration of the call; the kernel reads
    // exactly `size_of::<OpenHow>()` bytes of `how`.
    result(unsafe {
        syscall4(
            nr::OPENAT2,
            dirfd as isize as usize,
            path.as_ptr() as usize,
            how as *const OpenHow as usize,
            core::mem::size_of::<OpenHow>(),
        )
    })
    .map(|fd| fd as i32)
}

/// `close(fd)`.
#[inline]
pub fn close(fd: i32) -> Result<(), Errno> {
    // SAFETY: closing a descriptor has no memory-safety requirements.
    result(unsafe { syscall1(nr::CLOSE, fd as usize) }).map(|_| ())
}

/// `pread64(fd, buf, offset)`: reads into `buf` without moving the file position.
#[inline]
pub fn pread(fd: i32, buf: &mut [u8], offset: u64) -> Result<usize, Errno> {
    // SAFETY: the kernel writes at most `buf.len()` bytes into a valid, exclusive slice.
    result(unsafe {
        syscall4(
            nr::PREAD64,
            fd as usize,
            buf.as_mut_ptr() as usize,
            buf.len(),
            offset as usize,
        )
    })
}

/// Fills `buf` completely from `offset`, retrying short reads; `ENOEXEC` on early end of file.
pub fn pread_exact(fd: i32, mut buf: &mut [u8], mut offset: u64) -> Result<(), Errno> {
    while !buf.is_empty() {
        match pread(fd, buf, offset) {
            Ok(0) => return Err(Errno::ENOEXEC),
            Ok(n) => {
                buf = &mut buf[n..];
                offset += n as u64;
            }
            Err(Errno::EINTR) => {}
            Err(e) => return Err(e),
        }
    }
    Ok(())
}

/// `mmap(addr, len, prot, flags, fd, offset)`.
///
/// # Safety
/// With `MAP_FIXED` this replaces whatever was mapped at `addr`; the caller must own that range.
#[inline]
pub unsafe fn mmap(
    addr: usize,
    len: usize,
    prot: u32,
    flags: u32,
    fd: i32,
    offset: u64,
) -> Result<usize, Errno> {
    // SAFETY: forwarded to the caller's contract above.
    result(unsafe {
        syscall6(
            nr::MMAP,
            addr,
            len,
            prot as usize,
            flags as usize,
            fd as isize as usize,
            offset as usize,
        )
    })
}

/// `mprotect(addr, len, prot)`.
///
/// # Safety
/// Removing access from memory that live references point into is undefined behaviour.
#[inline]
pub unsafe fn mprotect(addr: usize, len: usize, prot: u32) -> Result<(), Errno> {
    // SAFETY: forwarded to the caller's contract above.
    result(unsafe { syscall3(nr::MPROTECT, addr, len, prot as usize) }).map(|_| ())
}

/// `exit_group(code)`: ends every thread of the process.
#[inline]
pub fn exit_group(code: i32) -> ! {
    // SAFETY: exit_group never returns and touches no user memory.
    unsafe {
        syscall1(nr::EXIT_GROUP, code as usize);
    }
    // The kernel never returns from exit_group; this only satisfies the type checker.
    #[allow(clippy::empty_loop)]
    loop {}
}
