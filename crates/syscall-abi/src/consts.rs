//! Constants for both supported architectures. Values that differ between x86_64 and
//! aarch64 (such as `O_DIRECTORY`) come from `arch.rs`.

pub const AT_FDCWD: i32 = -100;

pub const O_RDONLY: u32 = 0;
pub const O_CLOEXEC: u32 = 0o2_000_000;
pub const O_PATH: u32 = 0o10_000_000;
pub use crate::arch::oflags::{O_DIRECTORY, O_NOFOLLOW};
pub const O_CREAT: u32 = 0o100;
/// `O_TMPFILE` without its `O_DIRECTORY` part (the full flag is this | `O_DIRECTORY`).
pub const O_TMPFILE_BASE: u32 = 0o20_000_000;

pub const AT_SYMLINK_NOFOLLOW: u32 = 0x100;
pub const AT_EMPTY_PATH: u32 = 0x1000;
pub const AT_REMOVEDIR: u32 = 0x200;
pub const AT_SYMLINK_FOLLOW: u32 = 0x400;
pub const O_WRONLY: u32 = 1;
pub const O_RDWR: u32 = 2;
pub const O_EXCL: u32 = 0o200;
pub const O_TRUNC: u32 = 0o1000;
pub const O_ACCMODE: u32 = 3;

pub const F_DUPFD_CLOEXEC: u32 = 1030;

/// `openat2` resolve flags (`<linux/openat2.h>`).
pub const RESOLVE_NO_MAGICLINKS: u64 = 0x02;
/// Treat the directory fd as the root: `..` and absolute symlinks stay inside it.
pub const RESOLVE_IN_ROOT: u64 = 0x10;

pub const PROT_NONE: u32 = 0;
pub const PROT_READ: u32 = 1;
pub const PROT_WRITE: u32 = 2;
pub const PROT_EXEC: u32 = 4;

pub const MAP_PRIVATE: u32 = 0x02;
pub const MAP_FIXED: u32 = 0x10;
pub const MAP_ANONYMOUS: u32 = 0x20;
/// Like `MAP_FIXED` but fails with `EEXIST` instead of replacing an existing mapping (4.17+).
pub const MAP_FIXED_NOREPLACE: u32 = 0x10_0000;

/// Auxiliary vector keys (`<elf.h>`), the ones the loader reads or rewrites.
pub mod auxv {
    pub const AT_NULL: usize = 0;
    pub const AT_PHDR: usize = 3;
    pub const AT_PHENT: usize = 4;
    pub const AT_PHNUM: usize = 5;
    pub const AT_PAGESZ: usize = 6;
    pub const AT_BASE: usize = 7;
    pub const AT_ENTRY: usize = 9;
    pub const AT_EXECFN: usize = 31;
}
