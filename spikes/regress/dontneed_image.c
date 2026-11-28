// A program's own data must survive madvise(MADV_DONTNEED): natively its segments are mapped
// from the file, so dropped pages come back from the file. The loader used to copy segments
// into anonymous memory, where dropped pages come back as zeros: Claude Code drops 73 MB of
// its embedded app this way and then read zeros for the code of `claude install`.
// Usage: dontneed_image   (prints "image-ok" or what went wrong; exit status 0 on success)
#include <stdint.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

#define SIZE (1 << 20)
// Initialised, writable data: lands in a file-backed data segment, not .bss.
static unsigned char data[SIZE] = {[0] = 1, [SIZE / 2] = 2, [SIZE - 1] = 3};
// Read-only data as well.
static const unsigned char rodata[SIZE] = {[0] = 4, [SIZE / 2] = 5, [SIZE - 1] = 6};

static int check(const char *name, const volatile unsigned char *p, unsigned char a, unsigned char b, unsigned char c) {
    long page = sysconf(_SC_PAGESIZE);
    uintptr_t start = ((uintptr_t)p + page - 1) & ~(uintptr_t)(page - 1);
    uintptr_t end = ((uintptr_t)p + SIZE) & ~(uintptr_t)(page - 1);
    if (madvise((void *)start, end - start, MADV_DONTNEED) != 0) { perror("madvise"); return 1; }
    if (p[0] != a || p[SIZE / 2] != b || p[SIZE - 1] != c) {
        printf("%s lost after MADV_DONTNEED: %d %d %d\n", name, p[0], p[SIZE / 2], p[SIZE - 1]);
        return 1;
    }
    return 0;
}

int main(void) {
    int bad = check("data", data, 1, 2, 3) | check("rodata", rodata, 4, 5, 6);
    if (!bad) puts("image-ok");
    return bad;
}
