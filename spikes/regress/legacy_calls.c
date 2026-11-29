// x86_64's older calls, each with a meaning to check: Android x86_64 refuses them to apps
// (bionic uses the newer ones), and the runtime answers each with its replacement (legacy.rs).
// On Android 15 x86_64, busybox tar -z failed on dup2 and no distribution could be unpacked.
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define CALL(...) syscall(__VA_ARGS__)

int main(void) {
#ifdef __x86_64__
    int p[2];
    printf("pipe %ld\n", CALL(SYS_pipe, p));
    printf("dup2 %d\n", CALL(SYS_dup2, p[0], 100) == 100);
    printf("dup2 same %d\n", CALL(SYS_dup2, 100, 100) == 100);
    printf("dup2 bad %d\n", CALL(SYS_dup2, 999, 999) < 0 && errno == EBADF);
    if (write(p[1], "x", 1) != 1) return 1;
    struct pollfd f = {p[0], POLLIN, 0};
    printf("poll %ld\n", CALL(SYS_poll, &f, 1, 1000));
    struct pollfd g = {p[1], 0, 0};
    printf("poll timeout %ld\n", CALL(SYS_poll, &g, 1, 10));
    printf("epoll %d\n", CALL(SYS_epoll_create, 1) >= 0 && CALL(SYS_epoll_create, 0) < 0 && errno == EINVAL);
    printf("inotify %d eventfd %d\n", CALL(SYS_inotify_init) >= 0, CALL(SYS_eventfd, 0) >= 0);
    long first = CALL(SYS_alarm, 100);
    long left = CALL(SYS_alarm, 0);
    printf("alarm %ld then %ld\n", first, left);
    printf("getpgrp %d\n", CALL(SYS_getpgrp) == getpgid(0));
    time_t t = 0;
    long now = CALL(SYS_time, &t);
    printf("time %d\n", now > 1700000000 && now == t);
    pid_t c = CALL(SYS_fork);
    if (c == 0) _exit(7);
    int st;
    waitpid(c, &st, 0);
    printf("fork %d\n", WEXITSTATUS(st));
#endif
    puts("legacy-ok");
    return 0;
}
