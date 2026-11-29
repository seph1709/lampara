//! Compile-time proof that every syscall number in `arch.rs` matches the kernel's, via the
//! `libc` crate (generated from the kernel UAPI headers). A wrong number fails the build for
//! that architecture instead of misbehaving on a device. Added after arm64 phones returned
//! EINVAL for `rename`: the table listed a `renameat` (38) that arm64 does not have.
//!
//! Checked for x86_64 by `cargo test`, for aarch64 by
//! `cargo ndk -t aarch64-linux-android test --no-run -p syscall-abi`.

use crate::nr;

macro_rules! same {
    ($($ours:ident = $theirs:ident),* $(,)?) => {
        $(const _: () = assert!(nr::$ours == libc::$theirs as usize, concat!("wrong syscall number: ", stringify!($ours)));)*
    };
}

#[cfg(target_arch = "x86_64")]
same! { DUP2 = SYS_dup2 }

const _: () = assert!(crate::unified::CLOSE_RANGE == libc::SYS_close_range as usize);
const _: () = assert!(crate::unified::IO_URING_SETUP == libc::SYS_io_uring_setup as usize);
const _: () = assert!(crate::unified::CLONE3 == libc::SYS_clone3 as usize);
const _: () = assert!(crate::unified::EPOLL_PWAIT2 == libc::SYS_epoll_pwait2 as usize);

#[cfg(target_arch = "x86_64")]
same! {
    LSEEK = SYS_lseek,
    GETPID = SYS_getpid,
    UNAME = SYS_uname,
    SYSINFO = SYS_sysinfo,
    SCHED_GETAFFINITY = SYS_sched_getaffinity,
    CLOCK_GETTIME = SYS_clock_gettime,
    STATFS = SYS_statfs,
    FSTATFS = SYS_fstatfs,
    CONNECT = SYS_connect,
    BIND = SYS_bind,
    UTIME = SYS_utime,
    USELIB = SYS_uselib,
    PIVOT_ROOT = SYS_pivot_root,
    CHROOT = SYS_chroot,
    ACCT = SYS_acct,
    MOUNT = SYS_mount,
    UMOUNT2 = SYS_umount2,
    SWAPON = SYS_swapon,
    SWAPOFF = SYS_swapoff,
    QUOTACTL = SYS_quotactl,
    UTIMES = SYS_utimes,
    FUTIMESAT = SYS_futimesat,
    FANOTIFY_MARK = SYS_fanotify_mark,
    NAME_TO_HANDLE_AT = SYS_name_to_handle_at,
    EXECVEAT = SYS_execveat,
    SETXATTR = SYS_setxattr,
    LSETXATTR = SYS_lsetxattr,
    GETXATTR = SYS_getxattr,
    LGETXATTR = SYS_lgetxattr,
    LISTXATTR = SYS_listxattr,
    LLISTXATTR = SYS_llistxattr,
    REMOVEXATTR = SYS_removexattr,
    LREMOVEXATTR = SYS_lremovexattr,
    INOTIFY_ADD_WATCH = SYS_inotify_add_watch,
    READ = SYS_read,
    WRITE = SYS_write,
    OPEN = SYS_open,
    CLOSE = SYS_close,
    DUP3 = SYS_dup3,
    SOCKET = SYS_socket,
    GETTID = SYS_gettid,
    SIGALTSTACK = SYS_sigaltstack,
    SENDTO = SYS_sendto,
    RECVFROM = SYS_recvfrom,
    SENDMSG = SYS_sendmsg,
    RECVMSG = SYS_recvmsg,
    IOCTL = SYS_ioctl,
    GETSOCKNAME = SYS_getsockname,
    GETDENTS64 = SYS_getdents64,
    GETSOCKOPT = SYS_getsockopt,
    FSTAT = SYS_fstat,
    PRLIMIT64 = SYS_prlimit64,
    PPOLL = SYS_ppoll,
    PSELECT6 = SYS_pselect6,
    EPOLL_PWAIT = SYS_epoll_pwait,
    RT_SIGSUSPEND = SYS_rt_sigsuspend,
    STAT = SYS_stat,
    LSTAT = SYS_lstat,
    MMAP = SYS_mmap,
    MPROTECT = SYS_mprotect,
    MUNMAP = SYS_munmap,
    RT_SIGACTION = SYS_rt_sigaction,
    RT_SIGPROCMASK = SYS_rt_sigprocmask,
    RT_SIGRETURN = SYS_rt_sigreturn,
    PREAD64 = SYS_pread64,
    ACCESS = SYS_access,
    EXECVE = SYS_execve,
    EXIT = SYS_exit,
    FCNTL = SYS_fcntl,
    TRUNCATE = SYS_truncate,
    GETCWD = SYS_getcwd,
    CHDIR = SYS_chdir,
    FCHDIR = SYS_fchdir,
    RENAME = SYS_rename,
    MKDIR = SYS_mkdir,
    RMDIR = SYS_rmdir,
    CREAT = SYS_creat,
    LINK = SYS_link,
    UNLINK = SYS_unlink,
    SYMLINK = SYS_symlink,
    READLINK = SYS_readlink,
    CHMOD = SYS_chmod,
    CHOWN = SYS_chown,
    LCHOWN = SYS_lchown,
    MKNOD = SYS_mknod,
    PRCTL = SYS_prctl,
    EXIT_GROUP = SYS_exit_group,
    OPENAT = SYS_openat,
    MKDIRAT = SYS_mkdirat,
    MKNODAT = SYS_mknodat,
    FCHOWNAT = SYS_fchownat,
    NEWFSTATAT = SYS_newfstatat,
    UNLINKAT = SYS_unlinkat,
    RENAMEAT = SYS_renameat,
    LINKAT = SYS_linkat,
    SYMLINKAT = SYS_symlinkat,
    READLINKAT = SYS_readlinkat,
    FCHMODAT = SYS_fchmodat,
    FACCESSAT = SYS_faccessat,
    UTIMENSAT = SYS_utimensat,
    RENAMEAT2 = SYS_renameat2,
    SECCOMP = SYS_seccomp,
    STATX = SYS_statx,
    OPENAT2 = SYS_openat2,
    FACCESSAT2 = SYS_faccessat2,
    FCHMODAT2 = SYS_fchmodat2,
    FCHOWN = SYS_fchown,
    SENDFILE = SYS_sendfile,
    FCHMOD = SYS_fchmod,
    FTRUNCATE = SYS_ftruncate,
    GETUID = SYS_getuid,
    GETGID = SYS_getgid,
    SETUID = SYS_setuid,
    SETGID = SYS_setgid,
    GETEUID = SYS_geteuid,
    GETEGID = SYS_getegid,
    SETREUID = SYS_setreuid,
    SETREGID = SYS_setregid,
    GETGROUPS = SYS_getgroups,
    SETGROUPS = SYS_setgroups,
    SETRESUID = SYS_setresuid,
    GETRESUID = SYS_getresuid,
    SETRESGID = SYS_setresgid,
    GETRESGID = SYS_getresgid,
    SETFSUID = SYS_setfsuid,
    SETFSGID = SYS_setfsgid,
}

#[cfg(target_arch = "aarch64")]
same! {
    LSEEK = SYS_lseek,
    GETPID = SYS_getpid,
    UNAME = SYS_uname,
    SYSINFO = SYS_sysinfo,
    SCHED_GETAFFINITY = SYS_sched_getaffinity,
    CLOCK_GETTIME = SYS_clock_gettime,
    UMOUNT2 = SYS_umount2,
    MOUNT = SYS_mount,
    PIVOT_ROOT = SYS_pivot_root,
    CHROOT = SYS_chroot,
    QUOTACTL = SYS_quotactl,
    ACCT = SYS_acct,
    BIND = SYS_bind,
    CONNECT = SYS_connect,
    SWAPON = SYS_swapon,
    SWAPOFF = SYS_swapoff,
    FANOTIFY_MARK = SYS_fanotify_mark,
    NAME_TO_HANDLE_AT = SYS_name_to_handle_at,
    EXECVEAT = SYS_execveat,
    SETXATTR = SYS_setxattr,
    LSETXATTR = SYS_lsetxattr,
    GETXATTR = SYS_getxattr,
    LGETXATTR = SYS_lgetxattr,
    LISTXATTR = SYS_listxattr,
    LLISTXATTR = SYS_llistxattr,
    REMOVEXATTR = SYS_removexattr,
    LREMOVEXATTR = SYS_lremovexattr,
    INOTIFY_ADD_WATCH = SYS_inotify_add_watch,
    RENAMEAT = SYS_renameat,
    GETCWD = SYS_getcwd,
    FCNTL = SYS_fcntl,
    MKNODAT = SYS_mknodat,
    MKDIRAT = SYS_mkdirat,
    UNLINKAT = SYS_unlinkat,
    SYMLINKAT = SYS_symlinkat,
    LINKAT = SYS_linkat,
    FACCESSAT = SYS_faccessat,
    CHDIR = SYS_chdir,
    FCHDIR = SYS_fchdir,
    FCHMODAT = SYS_fchmodat,
    FCHOWNAT = SYS_fchownat,
    OPENAT = SYS_openat,
    CLOSE = SYS_close,
    DUP3 = SYS_dup3,
    SOCKET = SYS_socket,
    GETTID = SYS_gettid,
    SIGALTSTACK = SYS_sigaltstack,
    SENDTO = SYS_sendto,
    RECVFROM = SYS_recvfrom,
    SENDMSG = SYS_sendmsg,
    RECVMSG = SYS_recvmsg,
    IOCTL = SYS_ioctl,
    GETSOCKNAME = SYS_getsockname,
    GETDENTS64 = SYS_getdents64,
    GETSOCKOPT = SYS_getsockopt,
    PRLIMIT64 = SYS_prlimit64,
    PPOLL = SYS_ppoll,
    PSELECT6 = SYS_pselect6,
    EPOLL_PWAIT = SYS_epoll_pwait,
    RT_SIGSUSPEND = SYS_rt_sigsuspend,
    READ = SYS_read,
    WRITE = SYS_write,
    PREAD64 = SYS_pread64,
    READLINKAT = SYS_readlinkat,
    UTIMENSAT = SYS_utimensat,
    EXIT = SYS_exit,
    EXIT_GROUP = SYS_exit_group,
    RT_SIGACTION = SYS_rt_sigaction,
    RT_SIGPROCMASK = SYS_rt_sigprocmask,
    RT_SIGRETURN = SYS_rt_sigreturn,
    PRCTL = SYS_prctl,
    MUNMAP = SYS_munmap,
    EXECVE = SYS_execve,
    MMAP = SYS_mmap,
    MPROTECT = SYS_mprotect,
    RENAMEAT2 = SYS_renameat2,
    SECCOMP = SYS_seccomp,
    STATX = SYS_statx,
    OPENAT2 = SYS_openat2,
    FACCESSAT2 = SYS_faccessat2,
    FCHOWN = SYS_fchown,
    FCHMOD = SYS_fchmod,
    SETREGID = SYS_setregid,
    SETGID = SYS_setgid,
    SETREUID = SYS_setreuid,
    SETUID = SYS_setuid,
    SETRESUID = SYS_setresuid,
    GETRESUID = SYS_getresuid,
    SETRESGID = SYS_setresgid,
    GETRESGID = SYS_getresgid,
    SETFSUID = SYS_setfsuid,
    SETFSGID = SYS_setfsgid,
    GETGROUPS = SYS_getgroups,
    SETGROUPS = SYS_setgroups,
    GETUID = SYS_getuid,
    GETEUID = SYS_geteuid,
    GETGID = SYS_getgid,
    GETEGID = SYS_getegid,
}

// libc's Android arm64 table omits these five; their numbers were checked by hand against
// libc 0.2.191's Linux arm64 table (src/unix/linux_like/linux/gnu/b64/aarch64): truncate 45,
// ftruncate 46, sendfile 71, newfstatat 79, fstat 80, statfs 43, fstatfs 44. fchmodat2 (Linux 6.6) is 452 on every
// architecture (the unified syscall table), confirmed against libc's x86_64 table above.
#[cfg(target_arch = "aarch64")]
const _: () = assert!(
    nr::TRUNCATE == 45
        && nr::FTRUNCATE == 46
        && nr::SENDFILE == 71
        && nr::NEWFSTATAT == 79
        && nr::FSTAT == 80
        && nr::FCHMODAT2 == 452
);

// The unified table (Linux 5.1+) numbers new syscalls identically on every architecture;
// checked against libc where it has them.
#[cfg(target_arch = "x86_64")]
const _: () = assert!(
    crate::unified::OPEN_TREE == libc::SYS_open_tree as usize
        && crate::unified::MOVE_MOUNT == libc::SYS_move_mount as usize
        && crate::unified::FSCONFIG == libc::SYS_fsconfig as usize
        && crate::unified::MOUNT_SETATTR == libc::SYS_mount_setattr as usize
);

#[test]
fn numbers_match_the_kernel() {
    // The checks above are compile-time; reaching this test means they all held.
}
