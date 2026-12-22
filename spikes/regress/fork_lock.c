// A program with threads forks while they look paths up. The child has the forking thread only: a
// lock of the runtime's that another thread held at that moment stays held in it for ever, and
// the child's first absolute path spun at 100% CPU (Python multiprocessing, Node, Chromium).
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static void *look(void *p) {
    struct stat st;
    for (;;) stat("/usr/bin/env", &st);
    return p;
}

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

int main(void) {
    pthread_t t;
    for (int i = 0; i < 4; i++) pthread_create(&t, NULL, look, NULL);
    double end = now() + 5;
    int forks = 0, stuck = 0;
    while (now() < end && !stuck) {
        pid_t c = fork();
        if (c == 0) {
            struct stat st;
            _exit(stat("/usr/bin/env", &st) != 0);
        }
        forks++;
        double limit = now() + 3;
        while (waitpid(c, NULL, WNOHANG) == 0) {
            if (now() > limit) {
                stuck = 1;
                kill(c, SIGKILL);
                waitpid(c, NULL, 0);
                break;
            }
            usleep(100);
        }
    }
    if (stuck) printf("stuck: child %d never came back from stat\n", forks);
    else printf("ok\n");
    return stuck;
}
