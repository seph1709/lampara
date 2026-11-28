// posix_spawn-style child on a small stack: glibc runs the child of posix_spawn (make, many
// build tools) with CLONE_VM | CLONE_VFORK on a private stack of about 36 KiB, and it calls
// execve there. Under the runtime the SIGSYS handler then runs on that small stack, so the
// handler's own stack use must fit (make's recipes crashed with SIGSEGV/SIGSYS).
// usage: spawn_stack <stack KiB> <program> [args]   -> exit status of the program, or 99
#define _GNU_SOURCE
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

static char **child_argv;
static int child(void *arg) {
    (void)arg;
    execv(child_argv[0], child_argv);
    _exit(127);
}

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    size_t size = (size_t)atoi(argv[1]) * 1024;
    child_argv = argv + 2;
    // A guard page below the stack, as glibc's spawn stack has: overflow faults at once.
    char *map = mmap(NULL, size + 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_STACK, -1, 0);
    if (map == MAP_FAILED) return 3;
    mprotect(map, 4096, PROT_NONE);
    pid_t pid = clone(child, map + 4096 + size, CLONE_VM | CLONE_VFORK | SIGCHLD, NULL);
    if (pid < 0) return 4;
    int st;
    waitpid(pid, &st, 0);
    if (WIFSIGNALED(st)) { printf("child killed by signal %d\n", WTERMSIG(st)); return 99; }
    return WEXITSTATUS(st);
}
