// Regression: renameat has four arguments; a fifth register holding leftovers must not be read
// as flags. On an arm64 phone, glibc's rename() (implemented with renameat) failed with EINVAL
// because the runtime took x4 as renameat2 flags. This issues renameat with junk in that slot.
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    long r = syscall(SYS_renameat, AT_FDCWD, argv[1], AT_FDCWD, argv[2], 0xdeadbeefL);
    if (r != 0) { perror("renameat"); return 1; }
    puts("renameat-ok");
    return 0;
}
