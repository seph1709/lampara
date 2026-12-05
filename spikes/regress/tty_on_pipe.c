// A terminal request on a pipe answers ENOTTY, as Linux does, also where Android's policy
// refuses it with EACCES (tini, the init of many container images: "tcsetpgrp failed:
// Permission denied"). Run with stdin a pipe; prints the errno names.
#include <errno.h>
#include <stdio.h>
#include <termios.h>
#include <unistd.h>
static const char *name(int e) { return e == ENOTTY ? "ENOTTY" : e == EACCES ? "EACCES" : "other"; }
int main(void) {
    int r1 = tcsetpgrp(0, getpgrp()), e1 = errno;
    int r2 = isatty(0), e2 = errno;
    struct termios t;
    int r3 = tcgetattr(0, &t), e3 = errno;
    printf("tcsetpgrp=%d %s isatty=%d %s tcgetattr=%d %s\n", r1, name(e1), r2, name(e2), r3, name(e3));
    return 0;
}
