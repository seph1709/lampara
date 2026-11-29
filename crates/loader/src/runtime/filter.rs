//! The seccomp filter. Its shape keeps ordinary syscalls free (ADR-0004):
//!
//! 1. wrong architecture: kill (a guest can't switch syscall ABI to slip past the list);
//! 2. syscall number not in the trapped list: allow. This decision depends only on the
//!    number, so the kernel caches it and never runs the filter for these calls again;
//! 3. trapped number from the session's trampoline page: allow (the runtime's own calls);
//! 4. otherwise: `SECCOMP_RET_TRAP` tagged with `TRAP_MARK`, which raises `SIGSYS` in the
//!    calling thread.

use syscall_abi::{nr, syscall6, unified, Errno};

use super::arch::AUDIT_ARCH;

#[repr(C)]
#[derive(Clone, Copy)]
struct Insn {
    code: u16,
    jt: u8,
    jf: u8,
    k: u32,
}

#[repr(C)]
struct Prog {
    len: u16,
    filter: *const Insn,
}

const LD_W_ABS: u16 = 0x20;
const JEQ_K: u16 = 0x15;
const AND_K: u16 = 0x54;
const RET_K: u16 = 0x06;

const RET_ALLOW: u32 = 0x7fff_0000;
const RET_TRAP: u32 = 0x0003_0000;
/// Data carried by our traps (`si_errno` in the handler). Android's own app filter traps
/// with data 0, so the handler can tell the two apart.
pub const TRAP_MARK: u32 = 0x4c4d; // "LM"
const RET_KILL_PROCESS: u32 = 0x8000_0000;

// struct seccomp_data offsets
const OFF_NR: u32 = 0;
const OFF_ARCH: u32 = 4;
const OFF_IP_LO: u32 = 8;
const OFF_IP_HI: u32 = 12;

const fn stmt(code: u16, k: u32) -> Insn {
    Insn {
        code,
        jt: 0,
        jf: 0,
        k,
    }
}
const fn jump(code: u16, k: u32, jt: u8, jf: u8) -> Insn {
    Insn { code, jt, jf, k }
}

/// Every syscall the runtime handles. Kept in one place so the filter and the handler cannot
/// disagree (the handler passes through anything it does not rewrite).
#[cfg(target_arch = "x86_64")]
pub const TRAPPED: &[usize] = &[
    nr::OPEN,
    nr::OPENAT,
    nr::OPENAT2,
    nr::CREAT,
    nr::STAT,
    nr::LSTAT,
    nr::NEWFSTATAT,
    nr::STATX,
    nr::ACCESS,
    nr::FACCESSAT,
    nr::FACCESSAT2,
    nr::READLINK,
    nr::READLINKAT,
    nr::EXECVE,
    nr::CHDIR,
    nr::GETCWD,
    nr::RT_SIGACTION,
    nr::RT_SIGPROCMASK,
    nr::MKDIR,
    nr::RMDIR,
    nr::UNLINK,
    nr::CHMOD,
    nr::CHOWN,
    nr::LCHOWN,
    nr::TRUNCATE,
    nr::MKNOD,
    nr::LINK,
    nr::SYMLINK,
    nr::RENAME,
    nr::MKDIRAT,
    nr::MKNODAT,
    nr::FCHOWNAT,
    nr::UNLINKAT,
    nr::RENAMEAT,
    nr::RENAMEAT2,
    nr::LINKAT,
    nr::SYMLINKAT,
    nr::FCHMODAT,
    nr::FCHMODAT2,
    nr::UTIMENSAT,
    nr::UTIME,
    nr::UTIMES,
    nr::FUTIMESAT,
    nr::USELIB,
];

#[cfg(target_arch = "aarch64")]
pub const TRAPPED: &[usize] = &[
    nr::OPENAT,
    nr::OPENAT2,
    nr::NEWFSTATAT,
    nr::STATX,
    nr::FACCESSAT,
    nr::FACCESSAT2,
    nr::READLINKAT,
    nr::EXECVE,
    nr::CHDIR,
    nr::GETCWD,
    nr::RT_SIGACTION,
    nr::RT_SIGPROCMASK,
    nr::TRUNCATE,
    nr::MKDIRAT,
    nr::MKNODAT,
    nr::FCHOWNAT,
    nr::UNLINKAT,
    nr::RENAMEAT,
    nr::RENAMEAT2,
    nr::LINKAT,
    nr::SYMLINKAT,
    nr::FCHMODAT,
    nr::FCHMODAT2,
    nr::UTIMENSAT,
];

/// Trapped on both architectures (same names; numbers from `nr`): path calls that need no
/// per-architecture handling, then ownership and identity (answered by `identity.rs`).
pub const TRAPPED_COMMON: &[usize] = &[
    unified::CLOSE_RANGE,
    // io_uring's file operations bypass system calls, so no path in them is translated:
    // refused as by a kernel without it (handler), and its users fall back to syscalls.
    unified::IO_URING_SETUP,
    unified::CLONE3,
    // Ownership as the guest's identity sees it (identity::view_owner); the path forms
    // (newfstatat, statx) are trapped above.
    nr::FSTAT,
    nr::EXECVEAT,
    nr::BIND,
    nr::CONNECT,
    nr::CHROOT,
    nr::MOUNT,
    nr::UMOUNT2,
    nr::PIVOT_ROOT,
    nr::SWAPON,
    nr::SWAPOFF,
    nr::ACCT,
    nr::QUOTACTL,
    nr::FANOTIFY_MARK,
    nr::NAME_TO_HANDLE_AT,
    unified::OPEN_TREE,
    unified::MOVE_MOUNT,
    unified::FSCONFIG,
    unified::MOUNT_SETATTR,
    unified::SETXATTRAT,
    unified::GETXATTRAT,
    unified::LISTXATTRAT,
    unified::REMOVEXATTRAT,
    unified::OPEN_TREE_ATTR,
    unified::FILE_GETATTR,
    unified::FILE_SETATTR,
    nr::STATFS,
    nr::SETXATTR,
    nr::LSETXATTR,
    nr::GETXATTR,
    nr::LGETXATTR,
    nr::LISTXATTR,
    nr::LLISTXATTR,
    nr::REMOVEXATTR,
    nr::LREMOVEXATTR,
    nr::INOTIFY_ADD_WATCH,
    nr::FCHOWN,
    nr::GETUID,
    nr::GETEUID,
    nr::GETGID,
    nr::GETEGID,
    nr::GETRESUID,
    nr::GETRESGID,
    nr::SETUID,
    nr::SETGID,
    nr::SETREUID,
    nr::SETREGID,
    nr::SETRESUID,
    nr::SETRESGID,
    nr::SETFSUID,
    nr::SETFSGID,
    nr::GETGROUPS,
    nr::SETGROUPS,
];

/// Trapped only when an argument matches (compared on its low 32 bits, as the kernel reads
/// ints), so the call stays free otherwise.
#[derive(Clone, Copy)]
enum Cond {
    /// The argument is the runtime's root directory fd: the guest may close or replace any
    /// descriptor except that one (ADR-0011).
    IsRootFd(u32),
    /// The argument equals a constant.
    Eq(u32, u32),
    /// The argument is in [lo, hi).
    Range(u32, u32, u32),
}

impl Cond {
    fn len(self) -> usize {
        match self {
            Cond::Range(..) => 4,
            _ => 3,
        }
    }
}

/// Descriptors of emulated netlink route sockets (netlink.rs): their sends and receives trap.
pub const NETLINK_FD_LO: u32 = 800;
pub const NETLINK_FD_HI: u32 = 816;

/// Descriptors of a process's own fd directory (/proc/self/fd): their getdents64 traps, so the
/// runtime's descriptors are left out of the listing (handler.rs, fd_dir).
pub const FD_DIR_LO: u32 = 816;
pub const FD_DIR_HI: u32 = 824;

const AF_NETLINK: u32 = 16;
const SO_PEERCRED: u32 = 17;
const MAX_CONDITIONAL: usize = 16;

#[cfg(target_arch = "x86_64")]
const CONDITIONAL: &[(usize, Cond)] = &[
    (nr::CLOSE, Cond::IsRootFd(0)),
    (nr::DUP2, Cond::IsRootFd(1)),
    (nr::DUP3, Cond::IsRootFd(1)),
    // Netlink sockets: the audit family is answered as a kernel without audit (handler).
    (nr::SOCKET, Cond::Eq(0, AF_NETLINK)),
    // A Unix socket peer's credentials: shown with the guest's identity (handler).
    (nr::GETSOCKOPT, Cond::Eq(2, SO_PEERCRED)),
    // Emulated netlink route sockets (Android 11+ refuses parts of netlink to apps).
    (nr::SENDTO, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::SENDMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVFROM, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::WRITE, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::READ, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    // Listing /proc/self/fd: the runtime's own descriptors are hidden.
    (nr::GETDENTS64, Cond::Range(0, FD_DIR_LO, FD_DIR_HI)),
];
#[cfg(target_arch = "aarch64")]
const CONDITIONAL: &[(usize, Cond)] = &[
    (nr::CLOSE, Cond::IsRootFd(0)),
    (nr::DUP3, Cond::IsRootFd(1)),
    (nr::SOCKET, Cond::Eq(0, AF_NETLINK)),
    (nr::GETSOCKOPT, Cond::Eq(2, SO_PEERCRED)),
    (nr::SENDTO, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::SENDMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVFROM, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::WRITE, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::READ, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    // Listing /proc/self/fd: the runtime's own descriptors are hidden.
    (nr::GETDENTS64, Cond::Range(0, FD_DIR_LO, FD_DIR_HI)),
];

const MAX_TRAPPED: usize = 160;
const PROG_LEN: usize = 4 + MAX_TRAPPED + 4 * MAX_CONDITIONAL + 1 + 7;
const JGE_K: u16 = 0x35;

// struct seccomp_data: args[i] at 16 + 8 * i; the low 32 bits first (little endian).
const fn arg_lo(i: u32) -> u32 {
    16 + 8 * i
}

/// Installs the filter for this process and every descendant.
///
/// `trampoline` is the page-aligned address of the session trampoline; `root_fd` the fixed
/// descriptor number of the rootfs directory in every process of the session.
pub fn install(trampoline: usize, root_fd: usize) -> Result<(), Errno> {
    let n = TRAPPED.len() + TRAPPED_COMMON.len();
    let c = CONDITIONAL.len();
    if n > MAX_TRAPPED || c > MAX_CONDITIONAL {
        return Err(Errno::E2BIG);
    }
    let mut p = [stmt(0, 0); PROG_LEN];
    let mut i = 0;
    let mut push = |insn: Insn| {
        p[i] = insn;
        i += 1;
    };

    push(stmt(LD_W_ABS, OFF_ARCH));
    push(jump(JEQ_K, AUDIT_ARCH, 1, 0));
    push(stmt(RET_K, RET_KILL_PROCESS));
    push(stmt(LD_W_ABS, OFF_NR));
    // Layout after the number is loaded:
    //   n unconditional compares   (match: jump to IP)
    //   c conditional rules:  JEQ nr; LD arg; test(s) -> IP / ALLOW   (3 or 4 instructions)
    //   ALLOW
    //   IP check
    let cond_len: usize = CONDITIONAL.iter().map(|&(_, c)| c.len()).sum();
    for (j, &number) in TRAPPED.iter().chain(TRAPPED_COMMON).enumerate() {
        // A match jumps over the remaining compares, the conditional rules and the ALLOW.
        let to_ip = (n - j - 1) + cond_len + 1;
        if to_ip > 255 {
            return Err(Errno::E2BIG);
        }
        push(jump(JEQ_K, number as u32, to_ip as u8, 0));
    }
    for (k, &(number, cond)) in CONDITIONAL.iter().enumerate() {
        // Instructions in the later rules (a match skips them; rules have distinct numbers).
        let after: usize = CONDITIONAL[k + 1..].iter().map(|&(_, c)| c.len()).sum();
        // Not this number: skip the rest of this rule.
        push(jump(JEQ_K, number as u32, 0, (cond.len() - 1) as u8));
        match cond {
            Cond::IsRootFd(arg) | Cond::Eq(arg, _) => {
                let value = if let Cond::Eq(_, v) = cond { v } else { root_fd as u32 };
                push(stmt(LD_W_ABS, arg_lo(arg)));
                push(jump(JEQ_K, value, (after + 1) as u8, after as u8));
            }
            Cond::Range(arg, lo, hi) => {
                push(stmt(LD_W_ABS, arg_lo(arg)));
                // Below lo: ALLOW (past the next instruction and the later rules).
                push(jump(JGE_K, lo, 0, (after + 1) as u8));
                // At or above hi: ALLOW; else the IP check.
                push(jump(JGE_K, hi, after as u8, (after + 1) as u8));
            }
        }
    }
    push(stmt(RET_K, RET_ALLOW));
    // IP check: allowed only when the call comes from the trampoline page.
    push(stmt(LD_W_ABS, OFF_IP_HI));
    push(jump(JEQ_K, (trampoline >> 32) as u32, 0, 4));
    push(stmt(LD_W_ABS, OFF_IP_LO));
    push(stmt(AND_K, 0xffff_f000));
    push(jump(JEQ_K, (trampoline as u32) & 0xffff_f000, 0, 1));
    push(stmt(RET_K, RET_ALLOW));
    push(stmt(RET_K, RET_TRAP | TRAP_MARK));

    let prog = Prog {
        len: i as u16,
        filter: p.as_ptr(),
    };
    const PR_SET_NO_NEW_PRIVS: usize = 38;
    const SECCOMP_SET_MODE_FILTER: usize = 1;
    // SAFETY: prctl with plain integers; seccomp reads `prog` and the `i` instructions it
    // points to, all alive for the call.
    unsafe {
        syscall_abi::check(syscall6(nr::PRCTL, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0, 0))?;
        syscall_abi::check(syscall6(
            nr::SECCOMP,
            SECCOMP_SET_MODE_FILTER,
            0,
            &prog as *const Prog as usize,
            0,
            0,
            0,
        ))?;
    }
    Ok(())
}
