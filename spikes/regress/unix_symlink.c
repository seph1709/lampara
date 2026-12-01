// A Unix socket reached through an absolute symlink stays in the guest's tree (ADR-0023):
// socket paths are resolved inside the root like every other path. Glued onto the root
// unresolved, the kernel followed a link such as Debian's /var/run -> /run on the host, and
// the docker CLI reached the host's own Docker daemon. Prints "connected" when it stays inside.
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

int main(void) {
    mkdir("/tmp/.us-real", 0755);
    unlink("/tmp/.us-real/s");
    unlink("/tmp/.us-link");
    if (symlink("/tmp/.us-real", "/tmp/.us-link") != 0) { perror("symlink"); return 1; }
    int l = socket(AF_UNIX, SOCK_STREAM, 0), c = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    strcpy(a.sun_path, "/tmp/.us-link/s"); // bind through the link: the socket lands in .us-real
    if (bind(l, (struct sockaddr *)&a, sizeof a) != 0 || listen(l, 1) != 0) { perror("bind"); return 1; }
    struct stat st;
    if (stat("/tmp/.us-real/s", &st) != 0) { puts("not in the guest's directory"); return 1; }
    strcpy(a.sun_path, "/tmp/.us-real/s");
    if (connect(c, (struct sockaddr *)&a, sizeof a) != 0) { perror("connect"); return 1; }
    strcpy(a.sun_path, "/tmp/.us-link/s");
    int c2 = socket(AF_UNIX, SOCK_STREAM, 0);
    if (connect(c2, (struct sockaddr *)&a, sizeof a) != 0) { perror("connect through the link"); return 1; }
    puts("connected");
    return 0;
}
