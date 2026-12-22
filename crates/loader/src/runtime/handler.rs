//! The `SIGSYS` handler: runs in the thread whose syscall was trapped, rewrites the call and
//! stores its result in the saved registers. No allocation, no locks; every syscall it makes
//! goes through the session trampoline, so the filter lets it through.
//!
//! Rules:
//! - relative paths and the host's `/proc`, `/dev`, `/sys` pass through unchanged;
//! - absolute paths resolve inside the rootfs (`openat2` with `RESOLVE_IN_ROOT`);
//! - `execve` re-enters the loader with the same root and trampoline (scripts with `#!` too);
//! - `getcwd` answers the guest's view; `/proc/self/exe` names the guest program;
//! - a trap from Android's own app filter (not tagged with our mark) answers `ENOSYS`;
//! - `SIGSYS` can never be blocked or replaced by the guest (that would kill the process at
//!   its next trapped call);
//! - calls that change the filesystem resolve their absolute paths inside the rootfs and run
//!   as the matching `*at` call; symlink targets are stored as written;
//! - identity calls (`set*id`, `get*id`, groups, `chown`) are answered by `identity.rs`;
//! - inside the handler only syscalls every Android allows are issued: newer ones are probed
//!   at start-up (`path::probe`) or emulated with older ones.

use syscall_abi::consts::*;
use syscall_abi::{self as sys, nr, syscall6, unified, Errno};

use super::arch;
use super::config;
use super::filter::TRAP_MARK;
use super::identity::{self, Call};
use super::path::{
    fd_link, have, have_faccessat2, have_openat2, open_in_root, place, resolve, to_guest, At,
    Feature, PathBuf, Place, PATH_MAX,
};
use super::gamepad;
use super::procfs;

const SA_SIGINFO: usize = 4;
const SA_RESTORER: usize = 0x0400_0000;
const SIGSYS_BIT: u64 = 1 << 30; // signal 31
const SIG_UNBLOCK: usize = 1;
const SIG_SETMASK: usize = 2;
/// Offset of `si_errno` in `siginfo_t`: for a seccomp trap, the filter's data value.
const SI_ERRNO: usize = 4;
/// Offset of `si_code` in `siginfo_t`.
const SI_CODE: usize = 8;
/// Offset of `si_syscall` in `siginfo_t` for `SIGSYS`.
const SI_SYSCALL: usize = 24;

#[repr(C)]
struct KSigaction {
    handler: usize,
    flags: usize,
    restorer: usize,
    mask: u64,
}

/// Installs the handler with every signal but SIGSYS blocked while it runs, so a guest signal
/// handler can never run (and trap) in the middle of it.
///
/// SIGSYS itself stays deliverable (`SA_NODEFER`, not in the mask): if Android's app filter
/// refuses a call the handler issues (one the device's kernel or allowlist lacks), the handler
/// is entered again for that trap alone and answers ENOSYS to itself. With SIGSYS blocked, the
/// kernel killed the process instead: python3-minimal's postinst died with "Bad system call"
/// on a phone whose kernel (5.4) predates `close_range`. The runtime's own calls come from the
/// trampoline, which our filter allows, so a nested entry is always a platform trap.
pub fn install(sig: usize) -> Result<(), Errno> {
    const SA_NODEFER: usize = 0x4000_0000;
    // SA_ONSTACK: the kernel's signal frame goes on the thread's alternate signal stack when
    // it has one. Go gives every thread one, because goroutine stacks are a few KiB and a vfork
    // child (os/exec) runs on its parent's: the frame pushed there corrupted the parent (the
    // GC crashed). `on_sigsys` moves straight to its own stack, so only the frame and a few
    // bytes ever use the alternate stack.
    const SA_ONSTACK: usize = 0x0800_0000;
    let act = KSigaction {
        handler: on_sigsys as *const () as usize,
        flags: SA_SIGINFO | SA_RESTORER | SA_NODEFER | SA_ONSTACK,
        restorer: arch::sigreturn(),
        mask: !SIGSYS_BIT,
    };
    // SAFETY: rt_sigaction reads `act` (kernel layout) for the duration of the call.
    sys::check(unsafe {
        syscall6(
            nr::RT_SIGACTION,
            sig,
            &act as *const KSigaction as usize,
            0,
            8,
            0,
            0,
        )
    })?;
    Ok(())
}

extern "C" fn on_sigsys(_sig: i32, info: *mut u8, ctx: *mut u8) {
    // Our traps run on the thread's own handler stack (stacks.rs): the thread may be on a
    // goroutine's few KiB, or (a vfork child: Go's os/exec, posix_spawn) on its parent's
    // stack. A nested entry (a platform refusal inside the handler) stays on the handler
    // stack it is already on.
    // SAFETY: the kernel passes a valid siginfo and ucontext for SIGSYS.
    let (code, number, mark) = unsafe {
        (
            (info.add(SI_CODE) as *const i32).read_unaligned(),
            (info.add(SI_SYSCALL) as *const i32).read_unaligned() as usize,
            (info.add(SI_ERRNO) as *const i32).read_unaligned() as u32,
        )
    };
    let _ = number;
    if code == 1 && mark == TRAP_MARK {
        if let Some(lease) = super::stacks::lease(super::stacks::gettid()) {
            let sp = arch::sp();
            if sp >= lease.lo && sp < lease.top {
                // Already on it (nested): run here. Busy stays set by the outer entry.
                handle(0, info as usize, ctx as usize);
                return;
            }
            // SAFETY: the leased stack is this thread's alone while it is busy.
            unsafe { arch::on_stack(handle_on_own_stack, 0, info as usize, ctx as usize, lease.top) };
            lease.release();
            return;
        }
    }
    handle(0, info as usize, ctx as usize);
}

/// `handle` on the handler's own stack, with the thread's alternate signal stack disabled
/// meanwhile. The kernel frame of this trap may be on that alternate stack (SA_ONSTACK). A
/// nested trap (a call refused by Android inside the handler) would be put at its top again,
/// over this one, because the thread is not on it: returning then looped forever (Claude
/// Code under the phone profile, on a refused close_range).
extern "C" fn handle_on_own_stack(sig: usize, info: usize, ctx: usize) {
    #[repr(C)]
    struct StackT {
        sp: usize,
        flags: i32,
        size: usize,
    }
    const SS_DISABLE: i32 = 2;
    let mut old = StackT { sp: 0, flags: 0, size: 0 };
    // SAFETY: sigaltstack reads/writes our own struct.
    let have = unsafe { syscall6(nr::SIGALTSTACK, 0, &mut old as *mut StackT as usize, 0, 0, 0, 0) } == 0
        && old.flags & SS_DISABLE == 0;
    if have {
        let off = StackT { sp: 0, flags: SS_DISABLE, size: 0 };
        // SAFETY: as above; not on the alternate stack now, so the kernel allows the change.
        unsafe { syscall6(nr::SIGALTSTACK, &off as *const StackT as usize, 0, 0, 0, 0, 0) };
    }
    handle(sig, info, ctx);
    if have {
        old.flags = 0;
        // SAFETY: restores the guest's alternate stack as it was.
        unsafe { syscall6(nr::SIGALTSTACK, &old as *const StackT as usize, 0, 0, 0, 0, 0) };
    }
}

extern "C" fn handle(_sig: usize, info: usize, ctx: usize) {
    let (info, ctx) = (info as *mut u8, ctx as *mut u8);
    // SAFETY: the kernel passes a valid siginfo and ucontext for SIGSYS.
    unsafe {
        // Only seccomp traps carry a syscall. A SIGSYS sent with kill() has none: changing the
        // result register would corrupt whatever the thread was doing.
        const SYS_SECCOMP: i32 = 1;
        if (info.add(SI_CODE) as *const i32).read_unaligned() != SYS_SECCOMP {
            return;
        }
        let number = (info.add(SI_SYSCALL) as *const i32).read_unaligned() as usize;
        let mark = (info.add(SI_ERRNO) as *const i32).read_unaligned() as u32;
        let ret = if mark == TRAP_MARK && (number == nr::EXECVE || number == nr::EXECVEAT) {
            // Before `dispatch`, whose frame holds every inlined handler's buffers: exec may
            // run on a posix_spawn child's small stack (see `exec`).
            let a = arch::args(ctx);
            if number == nr::EXECVE { execve(a, ctx) } else { execveat(a, ctx) }
        } else if mark == TRAP_MARK {
            dispatch(number, arch::args(ctx), ctx)
        } else {
            // Android's app filter (or any filter but ours) refused this syscall. Answer
            // "not implemented", as a kernel without it would: glibc and other libraries
            // fall back (clone3 -> clone, rseq -> none) instead of the process dying.
            // Calls Android refuses that have a replacement with the same meaning (legacy.rs).
            let answer = super::legacy::answer(number, arch::args(ctx));
            super::note_platform_block(number, answer.is_some());
            answer.unwrap_or(err(Errno::ENOSYS))
        };
        arch::set_result(ctx, ret);
    }
}

fn err(e: Errno) -> isize {
    -(e.0 as isize)
}

/// Issues the guest's own call unchanged, from inside the handler.
///
/// A newer syscall that the start-up probe found unusable (missing from the kernel, or
/// refused by Android's app filter) is answered with ENOSYS instead, as an older kernel would:
/// a platform trap arriving here, with SIGSYS blocked, would kill the process (ADR-0006).
fn pass(number: usize, a: [usize; 6]) -> isize {
    let unusable = match number {
        nr::OPENAT2 => !have_openat2(),
        nr::FACCESSAT2 => !have_faccessat2(),
        nr::STATX => !have(Feature::Statx),
        nr::RENAMEAT2 => !have(Feature::Renameat2),
        nr::FCHMODAT2 => !have(Feature::Fchmodat2),
        _ => false,
    };
    if unusable {
        return err(Errno::ENOSYS);
    }
    // SAFETY: the guest's own call, issued unchanged.
    unsafe { syscall6(number, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

#[inline(never)] // its frame holds every inlined handler's buffers; keep it out of on_sigsys
unsafe fn dispatch(number: usize, a: [usize; 6], ctx: *mut u8) -> isize {
    // SAFETY: every argument is the trapped call's own; each helper reads guest memory only
    // where that syscall's contract says the guest passed it.
    unsafe {
        #[cfg(target_arch = "x86_64")]
        {
            const CWD: usize = AT_FDCWD as isize as usize;
            // The legacy x86_64 path calls, expressed as their *at forms.
            let nofollow = AT_SYMLINK_NOFOLLOW as usize;
            // The game controller's device by a legacy call: its *at form's rule below.
            if matches!(number, nr::OPEN | nr::STAT | nr::LSTAT | nr::ACCESS) && gamepad::is_path(a[0]) {
                return match number {
                    nr::OPEN => dispatch(nr::OPENAT, [CWD, a[0], a[1], a[2], 0, 0], ctx),
                    nr::ACCESS => dispatch(nr::FACCESSAT, [CWD, a[0], a[1], 0, 0, 0], ctx),
                    _ => dispatch(nr::NEWFSTATAT, [CWD, a[0], a[1], 0, 0, 0], ctx),
                };
            }
            let r = match number {
                nr::OPEN => Some(open_at(CWD, a[0], a[1], a[2])),
                nr::CREAT => Some(open_at(
                    CWD,
                    a[0],
                    (O_CREAT | O_WRONLY | 0o1000) as usize,
                    a[1],
                )),
                nr::STAT => Some(stat_at(a[0], a[1], 0, [CWD, a[0], a[1], 0, 0, 0])),
                nr::LSTAT => Some(stat_at(
                    a[0],
                    a[1],
                    nofollow,
                    [CWD, a[0], a[1], nofollow, 0, 0],
                )),
                nr::ACCESS => Some(access_at(
                    a[0],
                    a[1],
                    0,
                    nr::FACCESSAT,
                    [CWD, a[0], a[1], 0, 0, 0],
                )),
                nr::READLINK => Some(readlink_at(
                    a[0],
                    a[1],
                    a[2],
                    nr::READLINKAT,
                    [CWD, a[0], a[1], a[2], 0, 0],
                )),
                nr::MKDIR => Some(mkdirat([CWD, a[0], a[1], 0, 0, 0])),
                nr::RMDIR => Some(unlinkat([CWD, a[0], AT_REMOVEDIR as usize, 0, 0, 0])),
                nr::UNLINK => Some(unlinkat([CWD, a[0], 0, 0, 0, 0])),
                nr::CHMOD => Some(fchmodat([CWD, a[0], a[1], 0, 0, 0], false)),
                nr::CHOWN => Some(chown_at(CWD, a[0], a[1], a[2], 0)),
                nr::LCHOWN => Some(chown_at(CWD, a[0], a[1], a[2], AT_SYMLINK_NOFOLLOW as usize)),
                nr::MKNOD => Some(mknodat([CWD, a[0], a[1], a[2], 0, 0])),
                nr::LINK => Some(linkat([CWD, a[0], CWD, a[1], 0, 0])),
                nr::SYMLINK => Some(symlinkat([a[0], CWD, a[1], 0, 0, 0])),
                nr::RENAME => Some(renameat([CWD, a[0], CWD, a[1], 0, 0], 0)),
                nr::UTIME => Some(utime_legacy(a)),
                nr::UTIMES => Some(utimes_legacy(CWD, a[0], a[1])),
                nr::FUTIMESAT => Some(utimes_legacy(a[0], a[1], a[2])),
                nr::USELIB => Some(err(Errno::ENOSYS)),
                _ => None,
            };
            if let Some(r) = r {
                return r;
            }
        }
        if let Some(call) = identity_call(number) {
            return identity::answer(call, a);
        }
        if number == nr::CHROOT {
            let r = chroot(a[0]);
            if r < 0 {
                super::note_refusal(number, (-r) as u32);
            }
            return r;
        }
        if let Some(e) = refusal(number) {
            super::note_refusal(number, e.0);
            return err(e);
        }
        match number {
            // The game controller's device (ADR-0025): a socket to the display server.
            nr::OPENAT if gamepad::is_path(a[1]) => gamepad::open(config().root.bytes(), a[2]),
            nr::NEWFSTATAT if gamepad::is_path(a[1]) => {
                let mut b = a;
                b[1] = gamepad::STAT_AS.as_ptr() as usize;
                let r = stat_at(b[1], b[2], b[3], b);
                if r == 0 {
                    gamepad::stat_rdev(a[2]);
                }
                r
            }
            nr::STATX if gamepad::is_path(a[1]) => {
                let mut b = a;
                b[1] = gamepad::STAT_AS.as_ptr() as usize;
                let r = statx_at(b);
                if r == 0 {
                    gamepad::statx_rdev(a[4]);
                }
                r
            }
            nr::FACCESSAT | nr::FACCESSAT2 if gamepad::is_path(a[1]) => 0,
            nr::OPENAT => open_at(a[0], a[1], a[2], a[3]),
            nr::OPENAT2 => openat2_guest(a),
            nr::NEWFSTATAT => stat_at(a[1], a[2], a[3], a),
            nr::STATX => statx_at(a),
            nr::FACCESSAT => access_at(a[1], a[2], 0, number, a),
            nr::FACCESSAT2 => access_at(a[1], a[2], a[3], number, a),
            nr::READLINKAT => readlink_at(a[1], a[2], a[3], number, a),
            nr::EXECVE => execve(a, ctx),
            nr::EXECVEAT => execveat(a, ctx),
            nr::BIND | nr::CONNECT => unix_address(number, a),
            nr::CHDIR => chdir(a),
            nr::GETCWD => getcwd(a[0], a[1]),
            nr::RT_SIGACTION => sigaction(a),
            nr::RT_SIGPROCMASK => sigprocmask(a, ctx),
            // The filter traps these only when they target the root fd (or always, for
            // close_range): the guest never sees or touches that descriptor (ADR-0011).
            nr::CLOSE => err(Errno::EBADF),
            #[cfg(target_arch = "x86_64")]
            nr::DUP2 => err(Errno::EBADF),
            nr::DUP3 => err(Errno::EBADF),
            unified::CLOSE_RANGE => close_range(a),
            nr::SOCKET => netlink_socket(a),
            // io_uring runs file operations without system calls, so the runtime could not
            // translate their paths: Node's fs.promises wrote to the host's /tmp. Answered as
            // by a kernel without io_uring; libuv, liburing users and others fall back.
            unified::IO_URING_SETUP => err(Errno::ENOSYS),
            // clone3 can clear the child's signal handlers (CLONE_CLEAR_SIGHAND, glibc 2.40+
            // posix_spawn): the runtime's SIGSYS handler with them, so the child's first
            // trapped call (its execve) killed it. Answered as a kernel before 5.3, as Android
            // 12's app filter already does: every libc and runtime falls back to clone.
            unified::CLONE3 => err(Errno::ENOSYS),
            nr::GETSOCKOPT => peer_credentials(a),
            nr::SENDTO | nr::WRITE => super::netlink::send(number, a).unwrap_or_else(|| pass(number, a)),
            nr::SENDMSG => super::netlink::send(number, a).unwrap_or_else(|| send_with_credentials(a)),
            nr::GETDENTS64 => fd_dir_entries(a),
            nr::IOCTL => gamepad::ioctl(a).unwrap_or_else(|| terminal_ioctl(a)),
            nr::RECVFROM | nr::RECVMSG | nr::READ => super::netlink::recv(number, a).unwrap_or_else(|| pass(number, a)),
            nr::FSTAT => {
                let r = pass(nr::FSTAT, a);
                if r == 0 {
                    let mode = ((a[1] + STAT_MODE) as *const u32).read_unaligned();
                    if named_on_dir(mode) {
                        own(a[1], STAT_UID, false, || special_owner_fd(a[0] as i32));
                    } else {
                        own(a[1], STAT_UID, special_mode(mode), || stored_owner(a[0] as i32));
                    }
                    add_links(a[1], false);
                }
                r
            }
            nr::STATFS => statfs(a),
            nr::UNAME => uname(a),
            nr::GETXATTR | nr::LISTXATTR | nr::REMOVEXATTR => via_fd_link(number, a, false, number),
            nr::SETXATTR => xattr_as_root(via_fd_link(number, a, false, number), a[1]),
            nr::FSETXATTR => xattr_as_root(pass(nr::FSETXATTR, a), a[1]),
            nr::CAPGET => capget(a),
            nr::CAPSET => capset(a),
            nr::PRCTL => prctl_caps(a),
            nr::LGETXATTR => via_fd_link(number, a, true, nr::GETXATTR),
            nr::LSETXATTR => xattr_as_root(via_fd_link(number, a, true, nr::SETXATTR), a[1]),
            nr::LLISTXATTR => via_fd_link(number, a, true, nr::LISTXATTR),
            nr::LREMOVEXATTR => via_fd_link(number, a, true, nr::REMOVEXATTR),
            nr::INOTIFY_ADD_WATCH => inotify_add_watch(a),
            nr::TRUNCATE => truncate(a),
            nr::MKDIRAT => mkdirat(a),
            nr::MKNODAT => mknodat(a),
            nr::UNLINKAT => unlinkat(a),
            nr::FCHMODAT => fchmodat(a, false),
            nr::FCHMODAT2 => fchmodat(a, true),
            // Recorded owners (see chown_fd).
            nr::FCHOWNAT => chown_at(a[0], a[1], a[2], a[3], a[4]),
            nr::FCHOWN => chown_fd(a[0] as i32, a[1] as u32, a[2] as u32),
            nr::UTIMENSAT => utimensat(a),
            // renameat has four arguments: a fifth register holds leftovers, never flags
            // (glibc's rename() on arm64 is renameat; reading a[4] gave EINVAL on a phone).
            nr::RENAMEAT => renameat(a, 0),
            nr::RENAMEAT2 => renameat(a, a[4]),
            nr::LINKAT => linkat(a),
            nr::SYMLINKAT => symlinkat(a),
            _ => pass(number, a),
        }
    }
}

/// `chroot(path)` for a root guest, as Linux does it for root: the process's root moves to the
/// directory (its root descriptor, and the root path every later program is started with), so
/// every path it and its children name is inside it from then on. The working directory stays
/// where it is, as in Linux. Into its own root it changes nothing: pacman runs every install
/// script and hook inside `chroot("/")`, and each failed with "could not change the root
/// directory (Operation not permitted)". Containers (ADR-0023), arch-chroot and debootstrap
/// run their programs in other roots this way.
fn chroot(path: usize) -> isize {
    if path == 0 {
        return err(Errno::EFAULT);
    }
    let root = config().root_fd;
    // SAFETY: the guest's NUL-terminated path argument.
    let p = unsafe { core::ffi::CStr::from_ptr(path as *const core::ffi::c_char) };
    let fd = match open_in_root(root, p, O_PATH | O_DIRECTORY | O_CLOEXEC, 0) {
        Ok(fd) => fd,
        Err(e) => return err(e),
    };
    let (mut a, mut b) = ([0u8; 256], [0u8; 256]);
    let same = sys6(nr::NEWFSTATAT, [fd as usize, EMPTY.as_ptr() as usize, a.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) == 0
        && sys6(nr::NEWFSTATAT, [root as usize, EMPTY.as_ptr() as usize, b.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) == 0
        && a[..16] == b[..16]; // st_dev and st_ino
    if same {
        let _ = sys::close(fd);
        return 0;
    }
    if !identity::fs_root() {
        let _ = sys::close(fd);
        return err(Errno::EPERM);
    }
    let mut host = PathBuf::new();
    if let Err(e) = super::path::fd_path(fd, &mut host) {
        let _ = sys::close(fd);
        return err(e);
    }
    // The root descriptor now names the new root; the old one is gone with it.
    let r = sys6(nr::DUP3, [fd as usize, root as usize, O_CLOEXEC as usize, 0, 0, 0]);
    let _ = sys::close(fd);
    if r < 0 {
        return r;
    }
    super::set_root_path(host);
    0
}

/// Path syscalls that are never translated, answered as Linux would answer an unprivileged
/// process or an older kernel, so none of them reaches the host's own filesystem.
fn refusal(number: usize) -> Option<Errno> {
    Some(match number {
        // Need real kernel privileges, which an Android app never has.
        nr::CHROOT
        | nr::MOUNT
        | nr::UMOUNT2
        | nr::PIVOT_ROOT
        | nr::SWAPON
        | nr::SWAPOFF
        | nr::ACCT
        | nr::QUOTACTL
        | nr::FANOTIFY_MARK => Errno::EPERM,
        // No file handles on the app's filesystem from here.
        nr::NAME_TO_HANDLE_AT => Errno::EOPNOTSUPP,
        // Newer calls: callers fall back to the older ones, which are translated.
        unified::OPEN_TREE
        | unified::MOVE_MOUNT
        | unified::FSCONFIG
        | unified::MOUNT_SETATTR
        | unified::SETXATTRAT
        | unified::GETXATTRAT
        | unified::LISTXATTRAT
        | unified::REMOVEXATTRAT
        | unified::OPEN_TREE_ATTR
        | unified::FILE_GETATTR
        | unified::FILE_SETATTR => Errno::ENOSYS,
        _ => return None,
    })
}

fn identity_call(number: usize) -> Option<Call> {
    Some(match number {
        nr::GETUID => Call::GetUid,
        nr::GETEUID => Call::GetEuid,
        nr::GETGID => Call::GetGid,
        nr::GETEGID => Call::GetEgid,
        nr::GETRESUID => Call::GetRes { gid: false },
        nr::GETRESGID => Call::GetRes { gid: true },
        nr::SETUID => Call::SetId { gid: false },
        nr::SETGID => Call::SetId { gid: true },
        nr::SETREUID => Call::SetReId { gid: false },
        nr::SETREGID => Call::SetReId { gid: true },
        nr::SETRESUID => Call::SetResId { gid: false },
        nr::SETRESGID => Call::SetResId { gid: true },
        nr::SETFSUID => Call::SetFsId { gid: false },
        nr::SETFSGID => Call::SetFsId { gid: true },
        nr::GETGROUPS => Call::GetGroups,
        nr::SETGROUPS => Call::SetGroups,
        _ => return None,
    })
}

/// Reads the guest path at `ptr` (relative to `dirfd`) and returns it as an absolute guest
/// path to resolve inside the rootfs, or `None` to pass the call through unchanged (the host's
/// `/proc`, `/dev`, `/sys`; an empty path acting on `dirfd` itself; a relative path from a
/// directory outside the rootfs).
///
/// Relative paths are resolved inside the rootfs too: passed to the kernel as they are, an
/// absolute symlink in them would be followed against the host's root, and `..` could climb
/// out of the rootfs (found on a phone: `openat("X.pem")` in /etc/ssl/certs failed for every
/// certificate, the links pointing at /usr/share/ca-certificates).
unsafe fn rooted_at(dirfd: usize, ptr: usize) -> Result<Option<PathBuf>, Errno> {
    // SAFETY: forwarded; see PathBuf::from_guest.
    let p = unsafe { PathBuf::from_guest(ptr) }?;
    match place(p.bytes()) {
        Place::Root => Ok(Some(p)),
        Place::Host => Ok(None),
        Place::Relative if p.bytes().is_empty() => Ok(None),
        Place::Relative => absolutize(dirfd as isize as i32, p.bytes()),
    }
}

/// `dirfd`'s guest path joined with `rel`; `None` when `dirfd` is outside the rootfs.
fn absolutize(dirfd: i32, rel: &[u8]) -> Result<Option<PathBuf>, Errno> {
    let mut host = PathBuf::new();
    if dirfd == AT_FDCWD {
        host_cwd(&mut host)?;
    } else {
        super::path::fd_path(dirfd, &mut host)?;
    }
    let mut out = PathBuf::new();
    if !super::path::push_guest(host.bytes(), &mut out) {
        return Ok(None);
    }
    if out.bytes() != b"/" {
        out.push(b"/")?;
    }
    out.push(rel)?;
    Ok(Some(out))
}

/// The host directory a relative path starts from: the working directory or `dirfd`'s.
fn host_base(dirfd: i32, out: &mut PathBuf) -> Result<(), Errno> {
    if dirfd == AT_FDCWD {
        host_cwd(out)
    } else {
        super::path::fd_path(dirfd, out)
    }
}

/// The process's working directory as a host path.
fn host_cwd(out: &mut PathBuf) -> Result<(), Errno> {
    let mut host = [0u8; PATH_MAX];
    // SAFETY: getcwd writes at most PATH_MAX bytes into `host`.
    let n = sys::check(unsafe {
        syscall6(nr::GETCWD, host.as_mut_ptr() as usize, PATH_MAX, 0, 0, 0, 0)
    })?;
    *out = PathBuf::new();
    out.push(&host[..n.saturating_sub(1)])
}

/// `openat`; a normal user's new file is recorded as theirs (record_creator). Whether the open
/// creates the file: tried first with O_EXCL (one more call only when the file exists).
unsafe fn open_at(dirfd: usize, ptr: usize, flags: usize, mode: usize) -> isize {
    let writes = flags & (O_WRONLY | O_RDWR | O_CREAT | O_TRUNC) as usize != 0;
    // SAFETY: forwarded.
    if writes && unsafe { refused_ro(dirfd, ptr) } {
        return err(Errno::EROFS);
    }
    let creates = flags & O_CREAT as usize != 0 && flags & O_TMPFILE_BITS == 0;
    if !creates || identity::fs_root() || !owners_on() {
        // SAFETY: forwarded.
        return unsafe { open_at_inner(dirfd, ptr, flags, mode) };
    }
    // SAFETY: forwarded.
    let r = unsafe { open_at_inner(dirfd, ptr, flags | O_EXCL as usize, mode) };
    if r >= 0 {
        record_creator(r as i32);
        return r;
    }
    if r != err(Errno::EEXIST) || flags & O_EXCL as usize != 0 {
        return r;
    }
    // SAFETY: forwarded.
    unsafe { open_at_inner(dirfd, ptr, flags, mode) }
}

/// O_TMPFILE's own bit (it includes O_DIRECTORY): such a file has no name to record yet.
const O_TMPFILE_BITS: usize = 0o20_000_000;

unsafe fn open_at_inner(dirfd: usize, ptr: usize, flags: usize, mode: usize) -> isize {
    // One name: the kernel's own open, kept from following a final symlink (which would
    // resolve against Android's root); a symlink (ELOOP) takes the full route. Not for O_PATH:
    // with O_NOFOLLOW it opens the link itself instead of failing.
    if flags as u32 & O_PATH == 0 && kernel_name(ptr) {
        let r = sys6(nr::OPENAT, [dirfd, ptr, flags | O_NOFOLLOW as usize, mode, 0, 0]);
        if r >= 0 || (r != err(Errno::ELOOP) && r != err(Errno::EACCES)) {
            return r;
        }
        if r == err(Errno::ELOOP) && flags as u32 & O_NOFOLLOW != 0 {
            return r; // the guest asked not to follow: ELOOP is its answer
        }
    }
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    let p = match unsafe { PathBuf::from_guest(ptr) } {
        Ok(p) => p,
        Err(e) => return err(e),
    };
    let target = match place(p.bytes()) {
        Place::Root => Some(p),
        Place::Relative if !p.bytes().is_empty() => {
            match absolutize(dirfd as isize as i32, p.bytes()) {
                Ok(t) => t,
                Err(e) => return err(e),
            }
        }
        _ => None,
    };
    if let Some(t) = target {
        return match open_in_root(config().root_fd, t.as_cstr(), flags as u32, mode as u32) {
            Ok(fd) => fd as isize,
            Err(Errno::EACCES) if identity::fs_root() => {
                open_as_root(&t, flags as u32, mode as u32).map_or_else(err, |fd| fd as isize)
            }
            Err(e) => err(e),
        };
    }
    // Host trees (or a directory outside the rootfs): openat itself, with the guest's dirfd.
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    // `/proc/N/cmdline` may come as "N/cmdline" with /proc as the working directory or
    // dirfd (procps: `ps`, `pidof`, `top`): match the shims on the full path.
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    let q = unsafe { PathBuf::from_guest(ptr) }.unwrap_or_else(|_| PathBuf::new());
    // The running program's own file (Bun and Deno compiled executables, Node SEA, AppImage
    // and self-extracting installers read themselves): the guest program, not the loader the
    // kernel would open.
    if own_exe(q.bytes()) {
        return open_in_root(config().root_fd, config().exe.as_cstr(), flags as u32, 0).map_or_else(err, |fd| fd as isize);
    }
    let mut full = PathBuf::new();
    let shim = match place(q.bytes()) {
        Place::Relative if host_base(dirfd as isize as i32, &mut full).is_ok()
            && full.bytes().starts_with(b"/proc")
            && full.push(b"/").and_then(|_| full.push(q.bytes())).is_ok() =>
        {
            procfs::shim_for(full.bytes())
        }
        _ => procfs::shim_for(q.bytes()),
    };
    if let Some(shim) = shim {
        if procfs::forced() || shim.always() {
            return procfs::open(config().root_fd, shim, flags as u32)
                .map_or_else(err, |fd| fd as isize);
        }
    }
    // SAFETY: the guest's own openat, with its own arguments.
    let r = unsafe { syscall6(nr::OPENAT, dirfd, ptr, flags, mode, 0, 0) };
    if r >= 0 && own_fd_dir(q.bytes()) {
        return fd_dir(r, flags);
    }
    match shim {
        // Android refused a /proc file Linux tools read: stand in for it (procfs.rs).
        Some(shim) if r == err(Errno::EACCES) || r == err(Errno::EPERM) => {
            procfs::open(config().root_fd, shim, flags as u32).map_or_else(err, |fd| fd as isize)
        }
        _ => r,
    }
}

#[repr(C)]
struct GuestHow {
    flags: u64,
    mode: u64,
    resolve: u64,
}

unsafe fn openat2_guest(a: [usize; 6]) -> isize {
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    match unsafe { rooted_at(a[0], a[1]) } {
        // Where openat2 is missing (or trapped by Android), the guest gets what the kernel
        // would give it, and glibc falls back to openat.
        _ if !have_openat2() => err(Errno::ENOSYS),
        Ok(Some(p)) => {
            if a[2] == 0 || a[3] < core::mem::size_of::<GuestHow>() {
                return err(Errno::EINVAL);
            }
            // SAFETY: the guest passed a struct open_how of at least this size.
            let g = unsafe { (a[2] as *const GuestHow).read_unaligned() };
            // The guest's own scoping (GNU tar 1.35 opens every directory it extracts into
            // with RESOLVE_BENEATH): the lookup stays beneath the guest's directory, which is
            // inside the rootfs (descriptors and the working directory are real ones there),
            // so the kernel does it as asked. Rewritten to an absolute path in the root, the
            // call was EINVAL (RESOLVE_BENEATH with RESOLVE_IN_ROOT).
            const RESOLVE_BENEATH: u64 = 0x08;
            if g.resolve & (RESOLVE_BENEATH | RESOLVE_IN_ROOT) != 0 {
                return pass(nr::OPENAT2, a);
            }
            let how = sys::OpenHow {
                flags: g.flags,
                mode: g.mode,
                resolve: g.resolve | RESOLVE_IN_ROOT,
            };
            // The RESOLVE_IN_ROOT added here can meet a rename race (EAGAIN): retried, as the
            // guest did not ask for it. RESOLVE_CACHED's own EAGAIN ("not cached") is its answer.
            const RESOLVE_CACHED: u64 = 0x20;
            let mut r = sys::openat2(config().root_fd, p.as_cstr(), &how);
            let mut tries = 0;
            while r == Err(Errno::EAGAIN) && g.resolve & RESOLVE_CACHED == 0 && tries < 8 {
                r = sys::openat2(config().root_fd, p.as_cstr(), &how);
                tries += 1;
            }
            match r {
                Ok(fd) => fd as isize,
                Err(e) => err(e),
            }
        }
        Ok(None) => pass(nr::OPENAT2, a),
        Err(e) => err(e),
    }
}

/// Opens an absolute guest path as an `O_PATH` descriptor in the rootfs.
fn opath(p: &PathBuf, nofollow: bool) -> Result<i32, Errno> {
    let mut flags = O_PATH | O_CLOEXEC;
    if nofollow {
        flags |= O_NOFOLLOW;
    }
    open_in_root(config().root_fd, p.as_cstr(), flags, 0)
}

/// Runs `op` on an `O_PATH` descriptor for the guest path, or passes the call through.
unsafe fn with_opath(
    dirfd: usize,
    ptr: usize,
    nofollow: bool,
    number: usize,
    a: [usize; 6],
    op: impl FnOnce(i32) -> isize,
) -> isize {
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    match unsafe { rooted_at(dirfd, ptr) } {
        Ok(Some(p)) => match opath(&p, nofollow) {
            Ok(fd) => {
                let r = op(fd);
                let _ = sys::close(fd);
                r
            }
            Err(e) => err(e),
        },
        Ok(None) => pass(number, a),
        Err(e) => err(e),
    }
}

const EMPTY: &[u8; 1] = b"\0";

/// `newfstatat` semantics; `a` is the call as `newfstatat(dirfd, path, buf, flags)`.

// ---------------------------------------------------------------- the kernel's own lookup
//
// A path relative to a directory descriptor (or the working directory) made of one name, the
// way find, git, tar, ls -l and most directory walkers ask, resolves in the kernel exactly as
// the runtime's own walk would: the directory is already inside the rootfs (or a host tree,
// where the kernel's answer is the right one), and one name has no `..` to climb out and no
// inner symlink to resolve against the wrong root. Only a final symlink that must be followed
// needs the walk (its target belongs to the rootfs), and names the runtime itself stands in
// for. Such calls are answered with the guest's own call: one syscall instead of six (35x the
// native cost before, measured with spikes/regress/bench_stat.c).

/// Whether the kernel can resolve the guest's relative name itself (see above).
fn kernel_name(ptr: usize) -> bool {
    if ptr == 0 {
        return false;
    }
    let mut name = [0u8; 16];
    let mut n = 0;
    loop {
        // SAFETY: the guest passed a NUL-terminated path; reading stops at its NUL.
        let c = unsafe { *((ptr + n) as *const u8) };
        if c == 0 {
            break;
        }
        if c == b'/' {
            return false;
        }
        if n < name.len() {
            name[n] = c;
        }
        n += 1;
        if n > 255 {
            return false;
        }
    }
    let name = &name[..n.min(16)];
    if n > 16 {
        return true; // longer than any name below
    }
    !matches!(
        name,
        b"" | b"." | b".."
            // The rootfs's placeholders for the host trees (ADR-0020).
            | b"dev" | b"proc" | b"sys" | b"storage" | b"sdcard"
            // Android's own trees (ADR-0024).
            | b"system" | b"vendor" | b"apex" | b"odm" | b"product" | b"system_ext" | b"linkerconfig"
            // Names under /proc the runtime stands in for (procfs.rs, proc links).
            | b"cmdline" | b"mounts" | b"mountinfo" | b"uptime" | b"loadavg" | b"stat"
            | b"version" | b"exe" | b"fd" | b"root" | b"cwd"
    )
}

fn mode_is_symlink(mode: u32) -> bool {
    mode & 0o170000 == 0o120000
}

unsafe fn stat_at(ptr: usize, buf: usize, flags: usize, a: [usize; 6]) -> isize {
    let nofollow = flags & AT_SYMLINK_NOFOLLOW as usize != 0;
    let rest = flags & !((AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH) as usize);
    if kernel_name(ptr) {
        let r = sys6(nr::NEWFSTATAT, [a[0], ptr, buf, rest | AT_SYMLINK_NOFOLLOW as usize, 0, 0]);
        // SAFETY: the kernel filled the guest's struct stat.
        let link = r == 0 && mode_is_symlink(unsafe { ((buf + STAT_MODE) as *const u32).read_unaligned() });
        if r == 0 && !(link && !nofollow) {
            // SAFETY: as above.
            unsafe {
                let mode = ((buf + STAT_MODE) as *const u32).read_unaligned();
                if named_on_dir(mode) {
                    own(buf, STAT_UID, false, || special_owner(a[0], ptr));
                } else {
                    own(buf, STAT_UID, special_mode(mode), || owner_by_name(a[0], ptr));
                }
                add_links(buf, false);
            }
            return 0;
        }
        if r != 0 && r != err(Errno::EACCES) {
            return r; // ENOENT, ENOTDIR, ...: the walk would say the same
        }
        // A symlink to follow, or a refusal root may override: the full route below.
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe {
        let stored = core::cell::Cell::new(None);
        let r = with_opath(a[0], ptr, nofollow, nr::NEWFSTATAT, a, |fd| {
            let r = syscall6(
                nr::NEWFSTATAT,
                fd as usize,
                EMPTY.as_ptr() as usize,
                buf,
                rest | AT_EMPTY_PATH as usize,
                0,
                0,
            );
            if r == 0 && owners_on() {
                stored.set(stored_owner(fd));
            }
            r
        });
        if r == 0 {
            let mode = ((buf + STAT_MODE) as *const u32).read_unaligned();
            if named_on_dir(mode) {
                own(buf, STAT_UID, false, || special_owner(a[0], ptr));
            } else {
                // An empty path (AT_EMPTY_PATH) went to the kernel as is: the descriptor's own.
                own(buf, STAT_UID, special_mode(mode), || if empty_name(ptr) { owner_by_name(a[0], ptr) } else { stored.get() });
            }
            add_links(buf, false);
        }
        r
    }
}

// ---------------------------------------------------------------- root's permission override
//
// Real root ignores permission bits (CAP_DAC_OVERRIDE): dpkg creates /etc/sudoers.d/README
// with mode 0440, then reopens it for writing to flush it; installers write into read-only
// files and directories. To the kernel the app is an ordinary user, so these failed with
// EACCES ("unable to open '/etc/sudoers.d/README.dpkg-new': Permission denied" installing
// sudo). For a guest whose filesystem identity is root, a refusal on a file the app owns is
// retried with the missing owner bits added, and the mode restored right after. Files the
// app does not own get no override: real root's power over them cannot be emulated.

/// `st_mode` in `struct stat`.
#[cfg(target_arch = "x86_64")]
const STAT_MODE: usize = 24;
#[cfg(target_arch = "aarch64")]
const STAT_MODE: usize = 16;

/// The mode of the file `fd` refers to, if the app owns it.
fn owned_mode(fd: i32) -> Option<u32> {
    let mut st = [0u8; 256];
    let r = sys6(nr::NEWFSTATAT, [fd as usize, EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]);
    if r != 0 {
        return None;
    }
    let word = |off: usize| u32::from_ne_bytes([st[off], st[off + 1], st[off + 2], st[off + 3]]);
    (word(STAT_UID) == identity::host_uid()).then(|| word(STAT_MODE))
}

// ---------------------------------------------------------------- recorded owners
//
// To the kernel every file is the app's. The owner a guest gives a file (chown) is recorded in
// an extended attribute of its own, `user.lampara.owner` ("uid:gid"), and shown by stat; a file
// without one is root's, as a distribution's files are. A normal user's new files and
// directories are recorded as theirs. Without this a normal user saw every file as their own
// (`ls -l /usr/bin/sudo`: "joseph"; sudo-check tools: "/etc/sudoers is owned by joseph") and
// chown changed nothing. Recording starts with a system's first chown (the marker
// /.lampara/owners): a system that never had one keeps the view below (identity::view_owner).
// Symlinks, FIFOs and sockets cannot hold a user attribute: their owner is recorded on their
// directory (special_place), and one without a record is root's.

const OWNER_XATTR: &[u8] = b"user.lampara.owner\0";
const OWNERS_MARK: &[u8] = b".lampara/owners\0";
/// 0 not looked at yet, 1 off, 2 on (per process: a process started before the first chown
/// keeps the earlier view).
static OWNERS: core::sync::atomic::AtomicU8 = core::sync::atomic::AtomicU8::new(0);

fn owners_on() -> bool {
    use core::sync::atomic::Ordering::Relaxed;
    match OWNERS.load(Relaxed) {
        2 => true,
        1 => false,
        _ => {
            let on = sys6(nr::FACCESSAT, [config().root_fd as usize, OWNERS_MARK.as_ptr() as usize, 0, 0, 0, 0]) == 0;
            OWNERS.store(if on { 2 } else { 1 }, Relaxed);
            on
        }
    }
}

fn owners_enable() {
    if owners_on() {
        return;
    }
    let fd = sys6(nr::OPENAT, [config().root_fd as usize, OWNERS_MARK.as_ptr() as usize, (O_CREAT | O_WRONLY | O_CLOEXEC) as usize, 0o644, 0, 0]);
    if fd >= 0 {
        let _ = sys::close(fd as i32);
        OWNERS.store(2, core::sync::atomic::Ordering::Relaxed);
    }
}

/// The owner recorded on the file `fd` refers to (any descriptor, O_PATH included).
fn stored_owner(fd: i32) -> Option<(u32, u32)> {
    let mut link = PathBuf::new();
    fd_link(fd, &mut link).ok()?;
    let mut v = [0u8; 24];
    let n = sys6(nr::GETXATTR, [link.as_ptr(), OWNER_XATTR.as_ptr() as usize, v.as_mut_ptr() as usize, v.len(), 0, 0]);
    if n <= 0 {
        return None;
    }
    parse_owner(&v[..n as usize])
}

/// "uid:gid".
fn parse_owner(text: &[u8]) -> Option<(u32, u32)> {
    let colon = text.iter().position(|&b| b == b':')?;
    let num = |t: &[u8]| -> Option<u32> {
        if t.is_empty() || t.len() > 10 || !t.iter().all(u8::is_ascii_digit) {
            return None;
        }
        u32::try_from(t.iter().fold(0u64, |v, &b| v * 10 + (b - b'0') as u64)).ok()
    };
    Some((num(&text[..colon])?, num(&text[colon + 1..])?))
}

fn store_owner(fd: i32, uid: u32, gid: u32) -> isize {
    let mut link = PathBuf::new();
    if let Err(e) = fd_link(fd, &mut link) {
        return err(e);
    }
    let mut v = [0u8; 24];
    let mut n = 0;
    for (k, x) in [uid, gid].into_iter().enumerate() {
        if k == 1 {
            v[n] = b':';
            n += 1;
        }
        n += u16_dec_u32(x, &mut v[n..]);
    }
    sys6(nr::SETXATTR, [link.as_ptr(), OWNER_XATTR.as_ptr() as usize, v.as_ptr() as usize, n, 0, 0])
}

fn u16_dec_u32(mut x: u32, out: &mut [u8]) -> usize {
    let mut d = [0u8; 10];
    let mut k = 0;
    loop {
        d[k] = b'0' + (x % 10) as u8;
        k += 1;
        x /= 10;
        if x == 0 {
            break;
        }
    }
    for i in 0..k {
        out[i] = d[k - 1 - i];
    }
    k
}

/// Sockets and FIFOs hold no user attribute: their owner is recorded on their directory, as
/// `user.lampara.owner.<name>` (the engine gives /run/docker.sock to the docker group, as
/// dockerd does).
fn mode_is_sock_or_fifo(mode: u32) -> bool {
    matches!(mode & 0o170000, 0o140000 | 0o010000)
}

/// A socket, FIFO or symlink: its owner is recorded on its directory, never on itself.
fn named_on_dir(mode: u32) -> bool {
    matches!(mode & 0o170000, 0o140000 | 0o010000 | 0o120000)
}

/// An empty path (`AT_EMPTY_PATH`): the call is about `dirfd` itself.
fn empty_name(ptr: usize) -> bool {
    // SAFETY: the guest passed a NUL-terminated path; only its first byte is read.
    ptr != 0 && unsafe { *(ptr as *const u8) } == 0
}

/// "user.lampara.owner.<name>" for the NUL-terminated host name `name`, in `attr`.
fn special_attr(name: &[u8], attr: &mut [u8; 320]) -> bool {
    let prefix = b"user.lampara.owner.";
    if name.is_empty() || prefix.len() + name.len() + 1 > attr.len() {
        return false;
    }
    attr[..prefix.len()].copy_from_slice(prefix);
    attr[prefix.len()..prefix.len() + name.len()].copy_from_slice(name);
    attr[prefix.len() + name.len()] = 0;
    true
}

/// The recorded owner of the socket, FIFO or symlink a descriptor refers to (fstat, or
/// fstatat/statx with an empty path): looked up on its directory, as special_owner does.
fn special_owner_fd(fd: i32) -> Option<(u32, u32)> {
    let mut host = PathBuf::new();
    super::path::fd_path(fd, &mut host).ok()?;
    let b = host.bytes();
    if b.first() != Some(&b'/') {
        return None; // "socket:[n]", "pipe:[n]": no name anywhere
    }
    let slash = b.iter().rposition(|&c| c == b'/')?;
    let mut attr = [0u8; 320];
    if !special_attr(&b[slash + 1..], &mut attr) {
        return None;
    }
    let mut d = PathBuf::new();
    d.push(&b[..slash.max(1)]).ok()?;
    // A host path (the descriptor's own), opened as is: opath takes guest paths.
    let dir = sys6(nr::OPENAT, [AT_FDCWD as isize as usize, d.as_ptr(), (O_PATH | O_DIRECTORY | O_CLOEXEC) as usize, 0, 0, 0]);
    if dir < 0 {
        return None;
    }
    let dir = dir as i32;
    let r = attr_on(dir, &attr);
    let _ = sys::close(dir);
    r
}

/// The "uid:gid" stored as `attr` on the directory `dir`.
fn attr_on(dir: i32, attr: &[u8; 320]) -> Option<(u32, u32)> {
    let mut link = PathBuf::new();
    fd_link(dir, &mut link).ok()?;
    let mut v = [0u8; 24];
    let n = sys6(nr::GETXATTR, [link.as_ptr(), attr.as_ptr() as usize, v.as_mut_ptr() as usize, v.len(), 0, 0]);
    if n <= 0 {
        return None;
    }
    parse_owner(&v[..n as usize])
}

/// A new socket, FIFO or symlink `name` in the directory `dir` (host descriptor and name, as
/// `one` passes them): a normal user's is recorded as theirs; root's needs no record, and a
/// record left by an earlier entry of that name is removed (it would show as that owner's).
fn record_special_creator(dir: usize, name: usize) {
    if !owners_on() || dir as isize as i32 == AT_FDCWD {
        return;
    }
    // SAFETY: `one` passes a NUL-terminated name.
    let n = unsafe { core::ffi::CStr::from_ptr(name as *const core::ffi::c_char) }.to_bytes();
    let mut attr = [0u8; 320];
    if !special_attr(n, &mut attr) {
        return;
    }
    if identity::fs_root() {
        clear_special(dir as i32, &attr);
    } else {
        let (u, g) = identity::fs_ids();
        store_special(dir as i32, &attr, u, g);
    }
}

fn clear_special(dir: i32, attr: &[u8; 320]) {
    let mut link = PathBuf::new();
    if fd_link(dir, &mut link).is_ok() {
        let _ = sys6(nr::REMOVEXATTR, [link.as_ptr(), attr.as_ptr() as usize, 0, 0, 0, 0]);
    }
}

/// The directory of the guest path `dirfd`/`ptr` (O_PATH) and its last name, in `attr` as
/// "user.lampara.owner.<name>".
unsafe fn special_place(dirfd: usize, ptr: usize, attr: &mut [u8; 320]) -> Option<i32> {
    // SAFETY: forwarded.
    let p = unsafe { rooted_at(dirfd, ptr) }.ok()??;
    let b = p.bytes();
    let slash = b.iter().rposition(|&c| c == b'/')?;
    let (dir, name) = (&b[..slash.max(1)], &b[slash + 1..]);
    if !special_attr(name, attr) {
        return None;
    }
    let mut d = PathBuf::new();
    d.push(dir).ok()?;
    opath(&d, false).ok()
}

unsafe fn special_owner(dirfd: usize, ptr: usize) -> Option<(u32, u32)> {
    if empty_name(ptr) {
        return special_owner_fd(dirfd as isize as i32);
    }
    let mut attr = [0u8; 320];
    // SAFETY: forwarded.
    let fd = unsafe { special_place(dirfd, ptr, &mut attr) }?;
    let mut link = PathBuf::new();
    let mut v = [0u8; 24];
    let n = if fd_link(fd, &mut link).is_ok() {
        sys6(nr::GETXATTR, [link.as_ptr(), attr.as_ptr() as usize, v.as_mut_ptr() as usize, v.len(), 0, 0])
    } else {
        -1
    };
    let _ = sys::close(fd);
    if n <= 0 {
        return None;
    }
    parse_owner(&v[..n as usize])
}

/// chown of a socket or FIFO: recorded on its directory. Root's only (a user's own new
/// sockets are recorded as theirs by bind: record_socket_creator).
unsafe fn chown_special(dirfd: usize, ptr: usize, uid: u32, gid: u32) -> isize {
    if !identity::fs_root() {
        return 0;
    }
    let cur = unsafe { special_owner(dirfd, ptr) }.unwrap_or((0, 0));
    let (u, g) = (if uid == u32::MAX { cur.0 } else { uid }, if gid == u32::MAX { cur.1 } else { gid });
    let mut attr = [0u8; 320];
    // SAFETY: forwarded.
    let Some(fd) = (unsafe { special_place(dirfd, ptr, &mut attr) }) else { return 0 };
    owners_enable();
    store_special(fd, &attr, u, g);
    let _ = sys::close(fd);
    0
}

/// A normal user's new file or directory is theirs (root's need no record: that is the default).
fn record_creator(fd: i32) {
    if identity::fs_root() || !owners_on() {
        return;
    }
    let (u, g) = identity::fs_ids();
    let _ = store_owner(fd, u, g);
}

fn mode_is_regular_or_dir(mode: u32) -> bool {
    matches!(mode & 0o170000, 0o100000 | 0o040000)
}

/// `chown` on the file `fd` refers to: the owner recorded, the set-user-ID bit (and set-group-ID
/// with group execute) cleared on a regular file, as Linux does on every chown. Root may give a
/// file to anyone; a normal user only regroup their own. The phone's own files (not the app's)
/// and files that cannot hold the record keep the earlier answer: success, nothing changed.
fn chown_fd(fd: i32, uid: u32, gid: u32) -> isize {
    let mut st = [0u8; 256];
    if sys6(nr::NEWFSTATAT, [fd as usize, EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) != 0 {
        return 0;
    }
    let word = |off: usize| u32::from_ne_bytes([st[off], st[off + 1], st[off + 2], st[off + 3]]);
    let mode = word(STAT_MODE);
    if word(STAT_UID) != identity::host_uid() || !mode_is_regular_or_dir(mode) {
        return 0;
    }
    let cur = if owners_on() { stored_owner(fd).unwrap_or((0, 0)) } else { (0, 0) };
    let new_u = if uid == u32::MAX { cur.0 } else { uid };
    let new_g = if gid == u32::MAX { cur.1 } else { gid };
    if !identity::fs_root() {
        let (me, _) = identity::fs_ids();
        if cur.0 != me || new_u != cur.0 {
            return err(Errno::EPERM);
        }
    }
    owners_enable();
    if store_owner(fd, new_u, new_g) < 0 {
        return 0; // no extended attributes here: as before, the change is not kept
    }
    if mode & 0o170000 == 0o100000 && (uid != u32::MAX || gid != u32::MAX) && mode & 0o6000 != 0 {
        let mut m = mode & !0o4000;
        if mode & 0o010 != 0 {
            m &= !0o2000;
        }
        let _ = chmod_fd(fd, m);
    }
    0
}

/// Terminal requests (the filter traps TCGETS 0x5401 .. 0x545F alone: isatty, window size,
/// settings, the controlling process group). On something that is not a terminal (a pipe, a
/// file, /dev/null, a socket) Linux answers ENOTTY, which programs expect and pass over:
/// shells, su, init programs, `isatty` callers that check errno. Android's policy refuses
/// these requests to apps there with EACCES instead, which they take as a failure: tini, the
/// init of many container images, stopped with "tcsetpgrp failed: Permission denied" whenever
/// its input was not a terminal. A character device (a terminal, or one that may be) keeps
/// the kernel's answer.
fn terminal_ioctl(a: [usize; 6]) -> isize {
    let r = pass(nr::IOCTL, a);
    if r != err(Errno::EACCES) {
        return r;
    }
    let mut st = [0u8; 256];
    if sys6(nr::NEWFSTATAT, [a[0], EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) != 0 {
        return r;
    }
    let mode = u32::from_ne_bytes([st[STAT_MODE], st[STAT_MODE + 1], st[STAT_MODE + 2], st[STAT_MODE + 3]]);
    if mode & 0o170000 == 0o020000 {
        return r;
    }
    err(Errno::ENOTTY)
}

/// A write a read-only path refuses (`LAMPARA_RO`: `--read-only`, read-only volumes).
unsafe fn refused_ro(dirfd: usize, ptr: usize) -> bool {
    if !super::path::read_only_active() {
        return false;
    }
    // SAFETY: forwarded.
    match unsafe { rooted_at(dirfd, ptr) } {
        Ok(Some(p)) => super::path::read_only(p.bytes()),
        _ => false,
    }
}

// The container's hostname (LAMPARA_HOSTNAME), answered by uname: `hostname` and
// gethostname() in a container name the container, as Docker's UTS namespace does.
const HOSTNAME_MAX: usize = 64;
static HOSTNAME_LEN: core::sync::atomic::AtomicUsize = core::sync::atomic::AtomicUsize::new(0);
struct Hostname(core::cell::UnsafeCell<[u8; HOSTNAME_MAX]>);
// SAFETY: written only by set_hostname, before the guest runs; read-only afterwards.
unsafe impl Sync for Hostname {}
static HOSTNAME: Hostname = Hostname(core::cell::UnsafeCell::new([0; HOSTNAME_MAX]));

pub fn set_hostname(text: &[u8]) {
    let n = text.len().min(HOSTNAME_MAX - 1);
    // SAFETY: see `Hostname`.
    unsafe { (&mut *HOSTNAME.0.get())[..n].copy_from_slice(&text[..n]) };
    HOSTNAME_LEN.store(n, core::sync::atomic::Ordering::Relaxed);
}

/// `uname(buf)`, its nodename (the second of six 65-byte fields) the container's own.
fn uname(a: [usize; 6]) -> isize {
    let r = pass(nr::UNAME, a);
    let n = HOSTNAME_LEN.load(core::sync::atomic::Ordering::Relaxed);
    if r == 0 && n > 0 && a[0] != 0 {
        // SAFETY: the kernel just filled the guest's struct utsname; the field holds 65 bytes.
        unsafe {
            let field = (a[0] + 65) as *mut u8;
            core::ptr::copy_nonoverlapping((&*HOSTNAME.0.get()).as_ptr(), field, n);
            core::ptr::write_bytes(field.add(n), 0, 65 - n);
        }
    }
    r
}

/// `fchownat(dirfd, path, uid, gid, flags)`.
unsafe fn chown_at(dirfd: usize, ptr: usize, uid: usize, gid: usize, flags: usize) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(dirfd, ptr) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed `ptr` as a path argument of the trapped call.
    if flags & AT_EMPTY_PATH as usize != 0 && (ptr == 0 || unsafe { *(ptr as *const u8) } == 0) {
        return chown_fd(dirfd as i32, uid as u32, gid as u32);
    }
    let nofollow = flags & AT_SYMLINK_NOFOLLOW as usize != 0;
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    match unsafe { rooted_at(dirfd, ptr) } {
        Ok(Some(p)) => match opath(&p, nofollow) {
            Ok(fd) => {
                let mut st = [0u8; 256];
                let sock = sys6(nr::NEWFSTATAT, [fd as usize, EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) == 0
                    && named_on_dir(u32::from_ne_bytes([st[STAT_MODE], st[STAT_MODE + 1], st[STAT_MODE + 2], st[STAT_MODE + 3]]));
                let r = if sock {
                    // SAFETY: forwarded.
                    unsafe { chown_special(dirfd, ptr, uid as u32, gid as u32) }
                } else {
                    chown_fd(fd, uid as u32, gid as u32)
                };
                let _ = sys::close(fd);
                r
            }
            Err(e) => err(e),
        },
        // The phone's own trees (/dev/pts: sudo gives the command's terminal to the user): the
        // kernel refuses an app any chown there; answered as before, done.
        Ok(None) => 0,
        Err(e) => err(e),
    }
}

/// chmod through the descriptor's /proc link (an O_PATH descriptor takes no fchmod).
fn chmod_fd(fd: i32, mode: u32) -> isize {
    let mut link = PathBuf::new();
    match fd_link(fd, &mut link) {
        Ok(()) => sys6(nr::FCHMODAT, [AT_FDCWD as isize as usize, link.as_ptr(), (mode & 0o7777) as usize, 0, 0, 0]),
        Err(e) => err(e),
    }
}

/// Runs `retry` with `need` owner bits added to the app-owned file `fd`, then restores its
/// mode. Answers EACCES when there is nothing root could override here.
fn as_root(fd: i32, need: u32, retry: impl FnOnce() -> Result<i32, Errno>) -> Result<i32, Errno> {
    let Some(mode) = owned_mode(fd) else {
        return Err(Errno::EACCES);
    };
    if mode & need == need {
        return Err(Errno::EACCES); // refused for another reason (a directory on the way)
    }
    if chmod_fd(fd, mode | need) != 0 {
        return Err(Errno::EACCES);
    }
    let r = retry();
    let _ = chmod_fd(fd, mode);
    r
}

/// Opens a program to load it (the loader's image, the `#!` check of an exec). The kernel runs
/// a file its caller may execute without reading it: Fedora and Rocky ship sudo as
/// `---s--x--x`, and a normal user's `sudo` failed with "Permission denied". The loader has to
/// read a program to load it, so an executable the app owns but cannot read is opened with
/// the owner's read bit added for the one call (`as_root`), for any guest identity: running
/// it is what its mode allows. Nothing else gains read access.
pub fn open_program(root: i32, path: &core::ffi::CStr) -> Result<i32, Errno> {
    match open_in_root(root, path, O_RDONLY | O_CLOEXEC, 0) {
        Err(Errno::EACCES) => {}
        r => return r,
    }
    let p = open_in_root(root, path, O_PATH | O_CLOEXEC, 0)?;
    let r = match owned_mode(p) {
        Some(mode) if mode & 0o111 != 0 => as_root(p, 0o400, || open_in_root(root, path, O_RDONLY | O_CLOEXEC, 0)),
        _ => Err(Errno::EACCES),
    };
    let _ = sys::close(p);
    r
}

/// `open` as root would succeed: the file's own permissions, or (creating a file) its
/// directory's, are lifted for the one call.
fn open_as_root(t: &PathBuf, flags: u32, mode: u32) -> Result<i32, Errno> {
    let root = config().root_fd;
    let retry = || open_in_root(root, t.as_cstr(), flags, mode);
    let acc = flags & O_ACCMODE;
    let mut need = 0;
    if acc == O_RDONLY || acc == O_RDWR {
        need |= 0o400;
    }
    if acc == O_WRONLY || acc == O_RDWR || flags & O_TRUNC != 0 {
        need |= 0o200;
    }
    match opath(t, flags & O_NOFOLLOW != 0) {
        Ok(fd) => {
            let r = as_root(fd, need, retry);
            let _ = sys::close(fd);
            r
        }
        Err(Errno::ENOENT) if flags & O_CREAT != 0 => {
            // A new file in a directory root may write but the app may not.
            let b = t.bytes();
            let cut = b.iter().rposition(|&c| c == b'/').unwrap_or(0);
            let mut parent = PathBuf::new();
            parent.push(if cut == 0 { b"/" } else { &b[..cut] })?;
            let dir = opath(&parent, false)?;
            let r = as_root(dir, 0o300, retry);
            let _ = sys::close(dir);
            r
        }
        Err(_) => Err(Errno::EACCES),
    }
}

/// Offsets of the owner fields: `struct stat` (uid, then gid) and `struct statx`.
#[cfg(target_arch = "x86_64")]
const STAT_UID: usize = 28;
#[cfg(target_arch = "aarch64")]
const STAT_UID: usize = 24;
const STATX_UID: usize = 20;

/// Rewrites the uid and gid at `buf + off` (gid follows uid) as the guest sees owners.
/// SAFETY: `buf` is a stat/statx result the kernel just filled.
unsafe fn own(buf: usize, off: usize, special: bool, stored: impl FnOnce() -> Option<(u32, u32)>) {
    let p = (buf + off) as *mut u32;
    // SAFETY: see above; both fields lie inside the structure.
    unsafe {
        let (uid, gid) = (p.read_unaligned(), p.add(1).read_unaligned());
        // The app's files, once a system records owners: the recorded owner, else root's
        // (symlinks, FIFOs and sockets hold no record).
        let (u, g) = if uid == identity::host_uid() && owners_on() {
            if special { (0, 0) } else { stored().unwrap_or((0, 0)) }
        } else {
            identity::view_owner(uid, gid)
        };
        p.write_unaligned(u);
        p.add(1).write_unaligned(g);
    }
}

/// The recorded owner of the guest's `dirfd`/`name` (a name the kernel resolves itself).
fn owner_by_name(dirfd: usize, name: usize) -> Option<(u32, u32)> {
    if empty_name(name) {
        // fstatat/statx(fd, "", AT_EMPTY_PATH), as Node and Bun do fstat: the descriptor's
        // own file. Opened by name, "" failed and every such file showed as root's (Claude
        // Code: "Temp directory /tmp/claude-1000 is owned by uid 0, expected 1000").
        if dirfd as isize as i32 != AT_FDCWD {
            return stored_owner(dirfd as i32);
        }
        return owner_by_name(dirfd, b".\0".as_ptr() as usize);
    }
    // One call by name: opening the file, reading the record through /proc and closing it were
    // three, half the cost of every stat relative to a directory (spikes/regress/bench_stat.c).
    let mut path = PathBuf::new();
    let at = if dirfd as isize as i32 == AT_FDCWD {
        name
    } else {
        fd_link(dirfd as i32, &mut path).ok()?;
        // SAFETY: the guest's NUL-terminated name (`kernel_name` read it).
        let n = unsafe { core::ffi::CStr::from_ptr(name as *const core::ffi::c_char) }.to_bytes();
        path.push(b"/").and_then(|_| path.push(n)).ok()?;
        path.as_ptr()
    };
    let mut v = [0u8; 24];
    let n = sys6(nr::LGETXATTR, [at, OWNER_XATTR.as_ptr() as usize, v.as_mut_ptr() as usize, v.len(), 0, 0]);
    if n <= 0 {
        return None;
    }
    parse_owner(&v[..n as usize])
}

/// Neither a regular file nor a directory: no user attribute is possible.
fn special_mode(mode: u32) -> bool {
    !mode_is_regular_or_dir(mode)
}

unsafe fn statx_at(a: [usize; 6]) -> isize {
    if !have(Feature::Statx) {
        return err(Errno::ENOSYS); // glibc falls back to newfstatat
    }
    let flags = a[2];
    let nofollow = flags & AT_SYMLINK_NOFOLLOW as usize != 0;
    let rest = flags & !((AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH) as usize);
    if kernel_name(a[1]) {
        // struct statx: stx_mode (u16) at 28; the kernel fills it whenever it is asked for
        // anything (STATX_TYPE is always returned).
        let r = sys6(nr::STATX, [a[0], a[1], rest | AT_SYMLINK_NOFOLLOW as usize, a[3], a[4], 0]);
        // SAFETY: the kernel filled the guest's struct statx.
        let link = r == 0 && mode_is_symlink(unsafe { ((a[4] + 28) as *const u16).read_unaligned() } as u32);
        if r == 0 && !(link && !nofollow) {
            // SAFETY: as above.
            unsafe {
                let mode = ((a[4] + 28) as *const u16).read_unaligned() as u32;
                if named_on_dir(mode) {
                    own(a[4], STATX_UID, false, || special_owner(a[0], a[1]));
                } else {
                    own(a[4], STATX_UID, special_mode(mode), || owner_by_name(a[0], a[1]));
                }
                add_links(a[4], true);
            }
            return 0;
        }
        if r != 0 && r != err(Errno::EACCES) {
            return r;
        }
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; the syscall reads or
    // writes them exactly as the guest's own call would.
    unsafe {
        let stored = core::cell::Cell::new(None);
        let r = with_opath(a[0], a[1], nofollow, nr::STATX, a, |fd| {
            let r = syscall6(
                nr::STATX,
                fd as usize,
                EMPTY.as_ptr() as usize,
                rest | AT_EMPTY_PATH as usize,
                a[3],
                a[4],
                0,
            );
            if r == 0 && owners_on() {
                stored.set(stored_owner(fd));
            }
            r
        });
        if r == 0 {
            let mode = ((a[4] + 28) as *const u16).read_unaligned() as u32;
            if named_on_dir(mode) {
                own(a[4], STATX_UID, false, || special_owner(a[0], a[1]));
            } else {
                // An empty path (AT_EMPTY_PATH) went to the kernel as is: the descriptor's own.
                own(a[4], STATX_UID, special_mode(mode), || if empty_name(a[1]) { owner_by_name(a[0], a[1]) } else { stored.get() });
            }
            add_links(a[4], true);
        }
        r
    }
}

unsafe fn access_at(ptr: usize, mode: usize, flags: usize, number: usize, a: [usize; 6]) -> isize {
    let nofollow = flags & AT_SYMLINK_NOFOLLOW as usize != 0;
    let rest = flags & !((AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH) as usize);
    let check = |fd: i32| -> isize {
        // SAFETY: syscalls on our descriptor or the guest's, with our own buffers.
        unsafe {
            let r = if have_faccessat2() {
                syscall6(
                    nr::FACCESSAT2,
                    fd as usize,
                    EMPTY.as_ptr() as usize,
                    mode,
                    rest | AT_EMPTY_PATH as usize,
                    0,
                    0,
                )
            } else {
                // Before Linux 5.8: check through the descriptor's /proc link, which the
                // kernel resolves to the very file the descriptor holds.
                let mut link = PathBuf::new();
                match fd_link(fd, &mut link) {
                    Ok(()) => syscall6(
                        nr::FACCESSAT,
                        AT_FDCWD as isize as usize,
                        link.as_ptr(),
                        mode,
                        0,
                        0,
                        0,
                    ),
                    Err(e) => err(e),
                }
            };
            if r == err(Errno::EACCES) && identity::fs_root() {
                access_as_root(fd, mode as u32).map_or_else(err, |_| 0)
            } else {
                r
            }
        }
    };
    // faccessat2(fd, "", mode, AT_EMPTY_PATH): the descriptor's own file. Answered here, not
    // passed through: where Android refuses faccessat2, the /proc-link check above stands in.
    if flags & AT_EMPTY_PATH as usize != 0 && empty_path(ptr) && a[0] as i32 != AT_FDCWD {
        return check(a[0] as i32);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe { with_opath(a[0], ptr, nofollow, number, a, check) }
}

/// Whether the guest's path argument is the empty string.
fn empty_path(ptr: usize) -> bool {
    // SAFETY: the guest passed a NUL-terminated path; its first byte is readable.
    ptr != 0 && unsafe { *(ptr as *const u8) } == 0
}

/// `access` as root answers it for a file the app owns: reading and writing are always
/// allowed; executing needs an execute bit somewhere, or a directory.
fn access_as_root(fd: i32, mode: u32) -> Result<(), Errno> {
    const X_OK: u32 = 1;
    const S_IFMT: u32 = 0o170000;
    const S_IFDIR: u32 = 0o040000;
    let m = owned_mode(fd).ok_or(Errno::EACCES)?;
    if mode & X_OK != 0 && m & S_IFMT != S_IFDIR && m & 0o111 == 0 {
        return Err(Errno::EACCES);
    }
    Ok(())
}

unsafe fn readlink_at(ptr: usize, buf: usize, size: usize, _number: usize, a: [usize; 6]) -> isize {
    // /proc/self/exe names the guest program, not the loader.
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    if let Ok(p) = unsafe { PathBuf::from_guest(ptr) } {
        if p.bytes() == b"/proc/self/exe" {
            return copy_out(config().exe.bytes(), buf, size, false);
        }
        if p.bytes().starts_with(b"/proc/") {
            return proc_link(p.as_cstr().as_ptr() as usize, p.bytes(), buf, size);
        }
    }
    // Resolve the parent and read the link by name: a non-link then answers EINVAL, as
    // glibc's realpath expects (an empty name on an O_PATH descriptor answers ENOENT).
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe {
        one(a[0], ptr, false, |d, n| {
            sys6(nr::READLINKAT, [d, n, buf, size, 0, 0])
        })
    }
}

/// A `/proc` link (`cwd`, `root`, `fd/N`, `exe` of any process) as the guest sees it: host
/// paths inside the rootfs lose the rootfs prefix, and a process running under the loader
/// names its guest program as `exe` (so `pidof`, `lsof` and `realpath /proc/self/fd/N`
/// see Ubuntu's paths, not `/data/data/...`).
/// `/proc/self/fd`, `/proc/thread-self/fd` or `/proc/<this process>/fd` (a trailing `/` too).
fn own_fd_dir(p: &[u8]) -> bool {
    let p = p.strip_suffix(b"/").unwrap_or(p);
    if p == b"/proc/self/fd" || p == b"/proc/thread-self/fd" {
        return true;
    }
    let Some(d) = p.strip_prefix(b"/proc/").and_then(|r| r.strip_suffix(b"/fd")) else {
        return false;
    };
    !d.is_empty() && d.len() <= 9 && d.iter().all(u8::is_ascii_digit)
        && d.iter().fold(0usize, |v, &c| v * 10 + (c - b'0') as usize) as isize == sys6(nr::GETPID, [0; 6])
}

/// A just-opened listing of the process's own descriptors, moved where its getdents64 traps
/// (filter::FD_DIR_*). Programs that close every descriptor they list, until none is left,
/// spun forever on the runtime's root descriptor, which cannot be closed (pacman did).
fn fd_dir(fd: isize, flags: usize) -> isize {
    const F_DUPFD: usize = 0;
    const F_DUPFD_CLOEXEC: usize = 1030;
    let cmd = if flags & O_CLOEXEC as usize != 0 { F_DUPFD_CLOEXEC } else { F_DUPFD };
    let moved = sys6(nr::FCNTL, [fd as usize, cmd, super::filter::FD_DIR_LO as usize, 0, 0, 0]);
    if moved < 0 || moved as u32 >= super::filter::FD_DIR_HI {
        if moved >= 0 {
            let _ = sys::close(moved as i32);
        }
        return fd; // range full: unfiltered
    }
    let _ = sys::close(fd as i32);
    moved
}

/// getdents64 on an own-fd listing: the entries without the runtime's descriptors.
fn fd_dir_entries(a: [usize; 6]) -> isize {
    let hidden = super::ROOT_FD_NAME;
    loop {
        let n = sys6(nr::GETDENTS64, a);
        if n <= 0 {
            return n;
        }
        // struct linux_dirent64: d_ino u64, d_off i64, d_reclen u16, d_type u8, d_name.
        // SAFETY: the kernel just wrote n bytes of entries into the guest's buffer.
        let buf = unsafe { core::slice::from_raw_parts_mut(a[1] as *mut u8, n as usize) };
        let (mut read, mut write) = (0usize, 0usize);
        while read + 19 <= buf.len() {
            let len = u16::from_ne_bytes([buf[read + 16], buf[read + 17]]) as usize;
            if len < 19 || read + len > buf.len() {
                break;
            }
            let name = &buf[read + 19..read + len];
            let name = &name[..name.iter().position(|&b| b == 0).unwrap_or(name.len())];
            if name != hidden {
                buf.copy_within(read..read + len, write);
                write += len;
            }
            read += len;
        }
        if write > 0 || read == 0 {
            return write as isize;
        }
        // Only hidden entries in this batch: read on, so 0 still means the end.
    }
}

/// `/proc/self/exe`, `/proc/thread-self/exe` or `/proc/<this process>/exe`.
fn own_exe(p: &[u8]) -> bool {
    if p == b"/proc/self/exe" || p == b"/proc/thread-self/exe" {
        return true;
    }
    let Some(d) = p.strip_prefix(b"/proc/").and_then(|r| r.strip_suffix(b"/exe")) else {
        return false;
    };
    if d.is_empty() || d.len() > 9 || !d.iter().all(u8::is_ascii_digit) {
        return false;
    }
    let pid = d.iter().fold(0usize, |v, &c| v * 10 + (c - b'0') as usize);
    pid as isize == sys6(nr::GETPID, [0; 6])
}

fn proc_link(host_path: usize, guest_path: &[u8], buf: usize, size: usize) -> isize {
    let mut target = [0u8; 4096];
    let n = sys6(nr::READLINKAT, [AT_FDCWD as usize, host_path, target.as_mut_ptr() as usize, target.len(), 0, 0]);
    if n < 0 {
        return n;
    }
    let link = &target[..n as usize];
    let root = super::root_path().bytes();
    if link == config().loader.bytes() {
        let pid = guest_path
            .strip_prefix(b"/proc/")
            .and_then(|r| r.strip_suffix(b"/exe"))
            .filter(|d| !d.is_empty() && d.len() <= 9 && d.iter().all(u8::is_ascii_digit))
            .map(|d| d.iter().fold(0u32, |v, &c| v * 10 + (c - b'0') as u32));
        if let Some(pid) = pid {
            let mut prog = PathBuf::new();
            let mut raw = [0u8; 4096];
            let len = procfs::program_of(pid, &mut raw);
            if len > 0 && prog.push(&raw[..len]).is_ok() {
                // Resolved like the kernel's own answer (symlinks followed), as for self.
                if let Ok(fd) = open_in_root(config().root_fd, prog.as_cstr(), O_PATH | O_CLOEXEC, 0) {
                    let mut host = PathBuf::new();
                    let found = super::path::fd_path(fd, &mut host);
                    let _ = sys::close(fd);
                    if found.is_ok() {
                        if let Some(g) = to_guest(root, host.bytes()) {
                            return copy_out(g, buf, size, false);
                        }
                    }
                }
                return copy_out(prog.bytes(), buf, size, false);
            }
        }
    } else if config().android {
        // An Android program sees host paths (ADR-0024): its linker resolves its own path
        // through /proc/self/fd to choose its library namespaces.
        return copy_out(link, buf, size, false);
    } else {
        // Inside the root or a container's mount: the guest's name for it.
        let mut g = PathBuf::new();
        if super::path::push_guest(link, &mut g) {
            let _ = root;
            return copy_out(g.bytes(), buf, size, false);
        }
    }
    copy_out(link, buf, size, false)
}

/// Copies `bytes` to guest memory: readlink style (truncate, no NUL) or getcwd style (NUL,
/// `ERANGE` if it does not fit; returns the length including the NUL).
fn copy_out(bytes: &[u8], buf: usize, size: usize, nul: bool) -> isize {
    let need = bytes.len() + nul as usize;
    let n = if nul {
        if size < need {
            return err(Errno::ERANGE);
        }
        bytes.len()
    } else {
        bytes.len().min(size)
    };
    // SAFETY: the guest gave a buffer of `size` bytes; we write at most that many.
    unsafe {
        core::ptr::copy_nonoverlapping(bytes.as_ptr(), buf as *mut u8, n);
        if nul {
            *(buf as *mut u8).add(n) = 0;
        }
    }
    if nul {
        need as isize
    } else {
        n as isize
    }
}

unsafe fn chdir(a: [usize; 6]) -> isize {
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    match unsafe { rooted_at(AT_FDCWD as isize as usize, a[0]) } {
        Ok(Some(p)) => match open_in_root(
            config().root_fd,
            p.as_cstr(),
            O_PATH | O_DIRECTORY | O_CLOEXEC,
            0,
        ) {
            Ok(fd) => {
                // SAFETY: fchdir on a descriptor we own.
                let r = unsafe { syscall6(nr::FCHDIR, fd as usize, 0, 0, 0, 0, 0) };
                let _ = sys::close(fd);
                r
            }
            Err(e) => err(e),
        },
        Ok(None) => pass(nr::CHDIR, a),
        Err(e) => err(e),
    }
}

/// The guest's working directory as the guest sees it.
fn guest_cwd(out: &mut PathBuf) -> Result<(), Errno> {
    let mut host = [0u8; PATH_MAX];
    // SAFETY: getcwd writes at most PATH_MAX bytes into `host`.
    let n = sys::check(unsafe {
        syscall6(nr::GETCWD, host.as_mut_ptr() as usize, PATH_MAX, 0, 0, 0, 0)
    })?;
    let host = &host[..n.saturating_sub(1)];
    out.clear();
    if super::path::push_guest(host, out) {
        return Ok(());
    }
    out.push(host)
}

fn getcwd(buf: usize, size: usize) -> isize {
    let mut cwd = PathBuf::new();
    match guest_cwd(&mut cwd) {
        Ok(()) => copy_out(cwd.bytes(), buf, size, true),
        Err(e) => err(e),
    }
}

unsafe fn sigaction(a: [usize; 6]) -> isize {
    if a[0] == 31 {
        // SIGSYS belongs to the runtime: report "default, no handler" and change nothing.
        if a[2] != 0 {
            // SAFETY: the guest passed a struct sigaction to fill.
            unsafe {
                core::ptr::write_bytes(a[2] as *mut u8, 0, core::mem::size_of::<KSigaction>())
            };
        }
        return 0;
    }
    if a[1] == 0 {
        return pass(nr::RT_SIGACTION, a);
    }
    // A handler's mask must not block SIGSYS either: while it runs, the next trapped syscall
    // would meet a blocked SIGSYS and the kernel would kill the process (procps blocks every
    // signal in its SIGPIPE handler, so `ps | head` died with "Bad system call").
    // SAFETY: the guest passed a struct sigaction to read; the kernel gets a copy without SIGSYS.
    let mut act = unsafe { (a[1] as *const KSigaction).read_unaligned() };
    act.mask &= !SIGSYS_BIT;
    // SAFETY: as the guest's call, with the copy in place of the guest's struct.
    unsafe {
        syscall6(
            nr::RT_SIGACTION,
            a[0],
            &act as *const KSigaction as usize,
            a[2],
            a[3],
            0,
            0,
        )
    }
}

/// A netlink socket (the filter traps no other family). The audit family is answered as by a
/// kernel built without audit (EPROTONOSUPPORT), which libaudit and every PAM module treat as
/// "no auditing here". Android's SELinux refuses it to apps (EACCES); with the guest's
/// identity root, libaudit took that as a failure: `su` ended with "System error".
fn netlink_socket(a: [usize; 6]) -> isize {
    const NETLINK_AUDIT: usize = 9;
    if a[2] as u32 as usize == NETLINK_AUDIT {
        return err(Errno::EPROTONOSUPPORT);
    }
    super::netlink::socket(a) // route sockets get Android 11+'s refusals answered (netlink.rs)
}

/// `getsockopt(SO_PEERCRED)` (the filter traps no other option): a Unix socket peer's
/// uid and gid as the guest's identity sees owners. The kernel reports the app's real uid
/// for every peer, while each guest believes it is root: tmux's server refused its own
/// client ("access not allowed"); D-Bus, PostgreSQL peer authentication and screen make the
/// same check.
fn peer_credentials(a: [usize; 6]) -> isize {
    const SOL_SOCKET: usize = 1;
    let r = pass(nr::GETSOCKOPT, a);
    if r == 0 && a[1] as u32 as usize == SOL_SOCKET && a[3] != 0 {
        // struct ucred { pid_t pid; uid_t uid; gid_t gid; }
        // SAFETY: the kernel just filled the guest's buffer with a struct ucred.
        unsafe {
            let len = if a[4] != 0 { (a[4] as *const u32).read_unaligned() } else { 0 };
            if len >= 12 {
                let p = (a[3] + 4) as *mut u32;
                let (u, g) = identity::view_owner(p.read_unaligned(), p.add(1).read_unaligned());
                p.write_unaligned(u);
                p.add(1).write_unaligned(g);
            }
        }
    }
    r
}

/// `sendmsg` with SCM_CREDENTIALS: the guest puts in its own ids (GLib's D-Bus sends
/// getuid(), which is root to the guest), and the kernel refuses any but the sender's real
/// ones with EPERM. XFCE could not reach its settings ("Unable to contact settings server:
/// Error sending credentials: Operation not permitted"). Sent with the app's uid and gid, as
/// the peer then sees them through SO_PEERCRED-style checks; the guest's buffer is restored
/// after. Messages without control data go straight through.
fn send_with_credentials(a: [usize; 6]) -> isize {
    const SOL_SOCKET: i32 = 1;
    const SCM_CREDENTIALS: i32 = 2;
    const HDR: usize = 16; // struct cmsghdr: size_t len; int level; int type;
    let msg = a[1];
    if msg == 0 {
        return pass(nr::SENDMSG, a);
    }
    // struct msghdr (LP64): msg_control at 32, msg_controllen at 40.
    // SAFETY: the guest passed this msghdr to sendmsg; the kernel reads the same fields.
    let (control, len) = unsafe { (((msg + 32) as *const usize).read_unaligned(), ((msg + 40) as *const usize).read_unaligned()) };
    if control == 0 || len < HDR + 12 {
        return pass(nr::SENDMSG, a);
    }
    let mut saved = [(0usize, 0u32, 0u32); 4];
    let mut n = 0;
    let mut off = 0;
    while off + HDR <= len && n < saved.len() {
        // SAFETY: inside the guest's control buffer of `len` bytes, as the kernel walks it.
        let (clen, level, ty) = unsafe {
            let h = control + off;
            ((h as *const usize).read_unaligned(), ((h + 8) as *const i32).read_unaligned(), ((h + 12) as *const i32).read_unaligned())
        };
        if clen < HDR || off + clen > len {
            break;
        }
        if level == SOL_SOCKET && ty == SCM_CREDENTIALS && clen >= HDR + 12 {
            // struct ucred { pid_t pid; uid_t uid; gid_t gid; }
            let ids = (control + off + HDR + 4) as *mut u32;
            // SAFETY: the uid and gid fields of this ucred, in the guest's buffer.
            unsafe {
                saved[n] = (ids as usize, ids.read_unaligned(), ids.add(1).read_unaligned());
                ids.write_unaligned(identity::host_uid());
                ids.add(1).write_unaligned(identity::host_gid());
            }
            n += 1;
        }
        off += (clen + 7) & !7;
    }
    let r = pass(nr::SENDMSG, a);
    for &(p, u, g) in &saved[..n] {
        // SAFETY: restoring the fields written above.
        unsafe {
            (p as *mut u32).write_unaligned(u);
            (p as *mut u32).add(1).write_unaligned(g);
        }
    }
    r
}

/// `close_range` around the root fd: Python's subprocess, `closefrom` and daemons close every
/// descriptor from 3 up, which took the rootfs away (then every path failed).
fn close_range(a: [usize; 6]) -> isize {
    const CLOSE_RANGE_CLOEXEC: usize = 4;
    let (first, last, flags) = (a[0] as u32, a[1] as u32, a[2]);
    let root = config().root_fd as u32;
    if flags & CLOSE_RANGE_CLOEXEC != 0 || root < first || root > last {
        return pass(unified::CLOSE_RANGE, a); // marking close-on-exec is harmless: it already is
    }
    let mut r = 0;
    if first < root {
        r = pass(unified::CLOSE_RANGE, [first as usize, (root - 1) as usize, flags, 0, 0, 0]);
    }
    if r >= 0 && root < last {
        // CLOSE_RANGE_UNSHARE (if asked) already happened in the first call when there was one.
        r = pass(unified::CLOSE_RANGE, [(root + 1) as usize, last as usize, flags, 0, 0, 0]);
    }
    r
}

/// `rt_sigprocmask` on the mask the guest gets back when the handler returns.
///
/// Changing the mask with a real call inside the handler did nothing: sigreturn restores the
/// mask saved at the trap. Every block and unblock was lost, and queries answered with the
/// handler's own mask. bash blocks SIGTTOU while a new job takes the terminal; with the block
/// lost, a job that ran before its parent handed it the terminal got SIGTTOU and stopped
/// ("[1]+ Stopped id" for every command on a phone).
unsafe fn sigprocmask(a: [usize; 6], ctx: *mut u8) -> isize {
    const SIG_BLOCK: usize = 0;
    // SIGKILL and SIGSTOP cannot be blocked; SIGSYS belongs to the runtime.
    const NEVER: u64 = (1 << 8) | (1 << 18) | SIGSYS_BIT;
    if a[1] != 0 && a[3] != 8 {
        return err(Errno::EINVAL); // the kernel's sigset is 8 bytes on both architectures
    }
    // SAFETY: the kernel passes a valid ucontext for SIGSYS.
    let old = unsafe { arch::saved_mask(ctx) };
    if a[1] != 0 {
        // SAFETY: the guest passed a sigset of 8 bytes.
        let set = unsafe { (a[1] as *const u64).read_unaligned() };
        let new = match a[0] {
            SIG_BLOCK => old | set,
            SIG_UNBLOCK => old & !set,
            SIG_SETMASK => set,
            _ => return err(Errno::EINVAL),
        };
        // SAFETY: as above.
        unsafe { arch::set_saved_mask(ctx, new & !NEVER) };
    }
    if a[2] != 0 {
        // SAFETY: the guest passed a writable sigset for the old mask.
        unsafe { (a[2] as *mut u64).write_unaligned(old & !SIGSYS_BIT) };
    }
    0
}

// ---------------------------------------------------------------- filesystem changes

/// One side of a path argument: a directory descriptor and a name pointer for an `*at`
/// call. Absolute guest paths are resolved inside the rootfs (the walk owns `at`);
/// relative ones keep the guest's own descriptor and string.
struct Side {
    dir: usize,
    /// The guest's own string (relative side); a resolved side names `at`'s buffer instead.
    guest_name: usize,
    at: Option<At>,
}

impl Side {
    unsafe fn new(dirfd: usize, ptr: usize, follow: bool) -> Result<Side, Errno> {
        // SAFETY: the guest passed this pointer as a path argument of the trapped call.
        match unsafe { rooted_at(dirfd, ptr) }? {
            Some(p) => {
                let at = resolve(config().root_fd, p.bytes(), follow)?;
                Ok(Side {
                    dir: at.dir as usize,
                    guest_name: 0,
                    at: Some(at),
                })
            }
            None => Ok(Side {
                dir: dirfd,
                guest_name: ptr,
                at: None,
            }),
        }
    }

    /// Read after `Side` has settled in place: the name lives inside `at`.
    fn name(&self) -> usize {
        self.at.as_ref().map_or(self.guest_name, At::name_ptr)
    }

    fn done(self) {
        if let Some(at) = self.at {
            at.release();
        }
    }
}

/// Resolves one path argument and runs `op(dirfd, name)`.
unsafe fn one(
    dirfd: usize,
    ptr: usize,
    follow: bool,
    op: impl Fn(usize, usize) -> isize,
) -> isize {
    // SAFETY: forwarded.
    match unsafe { Side::new(dirfd, ptr, follow) } {
        Ok(side) => {
            let mut r = op(side.dir, side.name());
            if r == err(Errno::EACCES) && identity::fs_root() {
                // Root may change a directory it cannot write (mkdir, unlink, symlink...).
                r = dir_as_root(side.dir, || op(side.dir, side.name()));
            }
            side.done();
            r
        }
        Err(e) => err(e),
    }
}

/// Resolves two path arguments and runs `op(dir1, name1, dir2, name2)`.
unsafe fn two(
    d1: usize,
    p1: usize,
    follow1: bool,
    d2: usize,
    p2: usize,
    op: impl Fn(usize, usize, usize, usize) -> isize,
) -> isize {
    // SAFETY: forwarded.
    let first = match unsafe { Side::new(d1, p1, follow1) } {
        Ok(s) => s,
        Err(e) => return err(e),
    };
    // SAFETY: forwarded.
    let second = match unsafe { Side::new(d2, p2, false) } {
        Ok(s) => s,
        Err(e) => {
            first.done();
            return err(e);
        }
    };
    let call = || op(first.dir, first.name(), second.dir, second.name());
    let mut r = call();
    if r == err(Errno::EACCES) && identity::fs_root() {
        // Root may rename or link between directories it cannot write.
        r = dir_as_root(first.dir, || dir_as_root(second.dir, call));
        if r == err(Errno::EACCES) {
            r = dir_as_root(second.dir, call);
        }
    }
    first.done();
    second.done();
    r
}

/// Runs `retry` with write and search added to the app-owned directory `dir` (a descriptor
/// from a resolved path side), restoring its mode after; EACCES when root has nothing to
/// override there. The guest's own relative directory (AT_FDCWD) is not touched.
fn dir_as_root(dir: usize, retry: impl FnOnce() -> isize) -> isize {
    let fd = dir as isize as i32;
    if fd < 0 {
        return err(Errno::EACCES);
    }
    as_root(fd, 0o300, || {
        let r = retry();
        if r < 0 { Err(Errno((-r) as _)) } else { Ok(r as i32) }
    })
    .map_or_else(err, |v| v as isize)
}

fn sys6(n: usize, a: [usize; 6]) -> isize {
    // SAFETY: arguments assembled by the callers below from the guest's call, with paths
    // replaced by a directory descriptor and name we own.
    unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

unsafe fn mkdirat(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[0], a[1], false, |d, n| {
            let r = sys6(nr::MKDIRAT, [d, n, a[2], 0, 0, 0]);
            if r == 0 && !identity::fs_root() && owners_on() {
                let fd = sys6(nr::OPENAT, [d, n, (O_PATH | O_CLOEXEC | O_NOFOLLOW | O_DIRECTORY) as usize, 0, 0, 0]);
                if fd >= 0 {
                    record_creator(fd as i32);
                    let _ = sys::close(fd as i32);
                }
            }
            r
        })
    }
}

unsafe fn mknodat(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[0], a[1], false, |d, n| {
            let r = sys6(nr::MKNODAT, [d, n, a[2], a[3], 0, 0]);
            let kind = a[2] as u32 & 0o170000;
            if r == 0 && mode_is_sock_or_fifo(kind) {
                record_special_creator(d, n);
            } else if r == 0 && (kind == 0 || kind == 0o100000) && !identity::fs_root() && owners_on() {
                // mknod of a regular file: a normal user's is theirs, as with open's O_CREAT.
                let fd = sys6(nr::OPENAT, [d, n, (O_PATH | O_CLOEXEC | O_NOFOLLOW) as usize, 0, 0, 0]);
                if fd >= 0 {
                    record_creator(fd as i32);
                    let _ = sys::close(fd as i32);
                }
            }
            r
        })
    }
}

unsafe fn unlinkat(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[0], a[1], false, |d, n| {
            let mut ino = 0;
            if links::any() {
                let mut st = [0u8; 256];
                if sys6(nr::NEWFSTATAT, [d, n, st.as_mut_ptr() as usize, AT_SYMLINK_NOFOLLOW as usize, 0, 0]) == 0 {
                    ino = u64::from_le_bytes([st[8], st[9], st[10], st[11], st[12], st[13], st[14], st[15]]);
                }
            }
            let r = sys6(nr::UNLINKAT, [d, n, a[2], 0, 0, 0]);
            if r == 0 && ino != 0 {
                links::removed(ino);
            }
            r
        })
    }
}

/// `fchmodat` (follows links) and `fchmodat2` (Linux 6.6, flags), both through the old
/// `fchmodat` after our own resolution, so the handler never issues a syscall Android may
/// refuse. Linux cannot change a symlink's mode: `AT_SYMLINK_NOFOLLOW` on one is EOPNOTSUPP.
/// A mode change refused for not owning the file, answered as root: an app gets EPERM only on
/// files it does not own (the phone's own: /dev, /sys, shared storage), which a root guest
/// owns in its view, as ownership is faked (identity.rs). The file is unchanged. Package hooks
/// run systemd-tmpfiles, which sets modes on /dev/kvm, /dev/snd/* and /sys/kernel/security/*:
/// each failed, and pacman reported "error: command failed to execute correctly".
fn chmod_as_root(r: isize) -> isize {
    if r == err(Errno::EPERM) && identity::fs_root() { 0 } else { r }
}

unsafe fn fchmodat(a: [usize; 6], with_flags: bool) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: as fchmodat_inner.
    chmod_as_root(unsafe { fchmodat_inner(a, with_flags) })
}

unsafe fn fchmodat_inner(a: [usize; 6], with_flags: bool) -> isize {
    let nofollow = with_flags && a[3] & AT_SYMLINK_NOFOLLOW as usize != 0;
    // fchmodat2(fd, "", mode, AT_EMPTY_PATH): the descriptor's own file (systemd changes
    // modes this way). Reissued as fchmodat it lost the flag: "No such file or directory".
    if with_flags && a[3] & AT_EMPTY_PATH as usize != 0 && empty_path(a[1]) && a[0] as i32 != AT_FDCWD {
        return chmod_fd(a[0] as i32, a[2] as u32);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[0], a[1], !nofollow, |d, n| {
            if nofollow {
                let mut st = [0u8; 256];
                let r = sys6(
                    nr::NEWFSTATAT,
                    [
                        d,
                        n,
                        st.as_mut_ptr() as usize,
                        AT_SYMLINK_NOFOLLOW as usize,
                        0,
                        0,
                    ],
                );
                if r < 0 {
                    return r;
                }
                if stat_is_symlink(&st) {
                    return err(Errno::EOPNOTSUPP);
                }
            }
            sys6(nr::FCHMODAT, [d, n, a[2], 0, 0, 0])
        })
    }
}

/// `st_mode` of a kernel `struct stat` (its offset differs by architecture).
fn stat_mode(st: &[u8; 256]) -> u32 {
    #[cfg(target_arch = "x86_64")]
    const MODE: usize = 24;
    #[cfg(target_arch = "aarch64")]
    const MODE: usize = 16;
    u32::from_le_bytes([st[MODE], st[MODE + 1], st[MODE + 2], st[MODE + 3]])
}

fn stat_is_symlink(st: &[u8; 256]) -> bool {
    stat_mode(st) & 0o170000 == 0o120000
}

unsafe fn utimensat(a: [usize; 6]) -> isize {
    if a[1] == 0 {
        return pass(nr::UTIMENSAT, a); // utimensat(fd, NULL, ...) acts on the descriptor
    }
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) } {
        return err(Errno::EROFS);
    }
    let follow = a[3] & AT_SYMLINK_NOFOLLOW as usize == 0;
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[0], a[1], follow, |d, n| {
            sys6(nr::UTIMENSAT, [d, n, a[2], a[3], 0, 0])
        })
    }
}

/// `statfs(path, buf)`: the filesystem holding the rootfs file, through an `O_PATH` descriptor.
unsafe fn statfs(a: [usize; 6]) -> isize {
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe {
        with_opath(
            AT_FDCWD as isize as usize,
            a[0],
            false,
            nr::STATFS,
            a,
            |fd| sys6(nr::FSTATFS, [fd as usize, a[1], 0, 0, 0, 0]),
        )
    }
}

/// Calls whose path is the first argument and that have no `*at` form (the xattr family):
/// opens the rootfs path as `O_PATH` (without following a final symlink for the `l*` forms),
/// then issues `target` on `/proc/self/fd/N`, which the kernel resolves to that very inode.
unsafe fn via_fd_link(number: usize, a: [usize; 6], nofollow: bool, target: usize) -> isize {
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe {
        with_opath(
            AT_FDCWD as isize as usize,
            a[0],
            nofollow,
            number,
            a,
            |fd| {
                let mut link = PathBuf::new();
                match fd_link(fd, &mut link) {
                    Ok(()) => sys6(target, [link.as_ptr(), a[1], a[2], a[3], a[4], a[5]]),
                    Err(e) => err(e),
                }
            },
        )
    }
}

/// `inotify_add_watch(fd, path, mask)`: watches the rootfs inode. `IN_DONT_FOLLOW` is applied
/// while resolving, then dropped (the /proc link must be followed to reach the inode).
unsafe fn inotify_add_watch(a: [usize; 6]) -> isize {
    const IN_DONT_FOLLOW: usize = 0x0200_0000;
    let nofollow = a[2] & IN_DONT_FOLLOW != 0;
    // SAFETY: the guest passed these pointers as arguments of the trapped call.
    unsafe {
        with_opath(
            AT_FDCWD as isize as usize,
            a[1],
            nofollow,
            nr::INOTIFY_ADD_WATCH,
            a,
            |fd| {
                let mut link = PathBuf::new();
                match fd_link(fd, &mut link) {
                    Ok(()) => sys6(
                        nr::INOTIFY_ADD_WATCH,
                        [a[0], link.as_ptr(), a[2] & !IN_DONT_FOLLOW, 0, 0, 0],
                    ),
                    Err(e) => err(e),
                }
            },
        )
    }
}

/// `bind`/`connect` on a Unix socket with an absolute path: the socket file lives in the
/// rootfs. Abstract sockets (leading NUL), relative paths and other families pass through.
/// Ports below 1024 are privileged, and Android never lets apps use them: nginx and Apache on
/// 80, sshd on 22 failed with EACCES although the guest is root. A refused bind moves to the
/// port plus 8000 (80 -> 8080, 443 -> 8443, 22 -> 8022), with a notice on stderr. A TCP
/// connect to such a port on this machine, where nothing listens, goes to the moved port, so
/// `curl localhost` reaches nginx.
const PORT_SHIFT: u16 = 8000;

/// A container's published ports (mod.rs set_port_map): pairs (inside, outside). Written once
/// at start, before the guest runs; read by the handler.
/// Each pair's protocol: 0 any, 1 TCP ("80:8080/tcp"), 2 UDP ("53:5353/udp").
static PORT_MAP: [core::sync::atomic::AtomicU32; 32] = [const { core::sync::atomic::AtomicU32::new(0) }; 32];
static PORT_PROTO: [core::sync::atomic::AtomicU8; 32] = [const { core::sync::atomic::AtomicU8::new(0) }; 32];

pub fn set_port_map(text: &[u8]) {
    let mut i = 0;
    for pair in text.split(|&b| b == b',') {
        let (pair, proto) = match pair.iter().position(|&b| b == b'/') {
            Some(at) => (&pair[..at], match &pair[at + 1..] {
                b"tcp" => 1u8,
                b"udp" => 2,
                _ => 0,
            }),
            None => (pair, 0),
        };
        let mut it = pair.splitn(2, |&b| b == b':');
        let (Some(a), Some(b)) = (it.next(), it.next()) else { continue };
        let num = |s: &[u8]| -> Option<u16> {
            if s.is_empty() || s.len() > 5 || !s.iter().all(u8::is_ascii_digit) {
                return None;
            }
            let v = s.iter().fold(0u32, |v, d| v * 10 + (d - b'0') as u32);
            (v > 0 && v <= 65535).then_some(v as u16)
        };
        if let (Some(inside), Some(outside)) = (num(a), num(b)) {
            if i < PORT_MAP.len() {
                PORT_MAP[i].store((inside as u32) << 16 | outside as u32, core::sync::atomic::Ordering::Relaxed);
                PORT_PROTO[i].store(proto, core::sync::atomic::Ordering::Relaxed);
                i += 1;
            }
        }
    }
}

/// A container's own loopback address, network byte order (0: none; mod.rs set_own_ip).
static OWN_IP: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(0);

pub fn set_own_ip(text: &[u8]) {
    let mut parts = [0u32; 4];
    let mut n = 0;
    for p in text.split(|&b| b == b'.') {
        if n == 4 || p.is_empty() || p.len() > 3 || !p.iter().all(u8::is_ascii_digit) {
            return;
        }
        parts[n] = p.iter().fold(0u32, |v, d| v * 10 + (d - b'0') as u32);
        n += 1;
    }
    if n == 4 && parts[0] == 127 && parts.iter().all(|&v| v < 256) {
        let ip = [parts[0] as u8, parts[1] as u8, parts[2] as u8, parts[3] as u8];
        OWN_IP.store(u32::from_ne_bytes(ip), core::sync::atomic::Ordering::Relaxed);
    }
}

/// A container's address in place of "any" and loopback (bind) or loopback (connect), in
/// `out`; None when this is no container or the address is another one. IPv6: a dual-stack
/// socket gets the container's address v4-mapped; an IPv6-only one, bound beside an IPv4 socket
/// to the same port (nginx: "listen 80" and "listen [::]:80"), gets a private port on ::1, as
/// the container's IPv4 socket carries its traffic.
fn own_address<'a>(fd: usize, number: usize, raw: &[u8], out: &'a mut [u8; 128]) -> Option<&'a [u8]> {
    let own = OWN_IP.load(core::sync::atomic::Ordering::Relaxed);
    if own == 0 {
        return None;
    }
    let own = own.to_ne_bytes();
    let family = u16::from_ne_bytes([raw[0], raw[1]]);
    let bind = number == nr::BIND;
    // A bind to port 0 is a client choosing its local end before it sends (musl's resolver
    // binds every query's socket to any:0): left alone. On the container's loopback address
    // it could reach nothing outside ("can't connect to remote host (1.1.1.1): Invalid
    // argument"): no DNS, no internet in any container.
    if bind && raw.len() >= 4 && raw[2] == 0 && raw[3] == 0 {
        return None;
    }
    if family == 2 && raw.len() >= 16 {
        let a = &raw[4..8];
        let any = a == [0, 0, 0, 0];
        let lo = a == [127, 0, 0, 1];
        if a == HOST_GATEWAY && !bind {
            out[..raw.len()].copy_from_slice(raw);
            out[4..8].copy_from_slice(&[127, 0, 0, 1]);
            return Some(&out[..raw.len()]);
        }
        if !(lo || (any && (bind || number == nr::CONNECT))) {
            return None;
        }
        out[..raw.len()].copy_from_slice(raw);
        out[4..8].copy_from_slice(&own);
        return Some(&out[..raw.len()]);
    }
    if family == 10 && raw.len() >= 28 {
        let a = &raw[8..24];
        let any = a.iter().all(|&b| b == 0);
        let lo = a[..15].iter().all(|&b| b == 0) && a[15] == 1;
        let mapped_lo = a[..10].iter().all(|&b| b == 0) && a[10] == 0xff && a[11] == 0xff && a[12..16] == [127, 0, 0, 1];
        if !(lo || mapped_lo || (any && bind)) {
            return None;
        }
        out[..raw.len()].copy_from_slice(raw);
        if bind && !mapped_lo {
            const IPPROTO_IPV6: usize = 41;
            const IPV6_V6ONLY: usize = 26;
            let mut v6only = 0u32;
            let mut l = 4u32;
            let _ = sys6(nr::GETSOCKOPT, [fd, IPPROTO_IPV6, IPV6_V6ONLY, &mut v6only as *mut u32 as usize, &mut l as *mut u32 as usize, 0]);
            if v6only != 0 {
                out[2..4].copy_from_slice(&[0, 0]); // any port
                out[8..24].copy_from_slice(&[0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1]);
                return Some(&out[..raw.len()]);
            }
        }
        out[8..24].copy_from_slice(&[0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, own[0], own[1], own[2], own[3]]);
        return Some(&out[..raw.len()]);
    }
    None
}

/// The published port for `inside` on socket `fd`, if the container maps it (for its protocol).
fn mapped_port(fd: usize, inside: u16) -> Option<u16> {
    let mut ty = 0u32; // resolved once, only when a mapping names a protocol
    PORT_MAP.iter().zip(PORT_PROTO.iter()).find_map(|(e, p)| {
        let v = e.load(core::sync::atomic::Ordering::Relaxed);
        if v == 0 || (v >> 16) as u16 != inside {
            return None;
        }
        let proto = p.load(core::sync::atomic::Ordering::Relaxed);
        if proto != 0 {
            if ty == 0 {
                const SOL_SOCKET: usize = 1;
                const SO_TYPE: usize = 3;
                let mut tl = 4u32;
                let _ = sys6(nr::GETSOCKOPT, [fd, SOL_SOCKET, SO_TYPE, &mut ty as *mut u32 as usize, &mut tl as *mut u32 as usize, 0]);
            }
            // SOCK_STREAM 1 (TCP), SOCK_DGRAM 2 (UDP).
            if ty & 0xf != proto as u32 {
                return None;
            }
        }
        Some(v as u16)
    })
}

/// 127.255.255.254: the system outside the containers (`host.docker.internal`, Docker's
/// "host-gateway"). A container's connect there reaches the system's own loopback.
const HOST_GATEWAY: [u8; 4] = [127, 255, 255, 254];

/// AF_INET / AF_INET6 address: (port offset, port, is loopback).
fn inet_port(raw: &[u8]) -> Option<(u16, bool)> {
    const AF_INET: u16 = 2;
    const AF_INET6: u16 = 10;
    let family = u16::from_ne_bytes([raw[0], raw[1]]);
    let port = u16::from_be_bytes([raw[2], raw[3]]);
    match family {
        AF_INET if raw.len() >= 16 => Some((port, raw[4] == 127)),
        AF_INET6 if raw.len() >= 28 => {
            let a = &raw[8..24];
            let v6_loop = a[..15].iter().all(|&b| b == 0) && a[15] == 1;
            let mapped_loop = a[..10].iter().all(|&b| b == 0) && a[10] == 0xff && a[11] == 0xff && a[12] == 127;
            Some((port, v6_loop || mapped_loop))
        }
        _ => None,
    }
}

/// The address with its port replaced, in `out` (at most 128 bytes, a sockaddr_storage).
fn with_port<'a>(raw: &[u8], port: u16, out: &'a mut [u8; 128]) -> &'a [u8] {
    let n = raw.len().min(128);
    out[..n].copy_from_slice(&raw[..n]);
    out[2..4].copy_from_slice(&port.to_be_bytes());
    &out[..n]
}

/// A container's own address (127.16.0.0 to 127.254.255.255, ADR-0023; 127.255.255.254 is the
/// host gateway): its reserved ports move by CONTAINER_SHIFT instead, so they never meet the
/// ports published on the system. With +8000, `-p 8080:80` had the engine listening on every
/// address at 8080 and nginx's moved port 80 -> 8080 in use ("Address in use", the container
/// exited). Binding and connecting agree on it from the address alone.
const CONTAINER_SHIFT: u16 = 40000;

fn shift_for(raw: &[u8]) -> u16 {
    let family = u16::from_ne_bytes([raw[0], raw[1]]);
    let a: &[u8] = if family == 2 && raw.len() >= 8 {
        &raw[4..8]
    } else if family == 10 && raw.len() >= 24 && raw[8..18].iter().all(|&b| b == 0) && raw[18] == 0xff && raw[19] == 0xff {
        &raw[20..24]
    } else {
        return PORT_SHIFT;
    };
    if a[0] == 127 && a[1] >= 16 && a[1] != 255 { CONTAINER_SHIFT } else { PORT_SHIFT }
}

fn privileged_port(number: usize, a: [usize; 6], raw: &[u8], port: u16, loopback: bool) -> isize {
    let shifted = port + shift_for(raw);
    let mut buf = [0u8; 128];
    if number == nr::BIND {
        let r = pass(number, a);
        if r != err(Errno::EACCES) {
            return r;
        }
        let moved = with_port(raw, shifted, &mut buf);
        let r2 = sys6(nr::BIND, [a[0], moved.as_ptr() as usize, moved.len(), 0, 0, 0]);
        if r2 == 0 {
            let mut msg = [0u8; 96];
            let mut n = 0;
            for part in [&b"lampara: port "[..], u16_dec(port, &mut [0u8; 5]), b" is reserved on Android; listening on ", u16_dec(shifted, &mut [0u8; 5]), b"\n"] {
                msg[n..n + part.len()].copy_from_slice(part);
                n += part.len();
            }
            let _ = sys::write_all(2, &msg[..n]);
            return 0;
        }
        // The moved port failed too: say why, and return that error (not the original EACCES,
        // which hid it: "Permission denied" when another app already had 8080).
        let why: &[u8] = match r2 {
            r if r == err(Errno::EADDRINUSE) => b" is in use by another program",
            r if r == err(Errno::EACCES) => b" was refused too",
            _ => b" failed",
        };
        let mut msg = [0u8; 128];
        let mut n = 0;
        for part in [&b"lampara: port "[..], u16_dec(port, &mut [0u8; 5]), b" is reserved on Android; port ", u16_dec(shifted, &mut [0u8; 5]), why, b"\n"] {
            msg[n..n + part.len()].copy_from_slice(part);
            n += part.len();
        }
        let _ = sys::write_all(2, &msg[..n]);
        return r2;
    }
    // connect: only TCP to this machine, and only when nothing listens on the port itself.
    const SOL_SOCKET: usize = 1;
    const SO_TYPE: usize = 3;
    const SOCK_STREAM: u32 = 1;
    let mut ty = 0u32;
    let mut tl = 4u32;
    let _ = sys6(nr::GETSOCKOPT, [a[0], SOL_SOCKET, SO_TYPE, &mut ty as *mut u32 as usize, &mut tl as *mut u32 as usize, 0]);
    if !loopback || ty != SOCK_STREAM {
        return pass(number, a);
    }
    let family = u16::from_ne_bytes([raw[0], raw[1]]) as usize;
    const SOCK_CLOEXEC: usize = 0o2_000_000;
    let probe = sys6(nr::SOCKET, [family, SOCK_STREAM as usize | SOCK_CLOEXEC, 0, 0, 0, 0]);
    let mut target = a;
    if probe >= 0 {
        let refused = sys6(nr::CONNECT, [probe as usize, a[1], a[2], 0, 0, 0]) == err(Errno::ECONNREFUSED);
        let _ = sys::close(probe as i32);
        if refused {
            let moved = with_port(raw, shifted, &mut buf);
            target = [a[0], moved.as_ptr() as usize, moved.len(), 0, 0, 0];
            return sys6(nr::CONNECT, target);
        }
    }
    pass(number, target)
}

fn u16_dec(mut v: u16, buf: &mut [u8; 5]) -> &[u8] {
    let mut i = buf.len();
    loop {
        i -= 1;
        buf[i] = b'0' + (v % 10) as u8;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    &buf[i..]
}

unsafe fn unix_address(number: usize, a: [usize; 6]) -> isize {
    const AF_UNIX: u16 = 1;
    const SUN_PATH: usize = 108;
    let (addr, len) = (a[1], a[2]);
    if addr != 0 && len >= 2 {
        const AF_NETLINK: u16 = 16;
        // SAFETY: the guest passed a sockaddr of at least 2 bytes.
        let family = unsafe { (addr as *const u16).read_unaligned() };
        if family == AF_NETLINK && number == nr::BIND {
            if let Some(r) = super::netlink::bind(a) {
                return r;
            }
        }
    }
    if addr != 0 && (16..=128).contains(&len) {
        // SAFETY: the guest passed a sockaddr of `len` bytes.
        let raw = unsafe { core::slice::from_raw_parts(addr as *const u8, len) };
        // A published port binds where it was asked (every address, normally): the system and
        // the network reach it there, at the published port.
        if number == nr::BIND {
            if let Some((port, _)) = inet_port(raw) {
                if let Some(outside) = mapped_port(a[0], port) {
                    let mut buf = [0u8; 128];
                    let moved = with_port(raw, outside, &mut buf);
                    return sys6(number, [a[0], moved.as_ptr() as usize, moved.len(), 0, 0, 0]);
                }
            }
        }
        // A container's own address in place of "any" and loopback (then the rules below).
        let mut own = [0u8; 128];
        let raw: &[u8] = match own_address(a[0], number, raw, &mut own) {
            Some(r) => {
                if number == nr::BIND {
                    // Beside the engine's proxy for a port published as itself (`-p 5678:5678`):
                    // it listens on every address at that port, which includes this one. Both
                    // set SO_REUSEPORT (one app user, so the kernel allows it), and connections
                    // to this exact address come here; others go to the proxy. Without it n8n
                    // stopped on "port 5678 is already in use".
                    const SOL_SOCKET: usize = 1;
                    const SO_REUSEPORT: usize = 15;
                    let one: u32 = 1;
                    let _ = sys6(nr::SETSOCKOPT, [a[0], SOL_SOCKET, SO_REUSEPORT, &one as *const u32 as usize, 4, 0]);
                }
                r
            }
            None => raw,
        };
        let a = [a[0], raw.as_ptr() as usize, raw.len(), a[3], a[4], a[5]];
        if let Some((port, loopback)) = inet_port(raw) {
            // A published container port: bind there, and reach it there from this machine.
            if let Some(outside) = mapped_port(a[0], port) {
                if number == nr::BIND || loopback {
                    let mut buf = [0u8; 128];
                    let moved = with_port(raw, outside, &mut buf);
                    return sys6(number, [a[0], moved.as_ptr() as usize, moved.len(), 0, 0, 0]);
                }
            }
            if port != 0 && port < 1024 {
                return privileged_port(number, a, raw, port, loopback);
            }
            return pass(number, a);
        }
    }
    if addr == 0 || !(3..=2 + SUN_PATH).contains(&len) {
        return pass(number, a);
    }
    // SAFETY: the guest passed a sockaddr of `len` bytes.
    let raw = unsafe { core::slice::from_raw_parts(addr as *const u8, len) };
    if u16::from_ne_bytes([raw[0], raw[1]]) != AF_UNIX || raw[2] == 0 {
        return pass(number, a);
    }
    let path = &raw[2..];
    let path = &path[..path.iter().position(|&b| b == 0).unwrap_or(path.len())];
    if place(path) != Place::Root {
        let r = pass(number, a);
        if r == 0 && number == nr::BIND {
            record_socket_creator(path);
        }
        return r;
    }
    // Resolved inside the root, as every other path: a symlink on the way (Debian's
    // /var/run -> /run) or at the end (/var/run/docker.sock) is followed in the guest's tree.
    // Glued onto the root unresolved, the kernel followed /var/run -> /run on the host and the
    // docker CLI reached the host's own Docker daemon. bind creates the last component, so
    // only the directories are resolved for it.
    let at = match resolve(config().root_fd, path, number == nr::CONNECT) {
        Ok(at) => at,
        Err(e) => return err(e),
    };
    // SAFETY: the resolver's NUL-terminated final component.
    let name = unsafe { core::ffi::CStr::from_ptr(at.name_ptr() as *const core::ffi::c_char) }.to_bytes();
    let mut dir = PathBuf::new();
    let mut target = PathBuf::new();
    let direct = super::path::fd_path(at.dir, &mut dir).is_ok() && dir.bytes().len() + 1 + name.len() < SUN_PATH;
    let built = if direct {
        target.push(dir.bytes()).and_then(|_| target.push(b"/")).and_then(|_| target.push(name))
    } else {
        // Too long for sun_path: the same place through the directory's descriptor.
        fd_link(at.dir, &mut target).and_then(|_| target.push(b"/")).and_then(|_| target.push(name))
    };
    let t = target.bytes();
    if built.is_err() || t.len() >= SUN_PATH {
        at.release();
        return err(Errno::ENAMETOOLONG);
    }
    let mut un = [0u8; 2 + SUN_PATH];
    un[..2].copy_from_slice(&AF_UNIX.to_ne_bytes());
    un[2..2 + t.len()].copy_from_slice(t);
    let r = sys6(number, [a[0], un.as_ptr() as usize, 2 + t.len() + 1, 0, 0, 0]);
    at.release();
    if r == 0 && number == nr::BIND {
        record_socket_creator(path);
    }
    r
}

/// A normal user's new socket is theirs, recorded on its directory as for chown_special:
/// a socket holds no user attribute of its own. Wine's clients refuse a server socket that is
/// not their user's ("socket is not owned by you").
fn record_socket_creator(path: &[u8]) {
    if !owners_on() || path.len() >= 108 {
        return;
    }
    let mut c = [0u8; 109];
    c[..path.len()].copy_from_slice(path);
    let (u, g) = identity::fs_ids();
    let mut attr = [0u8; 320];
    // SAFETY: our own NUL-terminated copy of the guest's socket path.
    let Some(fd) = (unsafe { special_place(AT_FDCWD as isize as usize, c.as_ptr() as usize, &mut attr) }) else { return };
    if identity::fs_root() {
        clear_special(fd, &attr); // root's is the default; an earlier socket's record goes
    } else {
        store_special(fd, &attr, u, g);
    }
    let _ = sys::close(fd);
}

/// Writes "uid:gid" as `attr` (special_place's name) on the directory `fd`.
fn store_special(fd: i32, attr: &[u8; 320], u: u32, g: u32) {
    let mut link = PathBuf::new();
    if fd_link(fd, &mut link).is_ok() {
        let mut v = [0u8; 24];
        let mut n = u16_dec_u32(u, &mut v);
        v[n] = b':';
        n += 1;
        n += u16_dec_u32(g, &mut v[n..]);
        let _ = sys6(nr::SETXATTR, [link.as_ptr(), attr.as_ptr() as usize, v.as_ptr() as usize, n, 0, 0]);
    }
}

/// x86_64 `utimes(path, timeval[2])` and `futimesat(dirfd, path, timeval[2])`, as
/// `utimensat` on the resolved rootfs path (microseconds become nanoseconds).
#[cfg(target_arch = "x86_64")]
unsafe fn utimes_legacy(dirfd: usize, ptr: usize, tv: usize) -> isize {
    let mut ts = [0i64; 4];
    if tv != 0 {
        // SAFETY: the guest passed two struct timeval.
        let t = unsafe { core::slice::from_raw_parts(tv as *const i64, 4) };
        ts = [t[0], t[1] * 1000, t[2], t[3] * 1000];
    }
    let times = if tv == 0 { 0 } else { ts.as_ptr() as usize };
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    unsafe {
        one(dirfd, ptr, true, |d, n| {
            sys6(nr::UTIMENSAT, [d, n, times, 0, 0, 0])
        })
    }
}

/// x86_64 `utime(path, struct utimbuf *)`: whole seconds.
#[cfg(target_arch = "x86_64")]
unsafe fn utime_legacy(a: [usize; 6]) -> isize {
    let mut ts = [0i64; 4];
    if a[1] != 0 {
        // SAFETY: the guest passed a struct utimbuf (actime, modtime).
        let t = unsafe { core::slice::from_raw_parts(a[1] as *const i64, 2) };
        ts = [t[0], 0, t[1], 0];
    }
    let times = if a[1] == 0 { 0 } else { ts.as_ptr() as usize };
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    unsafe {
        one(AT_FDCWD as isize as usize, a[0], true, |d, n| {
            sys6(nr::UTIMENSAT, [d, n, times, 0, 0, 0])
        })
    }
}

unsafe fn truncate(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(AT_FDCWD as isize as usize, a[0]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    match unsafe { rooted_at(AT_FDCWD as isize as usize, a[0]) } {
        Ok(Some(p)) => match open_in_root(config().root_fd, p.as_cstr(), O_WRONLY | O_CLOEXEC, 0) {
            Ok(fd) => {
                let r = sys6(nr::FTRUNCATE, [fd as usize, a[1], 0, 0, 0, 0]);
                let _ = sys::close(fd);
                r
            }
            Err(e) => err(e),
        },
        Ok(None) => pass(nr::TRUNCATE, a),
        Err(e) => err(e),
    }
}

/// `rename`, `renameat` and `renameat2`: `renameat` without flags (both architectures have
/// it), `renameat2` only when flags are asked for and the probe found it usable.
unsafe fn renameat(a: [usize; 6], flags: usize) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[0], a[1]) || refused_ro(a[2], a[3]) } {
        return err(Errno::EROFS);
    }
    let usable = have(Feature::Renameat2);
    if !usable && flags != 0 {
        return err(Errno::EINVAL); // flags need renameat2, as an older kernel would answer
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `two`
    // resolves them and passes our own descriptor and name to the kernel.
    unsafe {
        two(a[0], a[1], false, a[2], a[3], |d1, n1, d2, n2| {
            let old = linkcopy::before_rename(d1, n1);
            let r = if flags == 0 {
                sys6(nr::RENAMEAT, [d1, n1, d2, n2, 0, 0])
            } else {
                sys6(nr::RENAMEAT2, [d1, n1, d2, n2, flags, 0])
            };
            if r == 0 {
                linkcopy::renamed(old, d2, n2);
            }
            r
        })
    }
}

unsafe fn linkat(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[2], a[3]) } {
        return err(Errno::EROFS);
    }
    let follow = a[4] & AT_SYMLINK_FOLLOW as usize != 0;
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `two`
    // resolves them and passes our own descriptor and name to the kernel.
    unsafe {
        two(a[0], a[1], follow, a[2], a[3], |d1, n1, d2, n2| {
            // The guest's flags go to the kernel too. A rootfs source is already resolved, but a
            // host one is not: naming an O_TMPFILE file (Alpine's apk, systemd, glib) links
            // "/proc/self/fd/N" with AT_SYMLINK_FOLLOW; without the flag the kernel links the
            // magic symlink itself and fails with EXDEV.
            let flags = a[4] & (AT_SYMLINK_FOLLOW | AT_EMPTY_PATH) as usize;
            let r = sys6(nr::LINKAT, [d1, n1, d2, n2, flags, 0]);
            if r == err(Errno::EPERM) || r == err(Errno::EACCES) {
                // Android's SELinux policy forbids hard links in app data (ADR-0009): give the
                // new name its own copy instead (of the file the link leads to, when followed).
                copy_as_link(d1, n1, d2, n2, flags)
            } else {
                r
            }
        })
    }
}

/// `st_atim` (then `st_mtim`) in `struct stat`: the same offset on x86_64 and aarch64.
const STAT_ATIM: usize = 72;

/// Makes `d2/n2` a copy of `d1/n1` (contents, mode, owner and times), or a copy of the symlink when the
/// source is one: what a hard link would show, except that later writes are not shared.
fn copy_as_link(d1: usize, n1: usize, d2: usize, n2: usize, flags: usize) -> isize {
    let follow = flags & AT_SYMLINK_FOLLOW as usize != 0;
    let stat_flags = if follow { 0 } else { AT_SYMLINK_NOFOLLOW as usize } | (flags & AT_EMPTY_PATH as usize);
    let mut st = [0u8; 256];
    let r = sys6(
        nr::NEWFSTATAT,
        [
            d1,
            n1,
            st.as_mut_ptr() as usize,
            stat_flags,
            0,
            0,
        ],
    );
    if r < 0 {
        return r;
    }
    let mode = stat_mode(&st);
    match mode & 0o170000 {
        0o120000 => {
            let mut target = [0u8; PATH_MAX];
            let n = sys6(
                nr::READLINKAT,
                [d1, n1, target.as_mut_ptr() as usize, PATH_MAX - 1, 0, 0],
            );
            if n < 0 {
                return n;
            }
            target[n as usize] = 0;
            sys6(nr::SYMLINKAT, [target.as_ptr() as usize, d2, n2, 0, 0, 0])
        }
        0o100000 => {
            let nofollow = if follow { 0 } else { O_NOFOLLOW };
            // SAFETY: n1 is a NUL-terminated name (ours or the guest's).
            let empty = unsafe { *(n1 as *const u8) } == 0;
            let src = if empty && flags & AT_EMPTY_PATH as usize != 0 {
                // linkat(fd, "", ..., AT_EMPTY_PATH): the descriptor's own file, reopened.
                let mut path = [0u8; 32];
                let prefix = b"/proc/self/fd/";
                path[..prefix.len()].copy_from_slice(prefix);
                let digits = u16_dec(d1 as u16, &mut [0u8; 5]).len();
                let mut tmp = [0u8; 5];
                path[prefix.len()..prefix.len() + digits].copy_from_slice(u16_dec(d1 as u16, &mut tmp));
                sys6(nr::OPENAT, [AT_FDCWD as isize as usize, path.as_ptr() as usize, (O_RDONLY | O_CLOEXEC) as usize, 0, 0, 0])
            } else {
                // As root reads it: rpm links each new file while its mode is still 000.
                openat_as_root(d1, n1, (O_RDONLY | O_CLOEXEC | nofollow) as usize, 0o400)
            };
            if src < 0 {
                return src;
            }
            let flags = O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW;
            let dst = sys6(
                nr::OPENAT,
                [d2, n2, flags as usize, (mode & 0o7777) as usize, 0, 0],
            );
            if dst < 0 {
                let _ = sys::close(src as i32);
                return dst;
            }
            let mut r = copy_fd(src as usize, dst as usize);
            if r == 0 {
                r = sys6(
                    nr::FCHMOD,
                    [dst as usize, (mode & 0o7777) as usize, 0, 0, 0, 0],
                ); // past umask
            }
            if r == 0 {
                // What a hard link shares besides its contents: the owner and the times.
                if owners_on() {
                    if let Some((u, g)) = stored_owner(src as i32) {
                        let _ = store_owner(dst as i32, u, g);
                    }
                }
                let mut s2 = [0u8; 256];
                if sys6(nr::NEWFSTATAT, [src as usize, EMPTY.as_ptr() as usize, s2.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) == 0 {
                    // st_atim and st_mtim, adjacent at 72 in both architectures' struct stat.
                    let _ = sys6(nr::UTIMENSAT, [dst as usize, 0, s2[STAT_ATIM..].as_ptr() as usize, 0, 0, 0]);
                }
                links::joined(fd_ino(src as usize), fd_ino(dst as usize));
                // (an AT_EMPTY_PATH source, an O_TMPFILE file, has no name to follow)
                linkcopy::add(d1, n1, d2, n2, if empty { AT_EMPTY_PATH as usize } else { 0 });
            }
            let _ = sys::close(src as i32);
            let _ = sys::close(dst as i32);
            if r < 0 {
                let _ = sys6(nr::UNLINKAT, [d2, n2, 0, 0, 0, 0]);
            }
            r
        }
        // Directories and special files cannot be hard-linked anyway.
        _ => err(Errno::EPERM),
    }
}

/// `openat(d, n, flags)` as root would open it: refused on a file the app owns, it is retried
/// with the owner bits `need` added (as_root, ADR-0013). The runtime's own opens need this
/// where they stand in for a root guest's call: copy_as_link reads the source of a hard link,
/// and rpm (Fedora, openSUSE, Rocky) links every new file while its mode is still 000, so
/// "cpio: link failed" ended installing libX11, icon themes and glibc.
fn openat_as_root(d: usize, n: usize, flags: usize, need: u32) -> isize {
    let r = sys6(nr::OPENAT, [d, n, flags, 0, 0, 0]);
    if r != err(Errno::EACCES) || !identity::fs_root() {
        return r;
    }
    let p = sys6(nr::OPENAT, [d, n, (O_PATH | O_CLOEXEC) as usize | (flags & O_NOFOLLOW as usize), 0, 0, 0]);
    if p < 0 {
        return r;
    }
    let out = as_root(p as i32, need, || {
        let v = sys6(nr::OPENAT, [d, n, flags, 0, 0, 0]);
        if v < 0 { Err(Errno((-v) as u32)) } else { Ok(v as i32) }
    });
    let _ = sys::close(p as i32);
    match out {
        Ok(fd) => fd as isize,
        Err(e) => err(e),
    }
}

/// `setxattr`/`lsetxattr`/`fsetxattr` answered as root: the kernel refuses an app the `security.`
/// namespace (file capabilities: rpm's `cap_set_file` for gstreamer's ptp helper, ping on
/// several systems), which root may set. They could never take effect for an app, so the
/// call succeeds as it would for root, and the file is unchanged.
fn xattr_as_root(r: isize, name: usize) -> isize {
    if r != err(Errno::EPERM) || !identity::fs_root() || name == 0 {
        return r;
    }
    const PREFIX: &[u8] = b"security.";
    // SAFETY: the guest's NUL-terminated attribute name, already read by the kernel.
    let starts = (0..PREFIX.len()).all(|i| unsafe { *((name + i) as *const u8) } == PREFIX[i]);
    if starts { 0 } else { r }
}

/// Capabilities as the guest's identity has them. The app holds none, so a root guest's
/// `capget` showed an empty set and every drop (`capset`, prctl PR_CAPBSET_DROP) failed with
/// EPERM: entrypoints that drop privileges before starting a service (redis's `setpriv
/// --inh-caps=-all`, capsh, s6, systemd's units) stopped with "apply capabilities: Operation
/// not permitted". Root has every capability, and may lower any set: capget shows them all to
/// a root guest, and capset or a capability prctl that the kernel refuses succeeds, changing
/// nothing (the app never had them).
fn capget(a: [usize; 6]) -> isize {
    let r = pass(nr::CAPGET, a);
    if r != 0 || a[1] == 0 || identity::euid() != 0 {
        return r;
    }
    // SAFETY: the header the kernel just read; data: one (v1) or two (v2, v3) 12-byte sets.
    let version = unsafe { (a[0] as *const u32).read_unaligned() };
    let sets = if version == 0x1998_0330 { 1 } else { 2 };
    let full: [u32; 2] = [0xffff_ffff, 0x0000_01ff]; // capabilities 0..40 (CAP_LAST_CAP)
    for i in 0..sets {
        let p = (a[1] + 12 * i) as *mut u32;
        // SAFETY: the guest's data array of `sets` entries (effective, permitted, inheritable).
        unsafe {
            p.write_unaligned(full[i]);
            p.add(1).write_unaligned(full[i]);
        }
    }
    0
}

/// Any guest: a program that kept its capabilities across a change of user (setpriv's
/// PR_SET_KEEPCAPS, then "reactivate capabilities" as the service's user) sets them again
/// as a user other than root, which the kernel allows it.
fn capset(a: [usize; 6]) -> isize {
    let r = pass(nr::CAPSET, a);
    if r == err(Errno::EPERM) { 0 } else { r }
}

fn prctl_caps(a: [usize; 6]) -> isize {
    const PR_CAPBSET_DROP: usize = 24;
    const PR_SET_SECUREBITS: usize = 28;
    const PR_CAP_AMBIENT: usize = 47;
    let r = pass(nr::PRCTL, a);
    if r == err(Errno::EPERM) && identity::euid() == 0 && matches!(a[0], PR_CAPBSET_DROP | PR_SET_SECUREBITS | PR_CAP_AMBIENT) {
        0
    } else {
        r
    }
}

/// Copies made for hard links, kept in step as one file would be (ADR-0009).
///
/// A copy shares no later writes, and installers write after linking: rpm creates a hard-link
/// set's first name empty (mode 000), links the other names to it, and writes the contents and
/// mode through whichever name comes last in the package, then renames every name into place.
/// As copies, all names but one stayed empty (Fedora's libX11-common: an empty Compose and
/// XLC_LOCALE in each of a hundred locale directories). The runtime remembers each copy with
/// the file it was made from (a link group) and each member's state (size, times, mode) as
/// it last left it. On each rename of a member (renaming into place is where installers
/// commit a file), the member that changed since is the one the program wrote through: its
/// contents, mode and times go to every other name, as one shared file would show them.
/// Times can't tell which (installers set them back to the package's), changes can. Per
/// process (rpm unpacks in one); the 512 most recent copies.
mod linkcopy {
    use super::super::path::fd_path;
    use super::{as_root_copy, copy_fd, sys6, stat_mode, nr, sys, PathBuf, AT_FDCWD, O_CLOEXEC, O_NOFOLLOW, O_RDONLY, O_TRUNC, O_WRONLY, AT_EMPTY_PATH};
    use core::sync::atomic::{AtomicBool, AtomicUsize, Ordering::*};

    const SLOTS: usize = 512;
    const MAX: usize = 384;
    static LOCK: AtomicBool = AtomicBool::new(false);
    static USED: AtomicUsize = AtomicUsize::new(0);
    static mut NEXT: usize = 0;
    // Slot i: a copy (COPY) and the member it was made from (ORIG), host paths.
    static mut ORIG: [[u8; MAX]; SLOTS] = [[0; MAX]; SLOTS];
    static mut COPY: [[u8; MAX]; SLOTS] = [[0; MAX]; SLOTS];
    static mut OLEN: [usize; SLOTS] = [0; SLOTS];
    static mut CLEN: [usize; SLOTS] = [0; SLOTS];
    // Each member's state as the runtime last left it: size, mtime s, mtime ns, mode.
    static mut OSEEN: [[u64; 4]; SLOTS] = [[0; 4]; SLOTS];
    static mut CSEEN: [[u64; 4]; SLOTS] = [[0; 4]; SLOTS];

    /// Held for a few stats at most. After a second its holder is a thread this process does
    /// not have (it was forked while another thread held the lock): the lock is taken over.
    fn lock() {
        let mut since = 0;
        while LOCK.compare_exchange_weak(false, true, Acquire, Relaxed).is_err() {
            let now = super::now_ms();
            if since == 0 {
                since = now;
            } else if now - since > 1000 {
                return;
            }
            core::hint::spin_loop();
        }
    }

    fn unlock() {
        LOCK.store(false, Release);
    }

    /// The host path of `d/n` (n relative, or empty for `d` itself), if it fits a slot.
    fn host_path(d: usize, n: usize, out: &mut PathBuf) -> bool {
        if fd_path(d as i32, out).is_err() {
            return false;
        }
        // SAFETY: n is a NUL-terminated name (ours or the guest's).
        let name = unsafe { core::ffi::CStr::from_ptr(n as *const core::ffi::c_char) }.to_bytes();
        if !name.is_empty() && (out.push(b"/").is_err() || out.push(name).is_err()) {
            return false;
        }
        out.bytes().len() < MAX
    }

    pub fn add(d1: usize, n1: usize, d2: usize, n2: usize, flags: usize) {
        if flags & AT_EMPTY_PATH as usize != 0 {
            return; // an O_TMPFILE file: nothing writes to it by name afterwards
        }
        let (mut o, mut c) = (PathBuf::new(), PathBuf::new());
        if !host_path(d1, n1, &mut o) || !host_path(d2, n2, &mut c) {
            return;
        }
        lock();
        // SAFETY: the slots are only touched under LOCK.
        unsafe {
            // A copy of a copy belongs to the first original's group.
            let mut origin = (o.bytes().len(), [0u8; MAX]);
            origin.1[..origin.0].copy_from_slice(o.bytes());
            for i in 0..SLOTS {
                if CLEN[i] == origin.0 && COPY[i][..CLEN[i]] == origin.1[..origin.0] {
                    origin.0 = OLEN[i];
                    origin.1[..origin.0].copy_from_slice(&ORIG[i][..OLEN[i]]);
                    break;
                }
            }
            let i = NEXT % SLOTS;
            NEXT = NEXT.wrapping_add(1);
            ORIG[i][..origin.0].copy_from_slice(&origin.1[..origin.0]);
            OLEN[i] = origin.0;
            COPY[i][..c.bytes().len()].copy_from_slice(c.bytes());
            CLEN[i] = c.bytes().len();
            OSEEN[i] = seen(&cpath(&origin.1[..origin.0]));
            CSEEN[i] = seen(&cpath(c.bytes()));
        }
        unlock();
        USED.fetch_add(1, Relaxed);
    }

    /// The source path of a rename, when copies are tracked (else nothing is computed).
    pub fn before_rename(d1: usize, n1: usize) -> Option<PathBuf> {
        if USED.load(Relaxed) == 0 {
            return None;
        }
        let mut p = PathBuf::new();
        if host_path(d1, n1, &mut p) { Some(p) } else { None }
    }

    pub fn renamed(old: Option<PathBuf>, d2: usize, n2: usize) {
        let Some(old) = old else { return };
        let mut new = PathBuf::new();
        if !host_path(d2, n2, &mut new) {
            return;
        }
        let (o, n) = (old.bytes(), new.bytes());
        // The group's original, after following this rename.
        let mut group = (0usize, [0u8; MAX]);
        lock();
        // SAFETY: the slots are only touched under LOCK.
        unsafe {
            for i in 0..SLOTS {
                if OLEN[i] == o.len() && ORIG[i][..OLEN[i]] == *o {
                    ORIG[i][..n.len()].copy_from_slice(n);
                    OLEN[i] = n.len();
                    group.0 = n.len();
                    group.1[..n.len()].copy_from_slice(n);
                }
                if CLEN[i] == o.len() && COPY[i][..CLEN[i]] == *o {
                    COPY[i][..n.len()].copy_from_slice(n);
                    CLEN[i] = n.len();
                    if group.0 == 0 {
                        group.0 = OLEN[i];
                        group.1[..OLEN[i]].copy_from_slice(&ORIG[i][..OLEN[i]]);
                    }
                }
            }
        }
        unlock();
        if group.0 > 0 {
            even_out(&group.1[..group.0]);
        }
    }

    fn stat(path: &[u8; MAX + 1], st: &mut [u8; 256]) -> bool {
        sys6(nr::NEWFSTATAT, [AT_FDCWD as isize as usize, path.as_ptr() as usize, st.as_mut_ptr() as usize, 0x100 /* AT_SYMLINK_NOFOLLOW */, 0, 0]) == 0
    }

    fn size(st: &[u8; 256]) -> u64 {
        u64::from_ne_bytes(st[48..56].try_into().unwrap_or([0; 8]))
    }

    /// Modification time (seconds, nanoseconds) of a struct stat, the same offsets on both ABIs.
    fn mtime(st: &[u8; 256]) -> (i64, i64) {
        (i64::from_ne_bytes(st[88..96].try_into().unwrap_or([0; 8])), i64::from_ne_bytes(st[96..104].try_into().unwrap_or([0; 8])))
    }

    fn cpath(p: &[u8]) -> [u8; MAX + 1] {
        let mut out = [0u8; MAX + 1];
        out[..p.len()].copy_from_slice(p);
        out
    }

    /// A member's state: size, mtime (s, ns), mode; zeros if it can't be read.
    fn seen(path: &[u8; MAX + 1]) -> [u64; 4] {
        let mut st = [0u8; 256];
        if !stat(path, &mut st) {
            return [0; 4];
        }
        let (s, ns) = mtime(&st);
        [size(&st), s as u64, ns as u64, stat_mode(&st) as u64]
    }

    /// The member of the group of `origin` that changed since the runtime last left it gives
    /// every other member its contents, mode and times; all are then recorded as left.
    fn even_out(origin: &[u8]) {
        let mut members = [0usize; SLOTS];
        let mut count = 0;
        lock();
        // SAFETY: the slots are only touched under LOCK.
        unsafe {
            for i in 0..SLOTS {
                if OLEN[i] == origin.len() && ORIG[i][..OLEN[i]] == *origin && CLEN[i] > 0 {
                    members[count] = i;
                    count += 1;
                }
            }
        }
        unlock();
        if count == 0 {
            return;
        }
        let opath = cpath(origin);
        // The changed member: the original first, then the copies.
        // SAFETY (reads of the slots below): snapshots; a concurrent change only costs a copy.
        let mut source: Option<[u8; MAX + 1]> = None;
        if seen(&opath) != unsafe { OSEEN[members[0]] } {
            source = Some(opath);
        } else {
            for &i in &members[..count] {
                let p = unsafe { cpath(&COPY[i][..CLEN[i]]) };
                if seen(&p) != unsafe { CSEEN[i] } {
                    source = Some(p);
                    break;
                }
            }
        }
        let Some(best) = source else { return };
        let mut best_st = [0u8; 256];
        if !stat(&best, &mut best_st) || stat_mode(&best_st) & 0o170000 != 0o100000 {
            return;
        }
        let mode = (stat_mode(&best_st) & 0o7777) as usize;
        let (ms, mns) = mtime(&best_st);
        let times = [ms, mns, ms, mns]; // atime and mtime, as struct timespec[2]
        let sync = |target: &[u8; MAX + 1]| {
            if target[..] == best[..] {
                return;
            }
            let src = as_root_copy(best.as_ptr() as usize, (O_RDONLY | O_CLOEXEC | O_NOFOLLOW) as usize, 0o400);
            if src < 0 {
                return;
            }
            let dst = as_root_copy(target.as_ptr() as usize, (O_WRONLY | O_TRUNC | O_CLOEXEC | O_NOFOLLOW) as usize, 0o200);
            if dst >= 0 {
                if copy_fd(src as usize, dst as usize) == 0 {
                    let _ = sys6(nr::FCHMOD, [dst as usize, mode, 0, 0, 0, 0]);
                    let _ = sys6(nr::UTIMENSAT, [dst as usize, 0, times.as_ptr() as usize, 0, 0, 0]);
                }
                let _ = sys::close(dst as i32);
            }
            let _ = sys::close(src as i32);
        };
        sync(&opath);
        for &i in &members[..count] {
            let p = unsafe { cpath(&COPY[i][..CLEN[i]]) };
            sync(&p);
        }
        // All members as left now.
        let oseen = seen(&opath);
        lock();
        // SAFETY: the slots are only touched under LOCK.
        unsafe {
            for &i in &members[..count] {
                OSEEN[i] = oseen;
                CSEEN[i] = seen(&cpath(&COPY[i][..CLEN[i]]));
            }
        }
        unlock();
    }
}

/// `openat_as_root` for a host path the runtime built itself.
fn as_root_copy(path: usize, flags: usize, need: u32) -> isize {
    openat_as_root(AT_FDCWD as isize as usize, path, flags, need)
}

/// The inode of an open descriptor (0 if unknown).
fn fd_ino(fd: usize) -> u64 {
    let mut st = [0u8; 256];
    if sys6(nr::NEWFSTATAT, [fd, EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) != 0 {
        return 0;
    }
    u64::from_le_bytes([st[8], st[9], st[10], st[11], st[12], st[13], st[14], st[15]])
}

/// Link counts for hard links made as copies (ADR-0009).
///
/// Unix lock files rely on them: shadow's tools (groupadd, useradd, passwd, adduser: every
/// package that adds a system user) create a temporary file, link it to the lock name, and
/// take the lock only if the file then has 2 links. A copy has 1, so they gave up ("lock file
/// already used (nlink: 1)"), and installing dbus or openssh-client failed. Each copy made for
/// a link is remembered with its original. Both are reported with one more link until either
/// is unlinked. The record is per process, which covers the lock idiom (link, stat, unlink in
/// one program).
mod links {
    use core::sync::atomic::{AtomicU64, Ordering::*};

    const PAIRS: usize = 64;
    static A: [AtomicU64; PAIRS] = [const { AtomicU64::new(0) }; PAIRS];
    static B: [AtomicU64; PAIRS] = [const { AtomicU64::new(0) }; PAIRS];

    pub fn joined(a: u64, b: u64) {
        if a == 0 || b == 0 {
            return;
        }
        for i in 0..PAIRS {
            if A[i].compare_exchange(0, a, AcqRel, Relaxed).is_ok() {
                B[i].store(b, Release);
                return;
            }
        }
    }

    /// Extra links to report for inode `ino`.
    pub fn extra(ino: u64) -> u32 {
        if ino == 0 {
            return 0;
        }
        let mut n = 0;
        for i in 0..PAIRS {
            if A[i].load(Acquire) == ino || B[i].load(Acquire) == ino {
                n += 1;
            }
        }
        n
    }

    /// Whether any pair is recorded (unlink checks the inode only then).
    pub fn any() -> bool {
        A.iter().any(|a| a.load(Relaxed) != 0)
    }

    /// One of the names of `ino` was removed: it no longer shares a link.
    pub fn removed(ino: u64) {
        for i in 0..PAIRS {
            if A[i].load(Acquire) == ino || B[i].load(Acquire) == ino {
                B[i].store(0, Release);
                A[i].store(0, Release);
            }
        }
    }
}

/// Adds remembered links to a stat result: `struct stat` (`stat`) or `struct statx`.
/// SAFETY: `buf` is a result the kernel just filled.
unsafe fn add_links(buf: usize, statx: bool) {
    if !links::any() {
        return;
    }
    // SAFETY: offsets inside the structures (ino, nlink).
    unsafe {
        if statx {
            let ino = ((buf + 32) as *const u64).read_unaligned();
            let extra = links::extra(ino);
            if extra > 0 {
                let p = (buf + 16) as *mut u32;
                p.write_unaligned(p.read_unaligned() + extra);
            }
        } else {
            let ino = ((buf + 8) as *const u64).read_unaligned();
            let extra = links::extra(ino);
            if extra > 0 {
                #[cfg(target_arch = "x86_64")]
                {
                    let p = (buf + 16) as *mut u64;
                    p.write_unaligned(p.read_unaligned() + extra as u64);
                }
                #[cfg(target_arch = "aarch64")]
                {
                    let p = (buf + 20) as *mut u32;
                    p.write_unaligned(p.read_unaligned() + extra);
                }
            }
        }
    }
}

/// Copies all of `src` to `dst`: `sendfile` in the kernel, else a small read/write loop.
fn copy_fd(src: usize, dst: usize) -> isize {
    loop {
        let n = sys6(nr::SENDFILE, [dst, src, 0, 1 << 30, 0, 0]);
        if n == 0 {
            return 0;
        }
        if n < 0 {
            break; // sendfile unsupported for these files: fall back
        }
    }
    let mut buf = [0u8; 16 * 1024];
    loop {
        let n = sys6(
            nr::READ,
            [src, buf.as_mut_ptr() as usize, buf.len(), 0, 0, 0],
        );
        if n <= 0 {
            return n.min(0);
        }
        let mut off = 0;
        while off < n as usize {
            let w = sys6(
                nr::WRITE,
                [dst, buf.as_ptr() as usize + off, n as usize - off, 0, 0, 0],
            );
            if w < 0 {
                return w;
            }
            off += w as usize;
        }
    }
}

/// The link's location is translated; its target is stored exactly as the guest wrote it.
unsafe fn symlinkat(a: [usize; 6]) -> isize {
    // SAFETY: forwarded.
    if unsafe { refused_ro(a[1], a[2]) } {
        return err(Errno::EROFS);
    }
    // SAFETY: the guest passed these pointers as arguments of the trapped call; `one`/`two`
    // resolve them and pass our own descriptor and name to the kernel.
    unsafe {
        one(a[1], a[2], false, |d, n| {
            let r = sys6(nr::SYMLINKAT, [a[0], d, n, 0, 0, 0]);
            if r == 0 {
                record_special_creator(d, n);
            }
            r
        })
    }
}

// ---------------------------------------------------------------- execve
//
// The exec path keeps its paths and the new argv in one private mapping, not on the stack:
// glibc's posix_spawn runs the child on a ~36 KiB stack (musl's is ~5 KiB) and that child's
// execve traps here, on that stack. With 4 KiB path buffers on the stack the handler needed
// about 36 KiB, and make's recipes died with SIGSEGV (spikes/regress/spawn_stack.c).

/// Paths for one exec, inside its mapping (zeroed: every buffer starts empty).
#[repr(C)]
struct ExecScratch {
    /// The guest's path argument.
    name: PathBuf,
    /// The program as an absolute guest path.
    program: PathBuf,
    /// `#!` interpreter and its optional argument.
    interp: PathBuf,
    interp_arg: PathBuf,
    /// Working space (host paths on the way to guest ones).
    tmp: PathBuf,
    hex: [u8; 19],
    ids: [u8; identity::EXEC_IDS_LEN],
    feat: [u8; 6],
}

/// Mappings of execs that may have succeeded in a CLONE_VM child (posix_spawn, vfork): the
/// child's new program no longer sees them, but they stay in the parent's address space. Each
/// later exec frees those older than a second (long after the kernel copied the arguments).
const PENDING: usize = 16;
static PENDING_ADDR: [core::sync::atomic::AtomicUsize; PENDING] = [const { core::sync::atomic::AtomicUsize::new(0) }; PENDING];
static PENDING_LEN: [core::sync::atomic::AtomicUsize; PENDING] = [const { core::sync::atomic::AtomicUsize::new(0) }; PENDING];
static PENDING_AT: [core::sync::atomic::AtomicU64; PENDING] = [const { core::sync::atomic::AtomicU64::new(0) }; PENDING];

fn now_ms() -> u64 {
    let mut ts = [0i64; 2];
    // SAFETY: clock_gettime into our own buffer.
    const CLOCK_MONOTONIC: usize = 1;
    unsafe { syscall6(nr::CLOCK_GETTIME, CLOCK_MONOTONIC, ts.as_mut_ptr() as usize, 0, 0, 0, 0) };
    ts[0] as u64 * 1000 + ts[1] as u64 / 1_000_000
}

fn reclaim_pending() {
    use core::sync::atomic::Ordering::AcqRel;
    let now = now_ms();
    for i in 0..PENDING {
        let at = PENDING_AT[i].load(core::sync::atomic::Ordering::Acquire);
        if at == 0 || now.saturating_sub(at) < 1000 {
            continue;
        }
        if PENDING_AT[i].compare_exchange(at, 0, AcqRel, core::sync::atomic::Ordering::Relaxed).is_ok() {
            let addr = PENDING_ADDR[i].swap(0, AcqRel);
            let len = PENDING_LEN[i].swap(0, AcqRel);
            if addr != 0 {
                // SAFETY: a mapping an exec left behind more than a second ago.
                unsafe { syscall6(nr::MUNMAP, addr, len, 0, 0, 0, 0) };
            }
        }
    }
}

/// Records `addr`; returns the slot to clear if the exec fails (None: table full, a leak).
fn record_pending(addr: usize, len: usize) -> Option<usize> {
    use core::sync::atomic::Ordering::{AcqRel, Relaxed, Release};
    for i in 0..PENDING {
        if PENDING_AT[i].compare_exchange(0, u64::MAX, AcqRel, Relaxed).is_ok() {
            PENDING_ADDR[i].store(addr, Release);
            PENDING_LEN[i].store(len, Release);
            PENDING_AT[i].store(now_ms().max(1), Release);
            return Some(i);
        }
    }
    None
}

fn forget_pending(slot: Option<usize>) {
    if let Some(i) = slot {
        PENDING_ADDR[i].store(0, core::sync::atomic::Ordering::Release);
        PENDING_LEN[i].store(0, core::sync::atomic::Ordering::Release);
        PENDING_AT[i].store(0, core::sync::atomic::Ordering::Release);
    }
}

/// Where a guest path given relative to `dirfd` (or the descriptor itself) is.
enum Named {
    /// `name` holds the guest path as given.
    AsGiven,
    /// The guest path of a descriptor plus a relative rest (in `name`, or none).
    UnderFd(i32, bool),
}

#[inline(never)]
unsafe fn execve(a: [usize; 6], ctx: *mut u8) -> isize {
    // SAFETY: forwarded from the trapped call.
    unsafe { exec(a[0], Named::AsGiven, a[1], a[2], ctx) }
}

/// `execveat(dirfd, path, argv, envp, flags)`, as an `execve` of the guest path it names.
#[inline(never)]
unsafe fn execveat(a: [usize; 6], ctx: *mut u8) -> isize {
    let empty = a[4] & AT_EMPTY_PATH as usize != 0;
    let dirfd = a[0] as isize as i32;
    // SAFETY: forwarded from the trapped call.
    unsafe { exec(a[1], Named::UnderFd(dirfd, empty), a[2], a[3], ctx) }
}

/// Appends the guest path of `fd` to `out`, using `tmp`.
fn fd_guest_path(fd: i32, tmp: &mut PathBuf, out: &mut PathBuf) -> Result<(), Errno> {
    super::path::fd_path(fd, tmp)?;
    if super::path::push_guest(tmp.bytes(), out) { Ok(()) } else { Err(Errno::EACCES) }
}

/// Descriptors kept open across an exec of a file with no name in the rootfs.
const EXEC_FD_LO: usize = 880;

/// The program an exec of descriptor `fd` runs (fexecve, /proc/self/fd/N): its rootfs path, or
/// for a file with none (a memfd, a deleted or O_TMPFILE file) `/proc/self/fd/M`, where M is a
/// copy of `fd` that survives the exec (the guest's may be close-on-exec). The loader opens
/// such a path directly (path.rs, open_in_root); a script's interpreter gets it as the script,
/// as the kernel passes /dev/fd/N. Alpine's apk runs every package script from a memfd.
/// Returns M (to close if the exec fails), or -1.
fn fd_program(fd: i32, tmp: &mut PathBuf, out: &mut PathBuf) -> Result<i32, Errno> {
    match fd_guest_path(fd, tmp, out) {
        Err(Errno::EACCES) => {}
        other => return other.map(|_| -1),
    }
    const F_DUPFD: usize = 0;
    let m = sys::check(sys6(nr::FCNTL, [fd as usize, F_DUPFD, EXEC_FD_LO, 0, 0, 0]))? as i32;
    out.clear();
    out.push(b"/proc/self/fd/")?;
    out.push(u16_dec(m as u16, &mut [0u8; 5]))?;
    Ok(m)
}

/// Re-enters the loader for the named program:
/// `loader --root <root> --tramp <hex> --ids <ids> --feat <digits> <program> [interp] [interp-arg] [script] argv[1..]`.
#[inline(never)]
unsafe fn exec(path_ptr: usize, how: Named, argv_ptr: usize, envp: usize, ctx: *mut u8) -> isize {
    let c = config();
    reclaim_pending();

    // Count the guest's argv (argv[0] is replaced by the program path).
    let argv = argv_ptr as *const usize;
    let mut argc = 0usize;
    if !argv.is_null() {
        // SAFETY: the guest's NULL-terminated argv.
        while unsafe { *argv.add(argc) } != 0 {
            argc += 1;
        }
    }
    let scratch = (core::mem::size_of::<ExecScratch>() + 15) & !15;
    let slots = 9 + 2 + 2 + 3 + argc.saturating_sub(1) + 1; // options, --origin and --argv0 pairs, interpreter + program, args, NULL
    let bytes = (scratch + slots * 8 + 4095) & !4095;
    // SAFETY: a fresh private mapping, zeroed by the kernel.
    let block = match unsafe { sys::mmap(0, bytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) } {
        Ok(b) => b,
        Err(e) => return err(e),
    };
    // A descriptor kept open for the new program (fd_program), closed if the exec fails.
    let kept = core::cell::Cell::new(-1i32);
    let unmap = || {
        if kept.get() >= 0 {
            let _ = sys::close(kept.get());
        }
        // SAFETY: the mapping above, ours alone.
        unsafe { syscall6(nr::MUNMAP, block, bytes, 0, 0, 0, 0) };
    };
    // SAFETY: zero bytes are a valid ExecScratch (every PathBuf empty).
    let s = unsafe { &mut *(block as *mut ExecScratch) };

    // The path as the guest gave it.
    // SAFETY: the guest passed this pointer as a path argument of the trapped call.
    if let Err(e) = unsafe { s.name.load_guest(path_ptr) } {
        unmap();
        return err(e);
    }
    // Resolve to an absolute guest path in `program`.
    let resolved: Result<bool, Errno> = (|| {
        if let Named::UnderFd(dirfd, empty) = how {
            if s.name.bytes().is_empty() && empty {
                kept.set(fd_program(dirfd, &mut s.tmp, &mut s.program)?); // fexecve: the descriptor
                return Ok(true);
            }
            if place(s.name.bytes()) == Place::Relative && dirfd != AT_FDCWD {
                fd_guest_path(dirfd, &mut s.tmp, &mut s.program)?;
                if s.program.bytes() != b"/" {
                    s.program.push(b"/")?;
                }
                s.program.push(s.name.bytes())?;
                return Ok(true);
            }
        }
        let b = s.name.bytes();
        // Names that do not point into the rootfs by spelling: /proc/self/exe is the running
        // guest program; /proc/self/fd/N (glibc's fexecve fallback) is what N holds.
        if b == b"/proc/self/exe" {
            s.program.push(c.exe.bytes())?;
            return Ok(true);
        }
        if let Some(d) = b.strip_prefix(b"/proc/self/fd/") {
            if !d.is_empty() && d.len() < 10 && d.iter().all(u8::is_ascii_digit) {
                let fd = d.iter().fold(0i32, |n, x| n * 10 + (x - b'0') as i32);
                kept.set(fd_program(fd, &mut s.tmp, &mut s.program)?);
                return Ok(true);
            }
        }
        match place(b) {
            // A host program (Android's own tools in /system, /vendor, /apex: ADR-0024) runs
            // through the loader too. Run by the kernel, it kept the runtime's filter (a filter
            // outlives execve) but not its SIGSYS handler: its first trapped call killed it
            // ("Bad system call"). Its interpreter, /system/bin/linker64, is a host path the
            // same way.
            Place::Host => s.program.push(b).map(|_| true),
            Place::Root => s.program.push(b).map(|_| true),
            Place::Relative => {
                // The working directory as a guest path, built in `tmp`.
                let n = sys::check(unsafe {
                    syscall6(nr::GETCWD, s.tmp.raw().as_mut_ptr() as usize, PATH_MAX, 0, 0, 0, 0)
                })?;
                s.tmp.set_len(n.saturating_sub(1));
                let host = s.tmp.bytes();
                if !super::path::push_guest(host, &mut s.program) {
                    s.program.push(host)?;
                }
                if s.program.bytes() != b"/" {
                    s.program.push(b"/")?;
                }
                s.program.push(s.name.bytes()).map(|_| true)
            }
        }
    })();
    match resolved {
        Ok(true) => {}
        Ok(false) => {
            unmap();
            return pass(nr::EXECVE, [path_ptr, argv_ptr, envp, 0, 0, 0]);
        }
        Err(e) => {
            unmap();
            return err(e);
        }
    }

    // `#!interpreter [arg]` scripts run their interpreter through the loader.
    let script = match shebang(&s.program, &mut s.interp, &mut s.interp_arg) {
        Ok(v) => v,
        Err(e) => {
            unmap();
            return err(e);
        }
    };
    let hex = format_hex(c.trampoline, &mut s.hex).as_ptr() as usize;
    // Set-user-ID: the program's file mode (the interpreter's bit does not count for scripts,
    // as in Linux, which ignores setuid on scripts).
    let setuid = !script && {
        let mut st = [0u8; 256];
        let fd = open_in_root(c.root_fd, s.program.as_cstr(), O_PATH | O_CLOEXEC, 0);
        match fd {
            Ok(fd) => {
                let ok = sys6(nr::NEWFSTATAT, [fd as usize, EMPTY.as_ptr() as usize, st.as_mut_ptr() as usize, AT_EMPTY_PATH as usize, 0, 0]) == 0;
                let _ = sys::close(fd);
                ok && stat_mode(&st) & 0o4000 != 0
            }
            Err(_) => false,
        }
    };
    let ids = identity::encode_exec(&mut s.ids, setuid).as_ptr() as usize;

    let out = (block + scratch) as *mut usize;
    let mut i = 0;
    let mut put = |v: usize| {
        // SAFETY: `slots` entries fit after the scratch area.
        unsafe { *out.add(i) = v };
        i += 1;
    };
    put(c.loader.as_ptr());
    put(c"--root".as_ptr() as usize);
    put(super::root_path().as_ptr());
    put(c"--origin".as_ptr() as usize);
    put(c.origin.as_ptr());
    put(c"--tramp".as_ptr() as usize);
    put(hex);
    put(c"--ids".as_ptr() as usize);
    put(ids);
    put(c"--feat".as_ptr() as usize);
    put(super::path::features_text(&mut s.feat).as_ptr() as usize);
    // The guest's argv[0] when it differs from the program's path (a script's is replaced by
    // the kernel's rule: interpreter, script path). Dropped, busybox's shell ran "cat" through
    // /proc/self/exe as busybox itself ("marker: applet not found"), and "-bash" was no login shell.
    if !script && argc > 0 {
        // SAFETY: argv[0] is the guest's NUL-terminated string (argc > 0).
        let a0 = unsafe { core::ffi::CStr::from_ptr(*argv as *const core::ffi::c_char) };
        if a0.to_bytes() != s.program.bytes() {
            put(c"--argv0".as_ptr() as usize);
            put(a0.as_ptr() as usize);
        }
    }
    if script {
        put(s.interp.as_ptr());
        if !s.interp_arg.bytes().is_empty() {
            put(s.interp_arg.as_ptr());
        }
    }
    put(s.program.as_ptr());
    for k in 1..argc {
        // SAFETY: k < argc.
        put(unsafe { *argv.add(k) });
    }
    put(0);

    // The new program must start with the guest's signal mask, not the handler's (all
    // blocked); it is preserved across execve.
    // SAFETY: the saved mask comes from the kernel's ucontext.
    let mask = unsafe { arch::saved_mask(ctx) } & !SIGSYS_BIT;
    let slot = record_pending(block, bytes);
    // A successful exec never returns to release this thread's handler stack.
    super::stacks::unbusy(super::stacks::gettid());
    // SAFETY: plain sigprocmask and execve with valid pointers that outlive the calls.
    let r = unsafe {
        syscall6(nr::RT_SIGPROCMASK, SIG_SETMASK, &mask as *const u64 as usize, 0, 8, 0, 0);
        syscall6(nr::EXECVE, c.loader.as_ptr(), out as usize, envp, 0, 0, 0)
    };
    // execve failed: back to the handler's mask and release the block.
    let all: u64 = !SIGSYS_BIT;
    // SAFETY: as above.
    unsafe { syscall6(nr::RT_SIGPROCMASK, SIG_SETMASK, &all as *const u64 as usize, 0, 8, 0, 0) };
    forget_pending(slot);
    unmap();
    r
}

/// If `program` starts with `#!`, fills in the interpreter and its optional argument.
#[inline(never)]
fn shebang(program: &PathBuf, interp: &mut PathBuf, arg: &mut PathBuf) -> Result<bool, Errno> {
    let fd = open_program(config().root_fd, program.as_cstr())?;
    let mut head = [0u8; 256];
    let n = sys::pread(fd, &mut head, 0);
    let _ = sys::close(fd);
    let n = n?;
    let head = &head[..n];
    if !head.starts_with(b"#!") {
        return Ok(false);
    }
    let line = &head[2..];
    let line = &line[..line.iter().position(|&b| b == b'\n').unwrap_or(line.len())];
    let is_space = |b: &u8| *b == b' ' || *b == b'\t';
    let start = line.iter().position(|b| !is_space(b)).unwrap_or(line.len());
    let line = &line[start..];
    let end = line.iter().position(is_space).unwrap_or(line.len());
    if end == 0 {
        return Err(Errno::ENOEXEC);
    }
    interp.push(&line[..end])?;
    let rest = &line[end..];
    let s = rest.iter().position(|b| !is_space(b)).unwrap_or(rest.len());
    let e = rest.iter().rposition(|b| !is_space(b)).map_or(s, |p| p + 1);
    if s < e {
        arg.push(&rest[s..e])?;
    }
    Ok(true)
}

/// `0x...` lowercase hex, NUL-terminated, in `buf`.
fn format_hex(mut v: usize, buf: &mut [u8; 19]) -> &[u8] {
    let mut digits = [0u8; 16];
    let mut n = 0;
    loop {
        let d = (v & 0xf) as u8;
        digits[n] = if d < 10 { b'0' + d } else { b'a' + d - 10 };
        n += 1;
        v >>= 4;
        if v == 0 {
            break;
        }
    }
    buf[0] = b'0';
    buf[1] = b'x';
    for k in 0..n {
        buf[2 + k] = digits[n - 1 - k];
    }
    buf[2 + n] = 0;
    &buf[..3 + n]
}
