// Spike: cost of the guest runtime's core mechanism, measured, not estimated.
//
// Installs a seccomp filter that traps one syscall (getppid stands in for openat) with
// SECCOMP_RET_TRAP, and allows everything else. A SIGSYS handler re-issues the call with a
// marker argument the filter lets through (the real runtime allows its own syscalls by
// instruction pointer instead), writes the result into the saved registers and returns.
//
// Reports, in ns per call:
//   baseline   getpid with no filter installed
//   android    getpid with an allow-all filter, standing in for the one zygote gives every app
//   allowed    getpid with our filter on top (what we add to every syscall on Android)
//   trapped    getppid through the trap and handler (cost of every path syscall)
//
// Build: cc -O2 -o trap_cost trap_cost.c      Run: ./trap_cost [iterations]
#define _GNU_SOURCE
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <time.h>
#include <unistd.h>

#if defined(__x86_64__)
#define ARCH AUDIT_ARCH_X86_64
#define SET_RET(uc, v) ((uc)->uc_mcontext.gregs[REG_RAX] = (v))
#elif defined(__aarch64__)
#define ARCH AUDIT_ARCH_AARCH64
#define SET_RET(uc, v) ((uc)->uc_mcontext.regs[0] = (v))
#else
#error unsupported architecture
#endif

#define MARKER 0x4c414d50u /* "LAMP": low 32 bits of arg0 that the filter lets through */

static void on_sigsys(int sig, siginfo_t *si, void *ctx) {
    (void)sig;
    ucontext_t *uc = ctx;
    long r = syscall(si->si_syscall, (long)MARKER);
    SET_RET(uc, r);
}

static int install_filter(void) {
    struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getppid, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, MARKER, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {.len = sizeof f / sizeof f[0], .filter = f};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
}

// Stands in for the seccomp filter zygote installs in every Android app before our code runs.
static int install_allow_all(void) {
    struct sock_filter f[] = {BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)};
    struct sock_fprog prog = {.len = 1, .filter = f};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
}

static double now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e9 + t.tv_nsec;
}

static double per_call(long nr, long n) {
    double best = 1e18;
    for (int round = 0; round < 5; round++) { // best of 5 rounds: least scheduler noise
        double t0 = now_ns();
        for (long i = 0; i < n; i++) syscall(nr);
        double ns = (now_ns() - t0) / n;
        if (ns < best) best = ns;
    }
    return best;
}

int main(int argc, char **argv) {
    long n = argc > 1 ? atol(argv[1]) : 200000;
    pid_t ppid = getppid();

    double baseline = per_call(__NR_getpid, n);
    if (install_allow_all()) {
        perror("seccomp (zygote stand-in)");
        return 1;
    }
    double zygote = per_call(__NR_getpid, n);

    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = on_sigsys;
    sa.sa_flags = SA_SIGINFO;
    if (sigaction(SIGSYS, &sa, NULL) || install_filter()) {
        perror("seccomp setup");
        return 1;
    }

    if (syscall(__NR_getppid) != ppid) {
        fprintf(stderr, "trapped call returned the wrong result\n");
        return 1;
    }
    double allowed = per_call(__NR_getpid, n);
    double trapped = per_call(__NR_getppid, n);

    printf("baseline  %7.1f ns  getpid, no filter\n", baseline);
    printf("android   %7.1f ns  getpid, zygote-like filter only (+%.1f ns)\n", zygote, zygote - baseline);
    printf("allowed   %7.1f ns  getpid, + our filter (our cost: +%.1f ns)\n", allowed, allowed - zygote);
    printf("trapped   %7.1f ns  getppid via SIGSYS handler (our cost: +%.1f ns)\n", trapped, trapped - zygote);
    return 0;
}
