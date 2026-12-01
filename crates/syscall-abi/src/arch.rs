//! Per-architecture syscall instruction, numbers and the few flag values that differ.
//! Everything architecture-specific in the raw syscall layer lives in this one file.

use core::arch::asm;
use core::sync::atomic::{AtomicUsize, Ordering};

/// Open flags whose values differ between architectures.
#[cfg(target_arch = "x86_64")]
pub mod oflags {
    pub const O_DIRECTORY: u32 = 0o200_000;
    pub const O_NOFOLLOW: u32 = 0o400_000;
}
#[cfg(target_arch = "aarch64")]
pub mod oflags {
    pub const O_DIRECTORY: u32 = 0o40_000;
    pub const O_NOFOLLOW: u32 = 0o100_000;
}

#[cfg(target_arch = "x86_64")]
pub mod nr {
    //! x86_64 syscall numbers (`arch/x86/entry/syscalls/syscall_64.tbl`).
    pub const READ: usize = 0;
    pub const WRITE: usize = 1;
    pub const OPEN: usize = 2;
    pub const CLOSE: usize = 3;
    pub const DUP2: usize = 33;
    pub const FSTAT: usize = 5;
    pub const SOCKET: usize = 41;
    pub const GETTID: usize = 186;
    pub const SIGALTSTACK: usize = 131;
    pub const SENDTO: usize = 44;
    pub const RECVFROM: usize = 45;
    pub const SENDMSG: usize = 46;
    pub const RECVMSG: usize = 47;
    pub const IOCTL: usize = 16;
    pub const GETSOCKNAME: usize = 51;
    pub const GETDENTS64: usize = 217;
    pub const GETSOCKOPT: usize = 55;
    pub const DUP3: usize = 292;
    pub const PRLIMIT64: usize = 302;
    pub const PPOLL: usize = 271;
    pub const PSELECT6: usize = 270;
    pub const EPOLL_PWAIT: usize = 281;
    pub const RT_SIGSUSPEND: usize = 130;
    pub const STAT: usize = 4;
    pub const LSTAT: usize = 6;
    pub const MMAP: usize = 9;
    pub const MPROTECT: usize = 10;
    pub const MUNMAP: usize = 11;
    pub const RT_SIGACTION: usize = 13;
    pub const RT_SIGPROCMASK: usize = 14;
    pub const RT_SIGRETURN: usize = 15;
    pub const PREAD64: usize = 17;
    pub const ACCESS: usize = 21;
    pub const EXECVE: usize = 59;
    pub const EXIT: usize = 60;
    pub const FCNTL: usize = 72;
    pub const TRUNCATE: usize = 76;
    pub const GETCWD: usize = 79;
    pub const CHDIR: usize = 80;
    pub const FCHDIR: usize = 81;
    pub const RENAME: usize = 82;
    pub const MKDIR: usize = 83;
    pub const RMDIR: usize = 84;
    pub const CREAT: usize = 85;
    pub const LINK: usize = 86;
    pub const UNLINK: usize = 87;
    pub const SYMLINK: usize = 88;
    pub const READLINK: usize = 89;
    pub const CHMOD: usize = 90;
    pub const CHOWN: usize = 92;
    pub const LCHOWN: usize = 94;
    pub const MKNOD: usize = 133;
    pub const PRCTL: usize = 157;
    pub const EXIT_GROUP: usize = 231;
    pub const OPENAT: usize = 257;
    pub const MKDIRAT: usize = 258;
    pub const MKNODAT: usize = 259;
    pub const FCHOWNAT: usize = 260;
    pub const NEWFSTATAT: usize = 262;
    pub const UNLINKAT: usize = 263;
    pub const RENAMEAT: usize = 264;
    pub const LINKAT: usize = 265;
    pub const SYMLINKAT: usize = 266;
    pub const READLINKAT: usize = 267;
    pub const FCHMODAT: usize = 268;
    pub const FACCESSAT: usize = 269;
    pub const UTIMENSAT: usize = 280;
    pub const RENAMEAT2: usize = 316;
    pub const SECCOMP: usize = 317;
    pub const STATX: usize = 332;
    pub const OPENAT2: usize = 437;
    pub const FACCESSAT2: usize = 439;
    pub const FCHMODAT2: usize = 452;
    pub const FCHOWN: usize = 93;
    pub const LSEEK: usize = 8;
    pub const GETPID: usize = 39;
    pub const UNAME: usize = 63;
    pub const SYSINFO: usize = 99;
    pub const SCHED_GETAFFINITY: usize = 204;
    pub const CLOCK_GETTIME: usize = 228;
    pub const CONNECT: usize = 42;
    pub const BIND: usize = 49;
    pub const UTIME: usize = 132;
    pub const USELIB: usize = 134;
    pub const PIVOT_ROOT: usize = 155;
    pub const CHROOT: usize = 161;
    pub const ACCT: usize = 163;
    pub const MOUNT: usize = 165;
    pub const UMOUNT2: usize = 166;
    pub const SWAPON: usize = 167;
    pub const SWAPOFF: usize = 168;
    pub const QUOTACTL: usize = 179;
    pub const UTIMES: usize = 235;
    pub const FUTIMESAT: usize = 261;
    pub const FANOTIFY_MARK: usize = 301;
    pub const NAME_TO_HANDLE_AT: usize = 303;
    pub const EXECVEAT: usize = 322;
    pub const STATFS: usize = 137;
    pub const FSTATFS: usize = 138;
    pub const SETXATTR: usize = 188;
    pub const LSETXATTR: usize = 189;
    pub const FSETXATTR: usize = 190;
    pub const CAPGET: usize = 125;
    pub const SETSOCKOPT: usize = 54;
    pub const CAPSET: usize = 126;
    pub const GETXATTR: usize = 191;
    pub const LGETXATTR: usize = 192;
    pub const LISTXATTR: usize = 194;
    pub const LLISTXATTR: usize = 195;
    pub const REMOVEXATTR: usize = 197;
    pub const LREMOVEXATTR: usize = 198;
    pub const INOTIFY_ADD_WATCH: usize = 254;
    pub const SENDFILE: usize = 40;
    pub const FCHMOD: usize = 91;
    pub const FTRUNCATE: usize = 77;
    pub const GETUID: usize = 102;
    pub const GETGID: usize = 104;
    pub const SETUID: usize = 105;
    pub const SETGID: usize = 106;
    pub const GETEUID: usize = 107;
    pub const GETEGID: usize = 108;
    pub const SETREUID: usize = 113;
    pub const SETREGID: usize = 114;
    pub const GETGROUPS: usize = 115;
    pub const SETGROUPS: usize = 116;
    pub const SETRESUID: usize = 117;
    pub const GETRESUID: usize = 118;
    pub const SETRESGID: usize = 119;
    pub const GETRESGID: usize = 120;
    pub const SETFSUID: usize = 122;
    pub const SETFSGID: usize = 123;
}

#[cfg(target_arch = "aarch64")]
pub mod nr {
    //! aarch64 syscall numbers (the generic table, `include/uapi/asm-generic/unistd.h`).
    pub const GETCWD: usize = 17;
    pub const FCNTL: usize = 25;
    pub const MKNODAT: usize = 33;
    pub const MKDIRAT: usize = 34;
    pub const UNLINKAT: usize = 35;
    pub const SYMLINKAT: usize = 36;
    pub const LINKAT: usize = 37;
    pub const RENAMEAT: usize = 38;
    pub const TRUNCATE: usize = 45;
    pub const FACCESSAT: usize = 48;
    pub const CHDIR: usize = 49;
    pub const FCHDIR: usize = 50;
    pub const FCHMODAT: usize = 53;
    pub const FCHOWNAT: usize = 54;
    pub const OPENAT: usize = 56;
    pub const CLOSE: usize = 57;
    pub const DUP3: usize = 24;
    pub const FSTAT: usize = 80;
    pub const SOCKET: usize = 198;
    pub const GETTID: usize = 178;
    pub const SIGALTSTACK: usize = 132;
    pub const SENDTO: usize = 206;
    pub const RECVFROM: usize = 207;
    pub const SENDMSG: usize = 211;
    pub const RECVMSG: usize = 212;
    pub const IOCTL: usize = 29;
    pub const GETSOCKNAME: usize = 204;
    pub const GETDENTS64: usize = 61;
    pub const GETSOCKOPT: usize = 209;
    pub const PRLIMIT64: usize = 261;
    pub const PPOLL: usize = 73;
    pub const PSELECT6: usize = 72;
    pub const EPOLL_PWAIT: usize = 22;
    pub const RT_SIGSUSPEND: usize = 133;
    pub const READ: usize = 63;
    pub const WRITE: usize = 64;
    pub const PREAD64: usize = 67;
    pub const READLINKAT: usize = 78;
    pub const NEWFSTATAT: usize = 79;
    pub const UTIMENSAT: usize = 88;
    pub const EXIT: usize = 93;
    pub const EXIT_GROUP: usize = 94;
    pub const RT_SIGACTION: usize = 134;
    pub const RT_SIGPROCMASK: usize = 135;
    pub const RT_SIGRETURN: usize = 139;
    pub const PRCTL: usize = 167;
    pub const MUNMAP: usize = 215;
    pub const EXECVE: usize = 221;
    pub const MMAP: usize = 222;
    pub const MPROTECT: usize = 226;
    pub const RENAMEAT2: usize = 276;
    pub const SECCOMP: usize = 277;
    pub const STATX: usize = 291;
    pub const OPENAT2: usize = 437;
    pub const FACCESSAT2: usize = 439;
    pub const FCHMODAT2: usize = 452;
    pub const FCHOWN: usize = 55;
    pub const LSEEK: usize = 62;
    pub const CLOCK_GETTIME: usize = 113;
    pub const SCHED_GETAFFINITY: usize = 123;
    pub const UNAME: usize = 160;
    pub const GETPID: usize = 172;
    pub const SYSINFO: usize = 179;
    pub const UMOUNT2: usize = 39;
    pub const MOUNT: usize = 40;
    pub const PIVOT_ROOT: usize = 41;
    pub const CHROOT: usize = 51;
    pub const QUOTACTL: usize = 60;
    pub const ACCT: usize = 89;
    pub const BIND: usize = 200;
    pub const CONNECT: usize = 203;
    pub const SWAPON: usize = 224;
    pub const SWAPOFF: usize = 225;
    pub const FANOTIFY_MARK: usize = 263;
    pub const NAME_TO_HANDLE_AT: usize = 264;
    pub const EXECVEAT: usize = 281;
    pub const STATFS: usize = 43;
    pub const FSTATFS: usize = 44;
    pub const SETXATTR: usize = 5;
    pub const LSETXATTR: usize = 6;
    pub const FSETXATTR: usize = 7;
    pub const CAPGET: usize = 90;
    pub const SETSOCKOPT: usize = 208;
    pub const CAPSET: usize = 91;
    pub const GETXATTR: usize = 8;
    pub const LGETXATTR: usize = 9;
    pub const LISTXATTR: usize = 11;
    pub const LLISTXATTR: usize = 12;
    pub const REMOVEXATTR: usize = 14;
    pub const LREMOVEXATTR: usize = 15;
    pub const INOTIFY_ADD_WATCH: usize = 27;
    pub const SENDFILE: usize = 71;
    pub const FCHMOD: usize = 52;
    pub const FTRUNCATE: usize = 46;
    pub const SETREGID: usize = 143;
    pub const SETGID: usize = 144;
    pub const SETREUID: usize = 145;
    pub const SETUID: usize = 146;
    pub const SETRESUID: usize = 147;
    pub const GETRESUID: usize = 148;
    pub const SETRESGID: usize = 149;
    pub const GETRESGID: usize = 150;
    pub const SETFSUID: usize = 151;
    pub const SETFSGID: usize = 152;
    pub const GETGROUPS: usize = 158;
    pub const SETGROUPS: usize = 159;
    pub const GETUID: usize = 174;
    pub const GETEUID: usize = 175;
    pub const GETGID: usize = 176;
    pub const GETEGID: usize = 177;
}

/// Syscalls numbered in the unified table (Linux 5.1+): the same number on every architecture.
pub mod unified {
    pub const IO_URING_SETUP: usize = 425;
    pub const CLONE3: usize = 435;
    pub const CLOSE_RANGE: usize = 436;
    pub const EPOLL_PWAIT2: usize = 441;
    pub const OPEN_TREE: usize = 428;
    pub const MOVE_MOUNT: usize = 429;
    pub const FSCONFIG: usize = 431;
    pub const MOUNT_SETATTR: usize = 442;
    pub const SETXATTRAT: usize = 463;
    pub const GETXATTRAT: usize = 464;
    pub const LISTXATTRAT: usize = 465;
    pub const REMOVEXATTRAT: usize = 466;
    pub const OPEN_TREE_ATTR: usize = 467;
    pub const FILE_GETATTR: usize = 468;
    pub const FILE_SETATTR: usize = 469;
}

/// Address of the session's syscall trampoline (`syscall; ret`), or 0 before it exists.
///
/// Once a seccomp filter traps path syscalls, the runtime's own path syscalls must come from
/// the one address the filter allows. Every syscall in this crate checks this value; the cost
/// is one load and a predictable branch.
static TRAMPOLINE: AtomicUsize = AtomicUsize::new(0);

/// Routes every later syscall from this crate through the trampoline at `addr`.
///
/// # Safety
/// `addr` must point at mapped, executable `syscall; ret` (x86_64) or `svc 0; ret` (aarch64).
pub unsafe fn use_trampoline(addr: usize) {
    TRAMPOLINE.store(addr, Ordering::Relaxed);
}

/// The machine code of a trampoline: the syscall instruction followed by a return.
#[cfg(target_arch = "x86_64")]
pub const TRAMPOLINE_CODE: &[u8] = &[0x0f, 0x05, 0xc3]; // syscall; ret
#[cfg(target_arch = "aarch64")]
pub const TRAMPOLINE_CODE: &[u8] = &[0x01, 0x00, 0x00, 0xd4, 0xc0, 0x03, 0x5f, 0xd6]; // svc #0; ret

/// One-argument syscall.
///
/// # Safety
/// The arguments must be valid for the syscall `n`.
#[inline(always)]
pub unsafe fn syscall1(n: usize, a1: usize) -> isize {
    // SAFETY: contract forwarded to `syscall6`.
    unsafe { syscall6(n, a1, 0, 0, 0, 0, 0) }
}

/// Three-argument syscall.
///
/// # Safety
/// The arguments must be valid for the syscall `n`.
#[inline(always)]
pub unsafe fn syscall3(n: usize, a1: usize, a2: usize, a3: usize) -> isize {
    // SAFETY: contract forwarded to `syscall6`.
    unsafe { syscall6(n, a1, a2, a3, 0, 0, 0) }
}

/// Four-argument syscall.
///
/// # Safety
/// The arguments must be valid for the syscall `n`.
#[inline(always)]
pub unsafe fn syscall4(n: usize, a1: usize, a2: usize, a3: usize, a4: usize) -> isize {
    // SAFETY: contract forwarded to `syscall6`.
    unsafe { syscall6(n, a1, a2, a3, a4, 0, 0) }
}

/// Six-argument syscall: the single place that issues syscalls, directly or through the
/// trampoline once one is set.
///
/// # Safety
/// The arguments must be valid for the syscall `n`; pointers must satisfy its contract.
#[cfg(target_arch = "x86_64")]
#[inline(always)]
pub unsafe fn syscall6(
    n: usize,
    a1: usize,
    a2: usize,
    a3: usize,
    a4: usize,
    a5: usize,
    a6: usize,
) -> isize {
    let ret: isize;
    let t = TRAMPOLINE.load(Ordering::Relaxed);
    // SAFETY: the x86_64 syscall ABI: number in rax, arguments in rdi rsi rdx r10 r8 r9,
    // result in rax; the kernel clobbers rcx and r11. The trampoline is `syscall; ret`, so a
    // call to it behaves the same apart from the return address it pushes.
    unsafe {
        if t == 0 {
            asm!(
                "syscall",
                inlateout("rax") n as isize => ret,
                in("rdi") a1, in("rsi") a2, in("rdx") a3, in("r10") a4, in("r8") a5, in("r9") a6,
                lateout("rcx") _, lateout("r11") _,
                options(nostack, preserves_flags)
            );
        } else {
            asm!(
                "call {t}",
                t = in(reg) t,
                inlateout("rax") n as isize => ret,
                in("rdi") a1, in("rsi") a2, in("rdx") a3, in("r10") a4, in("r8") a5, in("r9") a6,
                lateout("rcx") _, lateout("r11") _,
            );
        }
    }
    ret
}

/// Six-argument syscall: the single place that issues syscalls, directly or through the
/// trampoline once one is set.
///
/// # Safety
/// The arguments must be valid for the syscall `n`; pointers must satisfy its contract.
#[cfg(target_arch = "aarch64")]
#[inline(always)]
pub unsafe fn syscall6(
    n: usize,
    a1: usize,
    a2: usize,
    a3: usize,
    a4: usize,
    a5: usize,
    a6: usize,
) -> isize {
    let ret: isize;
    let t = TRAMPOLINE.load(Ordering::Relaxed);
    // SAFETY: the aarch64 syscall ABI: number in x8, arguments in x0..x5, result in x0. The
    // trampoline is `svc 0; ret`; the branch-and-link clobbers x30.
    unsafe {
        if t == 0 {
            asm!(
                "svc 0",
                in("x8") n,
                inlateout("x0") a1 as isize => ret,
                in("x1") a2, in("x2") a3, in("x3") a4, in("x4") a5, in("x5") a6,
                options(nostack, preserves_flags)
            );
        } else {
            asm!(
                "blr {t}",
                t = in(reg) t,
                in("x8") n,
                inlateout("x0") a1 as isize => ret,
                in("x1") a2, in("x2") a3, in("x3") a4, in("x4") a5, in("x5") a6,
                lateout("x30") _,
            );
        }
    }
    ret
}
