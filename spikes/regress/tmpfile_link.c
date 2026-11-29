// Names an anonymous O_TMPFILE file by linking /proc/self/fd/N with AT_SYMLINK_FOLLOW, the
// atomic-write idiom of Alpine's apk, systemd and glib. The runtime once dropped the flag, so
// the kernel linked the magic symlink itself: EXDEV, and `apk update` fetched no index.
// Under Android's no-hard-links rule the runtime copies the file the link leads to.
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(void) {
    int fd = open("/tmp", O_TMPFILE | O_RDWR, 0644);
    if (fd < 0) { perror("O_TMPFILE"); return 1; }
    if (write(fd, "tmpfile-linked\n", 15) != 15) { perror("write"); return 1; }
    char proc[64];
    snprintf(proc, sizeof proc, "/proc/self/fd/%d", fd);
    unlink("/tmp/.t-named");
    if (linkat(AT_FDCWD, proc, AT_FDCWD, "/tmp/.t-named", AT_SYMLINK_FOLLOW) != 0) { perror("linkat"); return 1; }
    close(fd);
    char buf[32] = {0};
    int in = open("/tmp/.t-named", O_RDONLY);
    if (in < 0 || read(in, buf, sizeof buf - 1) <= 0) { perror("read back"); return 1; }
    unlink("/tmp/.t-named");
    fputs(buf, stdout);
    return strcmp(buf, "tmpfile-linked\n") != 0;
}
