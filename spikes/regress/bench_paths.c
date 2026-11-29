#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <time.h>
static long now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000L + t.tv_nsec; }
int main(void) {
    int n = 100000; struct stat st; long t0 = now();
    for (int i = 0; i < n; i++) fstatat(AT_FDCWD, "/dev/null", &st, 0);
    long t1 = now();
    for (int i = 0; i < n; i++) fstatat(AT_FDCWD, "/etc", &st, 0);
    long t2 = now();
    for (int i = 0; i < n; i++) fstatat(AT_FDCWD, "/usr/lib/x86_64-linux-gnu/libc.so.6", &st, 0);
    long t3 = now();
    printf("host /dev/null %ld ns | /etc %ld ns | deep path %ld ns\n", (t1-t0)/n, (t2-t1)/n, (t3-t2)/n);
}
