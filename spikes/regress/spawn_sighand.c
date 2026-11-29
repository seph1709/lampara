// Starts a child with posix_spawn and system(). glibc 2.40+ uses clone3 with
// CLONE_CLEAR_SIGHAND, which reset the runtime's SIGSYS handler in the child: its first
// trapped call (the execve) killed it, and every spawn failed. The runtime answers clone3
// with ENOSYS (as Android 12's filter does), so libc falls back to clone.
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/wait.h>

extern char **environ;

int main(void) {
    pid_t pid;
    char *argv[] = {"sh", "-c", "exit 7", NULL};
    if (posix_spawn(&pid, "/bin/sh", NULL, NULL, argv, environ) != 0) { perror("posix_spawn"); return 1; }
    int st;
    waitpid(pid, &st, 0);
    int sys = system("exit 3");
    printf("spawn %d system %d\n", WIFEXITED(st) ? WEXITSTATUS(st) : -1, WIFEXITED(sys) ? WEXITSTATUS(sys) : -1);
    return 0;
}
