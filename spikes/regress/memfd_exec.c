// Runs programs that have no name on disk, as Alpine's apk runs every package script: a
// script in a memfd executed as /proc/self/fd/N, and this program itself copied into a memfd
// and started with fexecve (execveat AT_EMPTY_PATH). The runtime once turned the descriptor
// back into a rootfs path, which a memfd has not: "execve: Permission denied", exit 127.
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static int run(void (*child)(void)) {
    pid_t p = fork();
    if (p == 0) { child(); _exit(126); }
    int st;
    waitpid(p, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : 128;
}

static void script(void) {
    int fd = memfd_create("script", 0);
    const char *s = "#!/bin/sh\necho \"memfd script: $1\"\n";
    if (write(fd, s, strlen(s)) < 0) perror("write");
    char path[64];
    snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    char *argv[] = {"script", "ok", NULL};
    execve(path, argv, environ);
    perror("execve script");
}

static void binary(void) {
    int fd = memfd_create("binary", MFD_CLOEXEC);
    int self = open("/proc/self/exe", O_RDONLY);
    char buf[65536];
    ssize_t n;
    while ((n = read(self, buf, sizeof buf)) > 0) if (write(fd, buf, n) != n) perror("write");
    char *argv[] = {"binary", "--child", NULL};
    fexecve(fd, argv, environ);
    perror("fexecve");
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "--child") == 0) { puts("memfd binary: ok"); return 0; }
    fflush(stdout);
    int a = run(script);
    fflush(stdout);
    int b = run(binary);
    printf("rc %d %d\n", a, b);
    return a || b;
}
