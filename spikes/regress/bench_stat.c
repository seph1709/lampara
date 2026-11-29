// Cost of one path syscall: N fstatat calls, relative (to a directory descriptor, as find,
// git and tar make them) and absolute (as most programs do). Prints nanoseconds per call.
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <time.h>

static long now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000L + t.tv_nsec; }

int main(int argc, char **argv) {
    int n = argc > 1 ? atoi(argv[1]) : 200000;
    struct stat st;
    int dir = open("/usr/bin", O_RDONLY | O_DIRECTORY);
    long t0 = now();
    for (int i = 0; i < n; i++) fstatat(dir, "env", &st, AT_SYMLINK_NOFOLLOW);
    long t1 = now();
    for (int i = 0; i < n; i++) fstatat(AT_FDCWD, "/usr/bin/env", &st, 0);
    long t2 = now();
    for (int i = 0; i < n; i++) { int fd = open("/usr/bin/env", O_RDONLY); close(fd); }
    long t3 = now();
    printf("relative %ld ns  absolute %ld ns  open+close %ld ns\n", (t1 - t0) / n, (t2 - t1) / n, (t3 - t2) / n);
    return 0;
}
