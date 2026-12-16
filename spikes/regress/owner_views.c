// A normal user's own files show as theirs however the owner is asked for: by path, by
// descriptor (fstat), and by fstatat/statx with an empty path (AT_EMPTY_PATH), as Node and
// Bun do fstat. Claude Code refused its own temp directory when the last two showed root
// ("Temp directory /tmp/claude-1000 is owned by uid 0, expected 1000"). Their new symlinks
// and FIFOs are theirs too. Prints "ok" or what differs.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int failed;
static unsigned me;

static void expect(const char *what, unsigned uid) {
    if (uid != me) {
        printf("FAIL %s: uid %u, mine %u\n", what, uid, me);
        failed = 1;
    }
}

int main(void) {
    me = getuid();
    char d[64], p[96];
    snprintf(d, sizeof d, "/tmp/.owner-views-%u", me);
    snprintf(p, sizeof p, "rm -rf %s", d);
    if (system(p) != 0) return 2;
    if (mkdir(d, 0700) != 0) { printf("FAIL mkdir: %s\n", strerror(errno)); return 1; }

    struct stat st;
    struct statx sx;
    int fd = open(d, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
    if (fd < 0) { printf("FAIL open: %s\n", strerror(errno)); return 1; }
    if (fstat(fd, &st) == 0) expect("fstat", st.st_uid);
    if (fstatat(fd, "", &st, AT_EMPTY_PATH) == 0) expect("fstatat(fd, \"\", AT_EMPTY_PATH)", st.st_uid);
    if (statx(fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &sx) == 0) expect("statx(fd, \"\", AT_EMPTY_PATH)", sx.stx_uid);
    if (lstat(d, &st) == 0) expect("lstat", st.st_uid);
    if (statx(AT_FDCWD, d, AT_SYMLINK_NOFOLLOW, STATX_BASIC_STATS, &sx) == 0) expect("statx path", sx.stx_uid);
    if (chdir(d) == 0 && fstatat(AT_FDCWD, "", &st, AT_EMPTY_PATH) == 0) expect("fstatat(AT_FDCWD, \"\")", st.st_uid);

    snprintf(p, sizeof p, "%s/link", d);
    if (symlink("nowhere", p) != 0) printf("FAIL symlink: %s\n", strerror(errno)), failed = 1;
    else if (lstat(p, &st) == 0) expect("lstat of a new symlink", st.st_uid);
    snprintf(p, sizeof p, "%s/fifo", d);
    if (mkfifo(p, 0600) != 0) printf("FAIL mkfifo: %s\n", strerror(errno)), failed = 1;
    else {
        if (stat(p, &st) == 0) expect("stat of a new FIFO", st.st_uid);
        int f = open(p, O_RDWR);
        if (f >= 0 && fstat(f, &st) == 0) expect("fstat of a new FIFO", st.st_uid);
        if (f >= 0 && fstatat(f, "", &st, AT_EMPTY_PATH) == 0) expect("fstatat of a FIFO descriptor", st.st_uid);
    }
    snprintf(p, sizeof p, "%s/node", d);
    if (mknod(p, S_IFREG | 0600, 0) == 0 && stat(p, &st) == 0) expect("stat of a file made by mknod", st.st_uid);

    snprintf(p, sizeof p, "rm -rf %s", d);
    if (chdir("/") != 0 || system(p) != 0) return 2;
    if (!failed) printf("ok\n");
    return failed;
}
