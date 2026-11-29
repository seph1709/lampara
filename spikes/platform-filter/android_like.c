// Reproduces Android's app seccomp behaviour on desktop: syscalls outside the platform's
// allowlist raise SIGSYS (SECCOMP_RET_TRAP, data 0) instead of failing with ENOSYS. Seen on
// a Huawei GOA-LX9 (Android 12, kernel 5.4): Ubuntu's static busybox died with SIGSYS.
//
// It also traps every syscall newer than kernel 5.4 (435 onwards: clone3, close_range, openat2,
// faccessat2, epoll_pwait2, fchmodat2, ...) plus rseq and set_robust_list: that device's kernel
// predates the new ones, and its diagnose run listed rseq (293) and set_robust_list (99) as
// refused. (close_range killed python3-minimal's postinst there when the runtime issued it
// from inside its handler.)
//
// An audit netlink socket gets EACCES, as SELinux answers apps (`su` said "System error").
//
// Hard links fail with EPERM, as SELinux denies `link` on app data to apps (seen on the
// same device: busybox tar "can't create hardlink"). SECCOMP_RET_ERRNO stands in for SELinux.
//
// Usage: android_like <program> [args...]   (installs the filter, then execs the program)
#define _GNU_SOURCE
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__x86_64__)
#define ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define ARCH AUDIT_ARCH_AARCH64
#endif

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: android_like <program> [args...]\n"); return 2; }
    struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#ifdef __x86_64__
        // x86_64's older calls that bionic does not use, refused on Android x86_64 (found on an
        // Android 15 emulator: busybox tar's dup2). Each jumps to the TRAP after the list.
#define OLD(n, k) BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, n, (12 - (k)) + 1, 0)
        OLD(__NR_dup2, 0), OLD(__NR_pipe, 1), OLD(__NR_poll, 2), OLD(__NR_select, 3),
        OLD(__NR_epoll_wait, 4), OLD(__NR_epoll_create, 5), OLD(__NR_inotify_init, 6),
        OLD(__NR_eventfd, 7), OLD(__NR_signalfd, 8), OLD(__NR_alarm, 9), OLD(__NR_getpgrp, 10),
        OLD(__NR_time, 11), OLD(__NR_pause, 12),
        BPF_JUMP(BPF_JMP | BPF_JA, 1, 0, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
#undef OLD
#endif
#ifdef __NR_link
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_link, 7, 0),
#else
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_linkat, 7, 0),
#endif
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_linkat, 6, 0),
        // Everything newer than kernel 5.4 (clone3 = 435 onwards: close_range, openat2,
        // faccessat2, epoll_pwait2, fchmodat2, ...), as Android 12 on a 5.4 kernel refuses.
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 435, 4, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_rseq, 3, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_set_robust_list, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 3, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP), // data 0, like bionic's filter
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 1), // EPERM, like SELinux on link
        // socket(): an audit netlink socket gets EACCES, as SELinux answers apps.
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 16 /* AF_NETLINK */, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 9 /* NETLINK_AUDIT */, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 13), // EACCES
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {.len = sizeof f / sizeof f[0], .filter = f};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog)) {
        perror("seccomp");
        return 1;
    }
    execv(argv[1], argv + 1);
    perror("execv");
    return 127;
}
