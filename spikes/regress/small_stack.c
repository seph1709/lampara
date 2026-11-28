// Code running on a small stack (a goroutine's few KiB, a coroutine, a vfork child on its
// parent's stack) makes path syscalls. The SIGSYS handler used to run right there and need
// ~25 KiB, overrunning into neighbouring memory: Go's runtime was corrupted (hangs, GC
// crashes). The handler now runs on its own per-thread stack (runtime/stacks.rs).
// usage: small_stack   -> prints "small-stack-ok"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <ucontext.h>
#include <unistd.h>

static ucontext_t main_ctx, small_ctx;
static int ok;

static void on_small_stack(void) {
    struct stat s;
    int n = 0;
    for (int i = 0; i < 200; i++) {
        n += stat("/etc/hostname", &s) == 0;
        int fd = open("/etc/os-release", O_RDONLY);
        if (fd >= 0) { n++; close(fd); }
    }
    ok = n == 400;
}

int main(void) {
    const size_t size = 8 * 1024;
    // A guard page below the small stack: any overrun faults at once instead of corrupting.
    char *m = mmap(NULL, size + 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    mprotect(m, 4096, PROT_NONE);
    getcontext(&small_ctx);
    small_ctx.uc_stack.ss_sp = m + 4096;
    small_ctx.uc_stack.ss_size = size;
    small_ctx.uc_link = &main_ctx;
    makecontext(&small_ctx, on_small_stack, 0);
    swapcontext(&main_ctx, &small_ctx);
    puts(ok ? "small-stack-ok" : "small-stack: calls failed");
    return ok ? 0 : 1;
}
