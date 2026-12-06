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
    // A container's own hostname (handler::uname).
    nr::UNAME,
    // Every sendmsg: SCM_CREDENTIALS carry the guest's ids, which the kernel refuses unless
    // they are the app's (handler::send_with_credentials); netlink sockets' too (netlink.rs).
    nr::SENDMSG,
    // Setting an attribute by descriptor: the `security.` namespace as root (file
    // capabilities; handler::xattr_as_root). Rare, so every call traps.
    nr::FSETXATTR,
    // Capabilities as root sees them (handler::capabilities): rare, so every call traps.
    nr::CAPGET,
    nr::CAPSET,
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
    /// Argument `a` is in [lo, hi), or argument `b` in [lo2, hi2).
    RangeOrRange(u32, u32, u32, u32, u32, u32),
    /// Trapped when argument `a` equals `v`, or pointer argument `p` is not NULL.
    TrapIfEqOrSet(u32, u32, u32),
    /// Allowed when argument `a` equals `v`, or pointer argument `p` is NULL; else trapped.
    AllowIfEqOrNull(u32, u32, u32),
}


/// Descriptors of emulated netlink route sockets (netlink.rs): their sends and receives trap.
pub const NETLINK_FD_LO: u32 = 800;
pub const NETLINK_FD_HI: u32 = 816;

/// Descriptors of a process's own fd directory (/proc/self/fd): their getdents64 traps, so the
/// runtime's descriptors are left out of the listing (handler.rs, fd_dir).
pub const FD_DIR_LO: u32 = 816;
pub const FD_DIR_HI: u32 = 824;

/// Descriptors of the game controller (gamepad.rs, ADR-0025): their `ioctl` traps (the input
/// device's requests are answered by the runtime); reads and the rest are the kernel's.
pub const PAD_FD_LO: u32 = 824;
pub const PAD_FD_HI: u32 = 832;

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
    (nr::RECVFROM, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::WRITE, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::READ, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    // Listing /proc/self/fd: the runtime's own descriptors are hidden.
    (nr::GETDENTS64, Cond::Range(0, FD_DIR_LO, FD_DIR_HI)),
    // Signal handlers and masks: only what could take SIGSYS from the runtime, or a handler's
    // mask that would block it (handler.rs), traps. Queries and the other signals' defaults go
    // straight to the kernel: glibc's posix_spawn resets all 64 signals in every child, and
    // trapping each made starting a program ~130 us slower.
    (nr::RT_SIGACTION, Cond::TrapIfEqOrSet(0, 31 /* SIGSYS */, 1)),
    (nr::RT_SIGPROCMASK, Cond::AllowIfEqOrNull(0, 1 /* SIG_UNBLOCK */, 1)),
    // prctl's capability options (PR_CAPBSET_DROP 24 .. PR_CAP_AMBIENT 47; handler).
    (nr::PRCTL, Cond::Range(0, 24, 48)),
    // Terminal requests (TCGETS 0x5401 .. 0x545F: isatty, window size, settings, process
    // group): answered as Linux does where Android's policy refuses them on something that is
    // not a terminal (handler::terminal_ioctl).
    // and every request on a game controller's descriptor (gamepad.rs).
    (nr::IOCTL, Cond::RangeOrRange(1, 0x5401, 0x5460, 0, PAD_FD_LO, PAD_FD_HI)),
];
#[cfg(target_arch = "aarch64")]
const CONDITIONAL: &[(usize, Cond)] = &[
    (nr::CLOSE, Cond::IsRootFd(0)),
    (nr::DUP3, Cond::IsRootFd(1)),
    (nr::SOCKET, Cond::Eq(0, AF_NETLINK)),
    (nr::GETSOCKOPT, Cond::Eq(2, SO_PEERCRED)),
    (nr::SENDTO, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVFROM, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::RECVMSG, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::WRITE, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    (nr::READ, Cond::Range(0, NETLINK_FD_LO, NETLINK_FD_HI)),
    // Listing /proc/self/fd: the runtime's own descriptors are hidden.
    (nr::GETDENTS64, Cond::Range(0, FD_DIR_LO, FD_DIR_HI)),
    // Signal handlers and masks: see the x86_64 list.
    (nr::RT_SIGACTION, Cond::TrapIfEqOrSet(0, 31 /* SIGSYS */, 1)),
    (nr::RT_SIGPROCMASK, Cond::AllowIfEqOrNull(0, 1 /* SIG_UNBLOCK */, 1)),
    // prctl's capability options (PR_CAPBSET_DROP 24 .. PR_CAP_AMBIENT 47; handler).
    (nr::PRCTL, Cond::Range(0, 24, 48)),
    // Terminal requests (TCGETS 0x5401 .. 0x545F: isatty, window size, settings, process
    // group): answered as Linux does where Android's policy refuses them on something that is
    // not a terminal (handler::terminal_ioctl).
    // and every request on a game controller's descriptor (gamepad.rs).
    (nr::IOCTL, Cond::RangeOrRange(1, 0x5401, 0x5460, 0, PAD_FD_LO, PAD_FD_HI)),
];

const MAX_TRAPPED: usize = 160;
/// The tree: per entry a compare and its body (at most 9), plus about two instructions per
/// inner node, the leaves' fall-through jumps, and the two endings.
const PROG_LEN: usize = 4 + 12 * (MAX_TRAPPED + MAX_CONDITIONAL) + 8;
const JGE_K: u16 = 0x35;

// struct seccomp_data: args[i] at 16 + 8 * i; the low 32 bits first (little endian).
const fn arg_lo(i: u32) -> u32 {
    16 + 8 * i
}

/// One decided number in the filter's search tree.
#[derive(Clone, Copy)]
struct Entry {
    nr: u32,
    /// None: always trapped (unless from the trampoline). Some: trapped when the condition says.
    cond: Option<Cond>,
}

const JGE_K_OP: u16 = JGE_K;
/// `BPF_JMP | BPF_JA`: an unconditional jump by `k` (32 bits), for the long hops to the two
/// endings that 8-bit conditional offsets cannot reach.
const JA: u16 = 0x05;
const MAX_FIXUPS: usize = 2 * (MAX_TRAPPED + MAX_CONDITIONAL) + 64;
/// Numbers compared one after another at a leaf of the search tree.
const LEAF: usize = 3;

/// The filter under construction: instructions, and the jumps to patch once the two endings
/// (IP check, ALLOW) are placed.
struct Asm {
    p: [Insn; PROG_LEN],
    i: usize,
    to_ip: [usize; MAX_FIXUPS],
    n_ip: usize,
    to_allow: [usize; MAX_FIXUPS],
    n_allow: usize,
}

impl Asm {
    fn push(&mut self, insn: Insn) -> Result<(), Errno> {
        if self.i == PROG_LEN {
            return Err(Errno::E2BIG);
        }
        self.p[self.i] = insn;
        self.i += 1;
        Ok(())
    }

    fn ja_ip(&mut self) -> Result<(), Errno> {
        if self.n_ip == MAX_FIXUPS {
            return Err(Errno::E2BIG);
        }
        self.to_ip[self.n_ip] = self.i;
        self.n_ip += 1;
        self.push(stmt(JA, 0))
    }

    fn ja_allow(&mut self) -> Result<(), Errno> {
        if self.n_allow == MAX_FIXUPS {
            return Err(Errno::E2BIG);
        }
        self.to_allow[self.n_allow] = self.i;
        self.n_allow += 1;
        self.push(stmt(JA, 0))
    }

    /// A binary search on the syscall number (in the accumulator): about log2(n) compares to
    /// reach any number, where a linear list made `read` pass ~70 instructions on every call.
    fn tree(&mut self, entries: &[Entry], root_fd: u32) -> Result<(), Errno> {
        if entries.len() <= LEAF {
            for e in entries {
                let body = match e.cond {
                    None => 1,
                    Some(c) => c.body_len(),
                };
                // Not this number: past its body to the next compare.
                self.push(jump(JEQ_K, e.nr, 0, body as u8))?;
                match e.cond {
                    None => self.ja_ip()?,
                    Some(c) => self.cond(c, root_fd)?,
                }
            }
            return self.ja_allow(); // none of these numbers
        }
        let mid = entries.len() / 2;
        // nr >= entries[mid]: the right half (its start patched below); else the left half,
        // which follows directly.
        self.push(jump(JGE_K_OP, entries[mid].nr, 0, 1))?;
        let to_right = self.i;
        self.push(stmt(JA, 0))?;
        self.tree(&entries[..mid], root_fd)?;
        self.p[to_right].k = (self.i - to_right - 1) as u32;
        // The accumulator still holds the number: the left half only compares and jumps.
        self.tree(&entries[mid..], root_fd)
    }

    /// A conditional rule's tests, ending in its own two exits: [JA IP] [JA ALLOW]. Every test
    /// reloads what it reads; the left halves of the tree never change the accumulator, but a
    /// rule does, so a rule is always the last thing before an exit.
    fn cond(&mut self, c: Cond, root_fd: u32) -> Result<(), Errno> {
        match c {
            Cond::IsRootFd(arg) | Cond::Eq(arg, _) => {
                let v = if let Cond::Eq(_, v) = c { v } else { root_fd };
                self.push(stmt(LD_W_ABS, arg_lo(arg)))?;
                self.push(jump(JEQ_K, v, 0, 1))?; // equal: IP; else ALLOW
            }
            Cond::Range(arg, lo, hi) => {
                self.push(stmt(LD_W_ABS, arg_lo(arg)))?;
                self.push(jump(JGE_K, lo, 0, 2))?; // below lo: ALLOW
                self.push(jump(JGE_K, hi, 1, 0))?; // at or above hi: ALLOW; else IP
            }
            Cond::RangeOrRange(a, lo, hi, b, lo2, hi2) => {
                self.push(stmt(LD_W_ABS, arg_lo(a)))?;
                self.push(jump(JGE_K, lo, 0, 1))?; // below lo: the second range
                self.push(jump(JGE_K, hi, 0, 3))?; // in [lo, hi): IP
                self.push(stmt(LD_W_ABS, arg_lo(b)))?;
                self.push(jump(JGE_K, lo2, 0, 2))?; // below lo2: ALLOW
                self.push(jump(JGE_K, hi2, 1, 0))?; // at or above hi2: ALLOW; else IP
            }
            Cond::TrapIfEqOrSet(a, v, p) => {
                self.push(stmt(LD_W_ABS, arg_lo(a)))?;
                self.push(jump(JEQ_K, v, 4, 0))?; // a == v: IP
                self.push(stmt(LD_W_ABS, arg_lo(p)))?;
                self.push(jump(JEQ_K, 0, 0, 2))?; // low word set: IP
                self.push(stmt(LD_W_ABS, arg_lo(p) + 4))?;
                self.push(jump(JEQ_K, 0, 1, 0))?; // NULL: ALLOW; else IP
            }
            Cond::AllowIfEqOrNull(a, v, p) => {
                self.push(stmt(LD_W_ABS, arg_lo(a)))?;
                self.push(jump(JEQ_K, v, 5, 0))?; // a == v: ALLOW
                self.push(stmt(LD_W_ABS, arg_lo(p)))?;
                self.push(jump(JEQ_K, 0, 0, 2))?; // low word set: IP
                self.push(stmt(LD_W_ABS, arg_lo(p) + 4))?;
                self.push(jump(JEQ_K, 0, 1, 0))?; // NULL: ALLOW; else IP
            }
        }
        self.ja_ip()?;
        self.ja_allow()
    }
}

impl Cond {
    /// Instructions of a rule after its number compare: its tests and its two exits.
    fn body_len(self) -> usize {
        match self {
            Cond::IsRootFd(_) | Cond::Eq(..) => 2 + 2,
            Cond::Range(..) => 3 + 2,
            Cond::RangeOrRange(..) => 6 + 2,
            Cond::TrapIfEqOrSet(..) | Cond::AllowIfEqOrNull(..) => 6 + 2,
        }
    }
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
    // Every trapped or conditional number, sorted, each with what decides it.
    let mut entries = [Entry { nr: 0, cond: None }; MAX_TRAPPED + MAX_CONDITIONAL];
    let mut len = 0;
    for &number in TRAPPED.iter().chain(TRAPPED_COMMON) {
        entries[len] = Entry { nr: number as u32, cond: None };
        len += 1;
    }
    for &(number, cond) in CONDITIONAL {
        entries[len] = Entry { nr: number as u32, cond: Some(cond) };
        len += 1;
    }
    let entries = &mut entries[..len];
    // Insertion sort (no allocator, ~100 entries, once per session).
    for a in 1..entries.len() {
        let mut b = a;
        while b > 0 && entries[b - 1].nr > entries[b].nr {
            entries.swap(b - 1, b);
            b -= 1;
        }
    }
    for w in entries.windows(2) {
        if w[0].nr == w[1].nr {
            return Err(Errno::EINVAL); // a number listed twice would shadow its rule
        }
    }

    let mut asm = Asm { p: [stmt(0, 0); PROG_LEN], i: 0, to_ip: [0; MAX_FIXUPS], n_ip: 0, to_allow: [0; MAX_FIXUPS], n_allow: 0 };
    asm.push(stmt(LD_W_ABS, OFF_ARCH))?;
    asm.push(jump(JEQ_K, AUDIT_ARCH, 1, 0))?;
    asm.push(stmt(RET_K, RET_KILL_PROCESS))?;
    asm.push(stmt(LD_W_ABS, OFF_NR))?;
    asm.tree(entries, root_fd as u32)?;

    // The two endings every decision jumps to.
    let allow = asm.i;
    asm.push(stmt(RET_K, RET_ALLOW))?;
    let ip = asm.i;
    // IP check: allowed only when the call comes from the trampoline page.
    asm.push(stmt(LD_W_ABS, OFF_IP_HI))?;
    asm.push(jump(JEQ_K, (trampoline >> 32) as u32, 0, 4))?;
    asm.push(stmt(LD_W_ABS, OFF_IP_LO))?;
    asm.push(stmt(AND_K, 0xffff_f000))?;
    asm.push(jump(JEQ_K, (trampoline as u32) & 0xffff_f000, 0, 1))?;
    asm.push(stmt(RET_K, RET_ALLOW))?;
    asm.push(stmt(RET_K, RET_TRAP | TRAP_MARK))?;
    for k in 0..asm.n_ip {
        let at = asm.to_ip[k];
        asm.p[at].k = (ip - at - 1) as u32;
    }
    for k in 0..asm.n_allow {
        let at = asm.to_allow[k];
        asm.p[at].k = (allow - at - 1) as u32;
    }
    let (p, i) = (asm.p, asm.i);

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
