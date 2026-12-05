// The engine's layer unpacker (guest/docker/untar.c) on its own: a tar stream on stdin into
// the directory given. desktop-tests.sh runs it under the runtime on untar_layers.py's layers.
#include <stdarg.h>
#include <stdio.h>
int untar_fd(int fd, const char *root, char *err, size_t errn);
void log_engine(const char *fmt, ...) {
    va_list a;
    va_start(a, fmt);
    vfprintf(stderr, fmt, a);
    va_end(a);
    fputc('\n', stderr);
}
int main(int argc, char **argv) {
    char err[300] = "";
    if (argc != 2) return 2;
    int rc = untar_fd(0, argv[1], err, sizeof err);
    if (rc) fprintf(stderr, "error: %s\n", err);
    return rc ? 1 : 0;
}
