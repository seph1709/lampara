// Hard links made before their contents (ADR-0009, handler.rs linkcopy): rpm creates a
// file empty with mode 0200, links its other names to it, writes and chmods through one
// descriptor, then renames every name into place. Hard links are copies here (Android
// refuses link), so the other names must be brought in step on rename, and the copy must
// read a source that only root could. Prints "6 644 6 644 6 644" when every name shows
// the contents and mode.
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

int main(void) {
    mkdir("/tmp/.lw-dir", 0755); // not the program's own name (/tmp/.t-lw)
    int d = open("/tmp/.lw-dir", O_RDONLY | O_DIRECTORY);
    const char *names[] = {"a", "b", "c"};
    const char *temps[] = {"a;t", "b;t", "c;t"};
    for (int i = 0; i < 3; i++) { unlinkat(d, names[i], 0); unlinkat(d, temps[i], 0); }
    int fd = openat(d, "a;t", O_WRONLY | O_CREAT | O_EXCL, 0200);
    fchmod(fd, 0);
    if (linkat(d, "a;t", d, "b;t", 0) != 0 || linkat(d, "a;t", d, "c;t", 0) != 0) { perror("linkat"); return 1; }
    if (write(fd, "hello\n", 6) != 6) return 1;
    fchmod(fd, 0644);
    close(fd);
    renameat(d, "a;t", d, "a");
    renameat(d, "b;t", d, "b");
    renameat(d, "c;t", d, "c");
    for (int i = 0; i < 3; i++) {
        struct stat st;
        fstatat(d, names[i], &st, 0);
        printf("%s%ld %o", i ? " " : "", (long)st.st_size, st.st_mode & 0777);
    }
    printf("\n");
    return 0;
}
