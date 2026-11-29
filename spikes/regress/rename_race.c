// Opens a path through a symlink with ".." (as /lib64/ld-linux-x86-64.so.2 is) while another thread renames files: the kernel
// answers a RESOLVE_IN_ROOT lookup that raced with a rename with EAGAIN and expects the caller
// to retry. The runtime once passed it on: during an apt install a program failed to start
// with "cannot open /lib64/ld-linux-x86-64.so.2 (errno 11)". Prints the failed opens (0).
#define _GNU_SOURCE
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <unistd.h>

static volatile int stop;

static void *renamer(void *arg) {
    (void)arg;
    while (!stop) {
        rename("/tmp/.t-race-a", "/tmp/.t-race-b");
        rename("/tmp/.t-race-b", "/tmp/.t-race-a");
    }
    return 0;
}

int main(void) {
    close(open("/tmp/.t-race-a", O_CREAT | O_WRONLY, 0644));
    unlink("/tmp/.t-race-link");
    if (symlink("../etc/hostname", "/tmp/.t-race-link")) { perror("symlink"); return 1; }
    pthread_t t;
    pthread_create(&t, 0, renamer, 0);
    int failed = 0;
    for (int i = 0; i < 20000; i++) {
        int fd = open("/tmp/.t-race-link", O_RDONLY);
        if (fd < 0) failed++;
        else close(fd);
    }
    stop = 1;
    pthread_join(t, 0);
    unlink("/tmp/.t-race-a");
    unlink("/tmp/.t-race-link");
    printf("failed opens: %d\n", failed);
    return failed != 0;
}
