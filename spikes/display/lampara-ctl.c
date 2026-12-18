// lampara-ctl: one command to the display's control channel (Control.java), its answer printed
// (a tab in it as a new line: `windows` gives one window a line).
//   lampara-ctl windows | lampara-ctl window 3 minimize | lampara-ctl tap 640 300 | lampara-ctl shot
// Shipped in /.lampara/bin (spikes/build-apk.sh builds it static for each ABI).
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: lampara-ctl COMMAND [ARGS...]\n");
        return 2;
    }
    const char *path = getenv("LAMPARA_CONTROL");
    if (!path) path = "/tmp/.lampara-display/control";
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    snprintf(sa.sun_path, sizeof sa.sun_path, "%s", path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&sa, sizeof sa)) {
        perror(path);
        return 1;
    }
    char line[4096];
    size_t n = 0;
    for (int i = 1; i < argc && n < sizeof line - 2; i++)
        n += snprintf(line + n, sizeof line - 2 - n, i > 1 ? " %s" : "%s", argv[i]);
    line[n++] = '\n';
    if (write(fd, line, n) != (ssize_t)n) return 1;
    char reply[4096];
    ssize_t r, got = 0;
    while (got < (ssize_t)sizeof reply - 1 && (r = read(fd, reply + got, sizeof reply - 1 - got)) > 0) {
        got += r;
        if (memchr(reply, '\n', got)) break;
    }
    reply[got > 0 ? got : 0] = 0;
    for (char *c = reply; *c; c++)
        if (*c == '\t') *c = '\n';
    fputs(reply, stdout);
    return strncmp(reply, "ok", 2) != 0;
}
