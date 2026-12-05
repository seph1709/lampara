// Reproduces Android's app seccomp filter on desktop: every syscall outside the platform's
// allowlist raises SIGSYS (SECCOMP_RET_TRAP, data 0), as on a phone. The allowlist is
// Android's own, generated from bionic's lists (gen_allowlist.py -> android_allowlist.h), not
// a hand-picked set: a hand-picked one let `accept` through, which every Android refuses (bionic
// has only accept4), and an X server's accept loop spun on a phone while every desktop test
// passed.
//
// On top of the allowlist, what real devices showed:
// - Every syscall newer than kernel 5.4 (435 onwards: clone3, close_range, openat2,
//   faccessat2, epoll_pwait2, fchmodat2, ...) plus rseq and set_robust_list trap: a Huawei
//   GOA-LX9 (Android 12, kernel 5.4) refused them.
// - An audit netlink socket gets EACCES, as SELinux answers apps (`su` said "System error").
// - Hard links fail with EPERM, as SELinux denies `link` on app data to apps (busybox tar
//   "can't create hardlink" on the same device). SECCOMP_RET_ERRNO stands in for SELinux.
//
// Usage: android_like <program> [args...]   (installs the filter, then execs the program)
#define _GNU_SOURCE
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdlib.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__x86_64__)
#define ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define ARCH AUDIT_ARCH_AARCH64
#endif

static const int ALLOWED[] = {
#include "android_allowlist.h"
};
#define NALLOWED (sizeof ALLOWED / sizeof ALLOWED[0])

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: android_like <program> [args...]\n"); return 2; }
    static struct sock_filter f[64 + 2 * NALLOWED];
    int n = 0;
#define I(x) (f[n++] = (struct sock_filter)x)
    I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)));
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH, 1, 0));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS));
    I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)));
    // Hard links: EPERM (SELinux).
#ifdef __NR_link
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_link, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 1));
#endif
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_linkat, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 1));
    // A 5.4 kernel's Android 12: newer calls, rseq and set_robust_list trap.
    I(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 435, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP));
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_rseq, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP));
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_set_robust_list, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP));
    // With ANDROID_LIKE_DENY_TTY=1: terminal requests (TCGETS 0x5401 .. 0x545F) get EACCES, as
    // Android's policy answers them on pipes and files (where Linux says ENOTTY). Only on
    // request: it refuses them on real terminals too, which a phone does not.
    if (getenv("ANDROID_LIKE_DENY_TTY")) {
        I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 4));
        I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])));
        I(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x5460, 2, 0));
        I(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x5401, 0, 1));
        I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 13)); // EACCES
        I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)));
    }
    // socket(): an audit netlink socket gets EACCES (SELinux); other sockets are allowed.
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 0, 6));
    I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])));
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 16 /* AF_NETLINK */, 0, 3));
    I(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])));
    I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 9 /* NETLINK_AUDIT */, 0, 1));
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | 13)); // EACCES
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    // The allowlist; anything else traps, as bionic's filter does.
    for (size_t i = 0; i < NALLOWED; i++) {
        I(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (unsigned)ALLOWED[i], 0, 1));
        I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));
    }
    I(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP)); // data 0, like bionic's filter
#undef I
    struct sock_fprog prog = {.len = (unsigned short)n, .filter = f};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog)) {
        perror("seccomp");
        return 1;
    }
    execv(argv[1], argv + 1);
    perror("execv");
    return 127;
}
