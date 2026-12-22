// lampara-ctl: one command to the display's control channel (Control.java), its answer printed
// (a tab in it as a new line: `windows` gives one window a line).
//   lampara-ctl windows | lampara-ctl window 3 minimize | lampara-ctl tap 640 300 | lampara-ctl shot
// It never waits for ever: no answer within LAMPARA_TIMEOUT seconds (30) is an error, exit 3.
// Shipped in /.lampara/bin (spikes/build-apk.sh builds it static for each ABI).
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

static const char USAGE[] =
    "usage: lampara-ctl COMMAND [ARGS...]     (works in the background and with the phone locked)\n"
    "  windows                        one a line: ID FLAGS TITLE (s on screen, h minimized, m maximized)\n"
    "  window ID show|minimize|maximize|restore|close\n"
    "  shot [ID]                      a picture of the window: /tmp/.lampara-display/screen.png\n"
    "  size | tap X Y | move X Y | drag X1 Y1 X2 Y2 [MS] | scroll DY\n"
    "  down|up [left|right|middle]\n"
    "  ask MESSAGE                    a step for the person at the phone, in the window on screen: a\n"
    "                                 notification opens it; waits for Done (LAMPARA_TIMEOUT, 600)\n"
    "  --natural COMMAND ...          tap, move, drag, scroll, key or type the way a hand does (or LAMPARA_NATURAL=1)\n"
    "  type TEXT | key CODE | keydown CODE | keyup CODE      Linux key codes: 28 Enter, 1 Esc\n"
    "Prints \"ok ...\" (exit 0) or \"error ...\" (exit 1); exit 3: no answer in LAMPARA_TIMEOUT seconds (30; more for natural typing).\n";

static int failed(const char *what) {
    if (errno == EAGAIN || errno == EWOULDBLOCK) {
        fprintf(stderr, "error no answer from Lampara (is the app running?)\n");
        return 3;
    }
    perror(what);
    return 1;
}

int main(int argc, char **argv) {
    if (argc < 2 || !strcmp(argv[1], "--help") || !strcmp(argv[1], "help")) {
        fputs(USAGE, argc < 2 ? stderr : stdout);
        return argc < 2 ? 2 : 0;
    }
    const char *hand = getenv("LAMPARA_NATURAL");
    int natural = (hand && !strcmp(hand, "1")) || !strcmp(argv[1], "--natural");
    if (!strcmp(argv[1], "--natural")) {
        argv++;
        if (--argc < 2) {
            fputs(USAGE, stderr);
            return 2;
        }
    }
    const char *path = getenv("LAMPARA_CONTROL");
    if (!path) path = "/tmp/.lampara-display/control";
    const char *limit = getenv("LAMPARA_TIMEOUT");
    struct timeval wait = {.tv_sec = limit && atoi(limit) > 0 ? atoi(limit) : 30};
    int ask = !strcmp(argv[1], "ask"), limit_s = limit && atoi(limit) > 0 ? atoi(limit) : 600;
    if (ask) {
        natural = 0;
        wait.tv_sec = limit_s + 5; // the app's own answer comes first
    }
    if (natural) // typing takes about 0.2 s a character
        for (int i = 1; i < argc; i++) wait.tv_sec += (time_t)strlen(argv[i]) / 3;
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    snprintf(sa.sun_path, sizeof sa.sun_path, "%s", path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return failed("socket");
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &wait, sizeof wait);
    if (connect(fd, (struct sockaddr *)&sa, sizeof sa)) return failed(path);
    // One line: the arguments joined; a new line inside one is sent as 0x1e.
    size_t n = 0;
    for (int i = 1; i < argc; i++) n += strlen(argv[i]) + 1;
    char *line = malloc(n + sizeof "natural  2147483647 "), *at = line;
    if (!line) return failed("malloc");
    if (natural) at += sprintf(at, "natural ");
    if (ask) at += sprintf(at, "ask %d%s", limit_s, argc > 2 ? " " : "");
    for (int i = ask ? 2 : 1; i < argc; i++) at += sprintf(at, i > (ask ? 2 : 1) ? " %s" : "%s", argv[i]);
    for (char *c = line; c < at; c++)
        if (*c == '\n' || *c == '\r') *c = 0x1e;
    *at++ = '\n';
    for (char *p = line; p < at;) {
        ssize_t w = send(fd, p, (size_t)(at - p), MSG_NOSIGNAL);
        if (w < 0) return failed("send");
        p += w;
    }
    char part[4096], first = 0;
    for (;;) {
        ssize_t r = read(fd, part, sizeof part);
        if (r < 0) return failed("read");
        if (r == 0) {
            fprintf(stderr, "error Lampara closed the connection\n");
            return 1;
        }
        if (!first) first = part[0];
        for (ssize_t i = 0; i < r; i++) {
            putchar(part[i] == '\t' ? '\n' : part[i]);
            if (part[i] == '\n') return first != 'o';
        }
    }
}
