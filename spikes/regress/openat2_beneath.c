// openat2 with the guest's own scoping (RESOLVE_BENEATH, RESOLVE_IN_ROOT), as GNU tar 1.35
// opens each directory it extracts into: relative to the working directory or a descriptor,
// kept beneath it by the kernel, never rewritten (that was EINVAL). Prints "ok" or what differs.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static int failed;
#define CHECK(c, ...) do { if (!(c)) { printf("FAIL %s: ", #c); printf(__VA_ARGS__); printf("\n"); failed = 1; } } while (0)

static long o2(int dirfd, const char *p, unsigned long long resolve) {
    struct open_how h = {.flags = O_RDONLY | O_PATH | O_DIRECTORY | O_CLOEXEC, .resolve = resolve};
    return syscall(SYS_openat2, dirfd, p, &h, sizeof h);
}

int main(void) {
    mkdir("/tmp/.o2", 0755);
    mkdir("/tmp/.o2/a", 0755);
    mkdir("/tmp/.o2/a/b", 0755);
    if (chdir("/tmp/.o2")) return 1;
    long fd = o2(AT_FDCWD, "a/b/", RESOLVE_BENEATH);
    if (fd < 0 && errno == ENOSYS) {
        printf("ok\n");   // no openat2 here (the kernel's or Android's): callers fall back to openat
        return 0;
    }
    CHECK(fd >= 0, "beneath the working directory: %s", strerror(errno));
    int a = open("a", O_RDONLY | O_DIRECTORY);
    fd = o2(a, "b", RESOLVE_BENEATH);
    CHECK(fd >= 0, "beneath a descriptor: %s", strerror(errno));
    fd = o2(a, "../..", RESOLVE_BENEATH);
    CHECK(fd < 0 && errno == EXDEV, "climbing out: %ld %s", fd, strerror(errno));
    fd = o2(a, "/tmp", RESOLVE_BENEATH);
    CHECK(fd < 0 && errno == EXDEV, "an absolute path: %ld %s", fd, strerror(errno));
    fd = o2(a, "/b", RESOLVE_IN_ROOT);
    CHECK(fd >= 0, "the guest's own root (a descriptor): %s", strerror(errno));
    fd = o2(AT_FDCWD, "/tmp/.o2/a", 0);
    CHECK(fd >= 0, "no scoping, absolute in the rootfs: %s", strerror(errno));
    if (!failed) printf("ok\n");
    return failed;
}
