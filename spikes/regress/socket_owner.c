// A normal user's new Unix socket is theirs (stat's owner), as Wine's clients check its
// server's ("socket is not owned by you"): bound by a relative name in a directory of theirs,
// as wineserver does, and by an absolute one. Prints "ok" or what differs.
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

static int failed;
#define CHECK(c, ...) do { if (!(c)) { printf("FAIL %s: ", #c); printf(__VA_ARGS__); printf("\n"); failed = 1; } } while (0)

static int bound(const char *p) {
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    strcpy(a.sun_path, p);
    unlink(p);
    return bind(s, (struct sockaddr *)&a, sizeof a) == 0 && listen(s, 1) == 0 ? s : -1;
}

int main(void) {
    char d[64];
    snprintf(d, sizeof d, "/tmp/.sockown-%u", getuid());
    mkdir(d, 0700);
    CHECK(chdir(d) == 0, "chdir: %s", strerror(errno));
    CHECK(bound("socket") >= 0, "bind relative: %s", strerror(errno));
    struct stat st;
    CHECK(lstat("socket", &st) == 0 && S_ISSOCK(st.st_mode) && st.st_uid == getuid(), "relative: uid %u, mine %u", st.st_uid, getuid());
    char p[96];
    snprintf(p, sizeof p, "%s/abs", d);
    CHECK(bound(p) >= 0, "bind absolute: %s", strerror(errno));
    CHECK(lstat(p, &st) == 0 && st.st_uid == getuid() && st.st_gid == getgid(), "absolute: %u:%u, mine %u:%u", st.st_uid, st.st_gid, getuid(), getgid());
    if (!failed) printf("ok\n");
    return failed;
}
