// Every *at call whose flags change what it acts on, run on real files: the empty path on a
// descriptor (AT_EMPTY_PATH), not following a final symlink, renameat2's modes, AT_REMOVEDIR,
// AT_EACCESS. The runtime resolves paths itself and reissues the calls; it once dropped the
// flags of linkat (apk) and fchmodat2 (systemd-sysusers). Each line prints the call's result;
// under the runtime the output must equal a native run's.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static void show(const char *what, long r) {
    printf("%s: %s\n", what, r < 0 ? strerror(errno) : "ok");
}

int main(void) {
    const char *d = "/tmp/.t-flags.d";
    char p[256];
    snprintf(p, sizeof p, "rm -rf %s", d);
    if (system(p)) return 1;
    mkdir(d, 0755);
    if (chdir(d)) return 1;
    int f = open("file", O_CREAT | O_RDWR, 0644);
    if (symlink("file", "link") || mkdir("dir", 0755)) return 1;
    int opath = open("file", O_PATH);
    int lpath = open("link", O_PATH | O_NOFOLLOW);
    struct stat st;
    struct statx sx;

    show("fstatat empty", fstatat(opath, "", &st, AT_EMPTY_PATH));
    printf("  mode %o\n", st.st_mode & 0170000);
    show("fstatat nofollow link", fstatat(AT_FDCWD, "link", &st, AT_SYMLINK_NOFOLLOW));
    printf("  is link %d\n", S_ISLNK(st.st_mode));
    show("fstatat empty on link fd", fstatat(lpath, "", &st, AT_EMPTY_PATH));
    printf("  is link %d\n", S_ISLNK(st.st_mode));
    show("statx empty", statx(opath, "", AT_EMPTY_PATH, STATX_MODE, &sx));
    show("statx nofollow link", statx(AT_FDCWD, "link", AT_SYMLINK_NOFOLLOW, STATX_MODE, &sx));
    printf("  is link %d\n", S_ISLNK(sx.stx_mode));
    show("fchmodat2 empty", syscall(452, opath, "", 0600, AT_EMPTY_PATH));
    fstatat(AT_FDCWD, "file", &st, 0);
    printf("  mode now %o\n", st.st_mode & 0777);
    show("fchmodat2 nofollow on link", syscall(452, AT_FDCWD, "link", 0600, AT_SYMLINK_NOFOLLOW));
    show("fchownat empty", fchownat(opath, "", getuid(), getgid(), AT_EMPTY_PATH));
    show("fchownat nofollow link", fchownat(AT_FDCWD, "link", getuid(), getgid(), AT_SYMLINK_NOFOLLOW));
    show("faccessat2 empty", syscall(SYS_faccessat2, opath, "", R_OK, AT_EMPTY_PATH));
    show("faccessat2 eaccess", syscall(SYS_faccessat2, AT_FDCWD, "file", R_OK, AT_EACCESS));
    char buf[64] = {0};
    long n = readlinkat(lpath, "", buf, sizeof buf - 1);
    show("readlinkat empty on link fd", n);
    printf("  target %s\n", n > 0 ? buf : "-");
    struct timespec ts[2] = {{1000000000, 0}, {1000000000, 0}};
    show("utimensat fd (NULL path)", syscall(SYS_utimensat, f, NULL, ts, 0));
    show("utimensat empty", utimensat(opath, "", ts, AT_EMPTY_PATH));
    show("utimensat nofollow link", utimensat(AT_FDCWD, "link", ts, AT_SYMLINK_NOFOLLOW));
    fstatat(AT_FDCWD, "link", &st, AT_SYMLINK_NOFOLLOW);
    printf("  link mtime %ld\n", (long)st.st_mtime);
    int g = open("other", O_CREAT | O_RDWR, 0644);
    close(g);
    show("renameat2 noreplace onto existing", renameat2(AT_FDCWD, "other", AT_FDCWD, "file", RENAME_NOREPLACE));
    show("renameat2 exchange", renameat2(AT_FDCWD, "other", AT_FDCWD, "file", RENAME_EXCHANGE));
    show("unlinkat removedir on file", unlinkat(AT_FDCWD, "other", AT_REMOVEDIR));
    show("unlinkat removedir on dir", unlinkat(AT_FDCWD, "dir", AT_REMOVEDIR));
    show("unlinkat no flag on dir-less name", unlinkat(AT_FDCWD, "dir", 0));
    if (chdir("/")) return 1;
    snprintf(p, sizeof p, "rm -rf %s", d);
    return system(p);
}
