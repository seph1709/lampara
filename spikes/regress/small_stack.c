// Code running on a small stack (a goroutine's few KiB, a vfork child on its parent's stack)
// makes path syscalls. The SIGSYS handler used to run right there and need ~25 KiB, overrunning
// into neighbouring memory: Go's runtime was corrupted (hangs, GC crashes). The handler now
// runs on its own per-thread stack (runtime/stacks.rs). Uses clone(), so it builds with glibc
// and with Android's bionic (which has no makecontext).
// usage: small_stack   -> prints "small-stack-ok"
#define _GNU_SOURCE
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static volatile int calls_ok;

static int on_small_stack(void *arg) {
    (void)arg;
    struct stat s;
    int n = 0;
    for (int i = 0; i < 200; i++) {
        n += stat("/etc/hostname", &s) == 0;
        int fd = open("/etc/os-release", O_RDONLY);
        if (fd >= 0) { n++; close(fd); }
    }
    calls_ok = n; // shared memory (CLONE_VM): the parent reads it
    return 0;
}

int main(void) {
    const size_t size = 8 * 1024;
    // A guard page below the small stack: any overrun faults at once instead of corrupting.
    char *m = mmap(NULL, size + 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) return 2;
    mprotect(m, 4096, PROT_NONE);
    pid_t pid = clone(on_small_stack, m + 4096 + size, CLONE_VM | SIGCHLD, NULL);
    if (pid < 0) return 3;
    int st;
    waitpid(pid, &st, 0);
    if (WIFSIGNALED(st)) { printf("small-stack: killed by signal %d\n", WTERMSIG(st)); return 1; }
    puts(calls_ok == 400 ? "small-stack-ok" : "small-stack: calls failed");
    return calls_ok == 400 ? 0 : 1;
}
