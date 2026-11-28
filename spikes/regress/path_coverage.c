// Path syscall coverage. Every syscall that takes a path is called on a path that exists only
// inside the rootfs, so an untranslated call fails with ENOENT on any host.
//
// Why: the desktop host is Ubuntu too, so an untranslated call on /var/... quietly used the
// host's own folder and passed. On a phone it failed: apt's statvfs on /var/cache/apt/archives
// answered ENOENT (Android has no /var).
//
// Usage (inside the runtime): path_coverage <dir-only-in-rootfs>
//   The directory must contain a regular file "f", a symlink "l" -> "f", and a copy of
//   a program that exits 0 named "true".
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/xattr.h>
#include <unistd.h>
#include <utime.h>

static int failures;

/// Runs `prog` in a child with execveat (or fexecve when `use_fd`); returns its exit status.
static long run_child(const char *prog, int use_fd) {
    pid_t pid = fork();
    if (pid == 0) {
        char *argv[] = {"true", NULL}, *envp[] = {NULL};
        if (use_fd) {
            int fd = open(prog, O_RDONLY | O_CLOEXEC);
            fexecve(fd, argv, envp);
        } else {
            syscall(SYS_execveat, AT_FDCWD, prog, argv, envp, 0);
        }
        _exit(errno == ENOENT ? 99 : 98);
    }
    int st;
    waitpid(pid, &st, 0);
    if (WIFEXITED(st) && WEXITSTATUS(st) == 99) { errno = ENOENT; return -1; }
    if (!WIFEXITED(st) || WEXITSTATUS(st) != 0) printf("NOTE %s exit status %d\n", use_fd ? "fexecve" : "execveat", st);
    return 0;
}

static void expect(const char *what, long r) {
    // ENOENT means the call looked somewhere other than the rootfs. Other errors (ENODATA,
    // ENOTSUP, EPERM) are the filesystem's real answers and fine here.
    if (r < 0 && errno == ENOENT) {
        printf("UNTRANSLATED %s: %s\n", what, strerror(errno));
        failures++;
    }
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    char f[4096], l[4096], d2[4096], g[4096];
    snprintf(f, sizeof f, "%s/f", argv[1]);
    snprintf(l, sizeof l, "%s/l", argv[1]);
    snprintf(d2, sizeof d2, "%s/sub", argv[1]);
    snprintf(g, sizeof g, "%s/g", argv[1]);
    struct stat st;
    struct statfs sfs;
    char buf[256];

    expect("stat", stat(f, &st));
    expect("lstat", lstat(l, &st));
    expect("statfs", statfs(argv[1], &sfs));
    expect("access", access(f, R_OK));
    expect("faccessat(AT_EACCESS)", faccessat(AT_FDCWD, f, R_OK, AT_EACCESS));
    expect("readlink", readlink(l, buf, sizeof buf));
    expect("open", open(f, O_RDONLY));
    expect("chdir", chdir(argv[1]));
    expect("getxattr", getxattr(f, "user.lampara", buf, sizeof buf));
    expect("lgetxattr", lgetxattr(l, "user.lampara", buf, sizeof buf));
    expect("listxattr", listxattr(f, buf, sizeof buf));
    expect("llistxattr", llistxattr(l, buf, sizeof buf));
    expect("setxattr", setxattr(f, "user.lampara", "1", 1, 0));
    expect("removexattr", removexattr(f, "user.lampara"));
    int in = inotify_init1(IN_CLOEXEC);
    expect("inotify_add_watch", inotify_add_watch(in, argv[1], IN_CREATE));
    expect("utimes", utimes(f, NULL));
    expect("utime", utime(f, NULL));
    expect("utimensat", utimensat(AT_FDCWD, f, NULL, 0));
    expect("chmod", chmod(f, 0644));
    expect("truncate", truncate(f, 0));
    expect("mkdir", mkdir(d2, 0755));
    expect("rmdir", rmdir(d2));
    expect("link", link(f, g));
    expect("rename", rename(g, d2));
    expect("unlink", unlink(d2));
    expect("symlink+unlink", symlink("f", g) == 0 ? unlink(g) : -1);
    expect("statx", syscall(SYS_statx, AT_FDCWD, f, 0, 0x7ff, buf));
#ifdef SYS_utime
    expect("utime(raw syscall)", syscall(SYS_utime, f, NULL));
    expect("utimes(raw syscall)", syscall(SYS_utimes, f, NULL));
    expect("futimesat(raw syscall)", syscall(SYS_futimesat, AT_FDCWD, f, NULL));
#endif
    char prog[4096];
    snprintf(prog, sizeof prog, "%s/true", argv[1]);
    expect("execveat", run_child(prog, 0));
    expect("fexecve", run_child(prog, 1));
    char sock[4096];
    snprintf(sock, sizeof sock, "%s/s", argv[1]);
    struct sockaddr_un un = {.sun_family = AF_UNIX};
    strncpy(un.sun_path, sock, sizeof un.sun_path - 1);
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    expect("bind(AF_UNIX)", bind(srv, (struct sockaddr *)&un, sizeof un));
    listen(srv, 1);
    int cli = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    expect("connect(AF_UNIX)", connect(cli, (struct sockaddr *)&un, sizeof un));
    expect("unlink(socket)", unlink(sock));
    // Refused calls must answer with their own error (EPERM, ENOSYS), never ENOENT.
    expect("chroot (refused)", chroot(argv[1]));
    expect("mount (refused)", mount("none", argv[1], "tmpfs", 0, NULL));

    if (failures == 0) puts("all-paths-translated");
    return failures != 0;
}
