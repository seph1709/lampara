// Closes every descriptor it can list in /proc/self/fd, rereading until none is left beyond
// stdio: how pacman (and daemons) clear descriptors before running a program. The runtime's
// root descriptor cannot be closed, and was listed, so the loop never ended: it is hidden.
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(void) {
    for (int round = 0; round < 1000; round++) {
        DIR *d = opendir("/proc/self/fd");
        if (!d) { perror("opendir"); return 1; }
        int self = dirfd(d), left = 0;
        struct dirent *e;
        while ((e = readdir(d))) {
            if (e->d_name[0] == '.') continue;
            int fd = atoi(e->d_name);
            if (fd > 2 && fd != self) { close(fd); left++; }
        }
        closedir(d);
        if (!left) { printf("closed all after %d rounds\n", round); return 0; }
    }
    puts("still listing descriptors after 1000 rounds");
    return 1;
}
