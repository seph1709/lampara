// io_uring performs file operations without system calls, so the runtime cannot translate
// their paths: Node's fs.promises (libuv) wrote to the host's /tmp. The runtime answers
// io_uring_setup as a kernel without io_uring does (ENOSYS), and its users fall back.
// usage: io_uring_refused   -> prints "io_uring-refused" (exit 0), else what happened
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

int main(void) {
    unsigned char params[120];
    memset(params, 0, sizeof params);
    long fd = syscall(425 /* io_uring_setup */, 4, params);
    if (fd < 0 && errno == ENOSYS) { puts("io_uring-refused"); return 0; }
    printf("io_uring_setup returned %ld (errno %d): paths would bypass the runtime\n", fd, errno);
    return 1;
}
