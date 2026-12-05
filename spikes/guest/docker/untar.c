// Layer unpacking: a tar stream (ustar, GNU long names, PAX) into an image's root, with OCI
// whiteouts applied as they come.
//
// Under the runtime every path call traps, and its cost grows with the path: busybox tar
// creates every parent directory of every entry again (mkdir, then stat on EEXIST), some 30
// trapped calls per file, so a layer of 155,000 small files (node_modules) took minutes on a
// phone where the same tar takes seconds natively. Here the directories of the entry before
// stay open: an entry in the same directory, or one next to it, costs its own calls only, each
// a single name relative to an open directory, which the runtime passes to the kernel as it is.
//
// Paths never leave the root: `..` entries are refused, and a symlink met on the way (an
// earlier layer's /lib -> usr/lib) is followed inside the root, as Docker follows it.
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

// ------------------------------------------------------------------ reading the stream

struct in {
    int fd;
    unsigned char *buf;
    size_t len, pos;
    int eof;
};

// Exactly `n` bytes into `out` (NULL: skipped); -1 on a short stream.
static int in_read(struct in *s, void *out, size_t n) {
    unsigned char *o = out;
    while (n > 0) {
        if (s->pos == s->len) {
            if (s->eof) return -1;
            ssize_t r = read(s->fd, s->buf, 1 << 20);
            if (r < 0 && errno == EINTR) continue;
            if (r <= 0) {
                s->eof = 1;
                return -1;
            }
            s->len = (size_t)r;
            s->pos = 0;
        }
        size_t k = s->len - s->pos < n ? s->len - s->pos : n;
        if (o) {
            memcpy(o, s->buf + s->pos, k);
            o += k;
        }
        s->pos += k;
        n -= k;
    }
    return 0;
}

static int in_skip(struct in *s, unsigned long long n) {
    while (n > 0) {
        size_t k = n > (1u << 30) ? (1u << 30) : (size_t)n;
        if (in_read(s, NULL, k) != 0) return -1;
        n -= k;
    }
    return 0;
}

// A header number: octal, or base-256 when the high bit of the first byte is set.
static unsigned long long num(const unsigned char *p, size_t n) {
    unsigned long long v = 0;
    if (p[0] & 0x80) {
        v = p[0] & 0x7f;
        for (size_t i = 1; i < n; i++) v = v << 8 | p[i];
        return v;
    }
    size_t i = 0;
    while (i < n && (p[i] == ' ' || p[i] == 0)) i++;
    for (; i < n && p[i] >= '0' && p[i] <= '7'; i++) v = v * 8 + (unsigned)(p[i] - '0');
    return v;
}

static char *read_text(struct in *s, unsigned long long size) {
    if (size > (64u << 20)) return NULL;
    char *t = malloc((size_t)size + 1);
    if (!t) return NULL;
    if (in_read(s, t, (size_t)size) != 0 || in_skip(s, (512 - size % 512) % 512) != 0) {
        free(t);
        return NULL;
    }
    t[size] = 0;
    return t;
}

// ------------------------------------------------------------------ paths this layer wrote

// For opaque directories: what the layer itself put there stays, the layers below go.
struct set {
    char **slot;
    size_t cap, n;
};

static uint64_t hash(const char *s) {
    uint64_t h = 1469598103934665603ull;
    for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull;
    return h;
}

static int set_has(const struct set *t, const char *s) {
    if (!t->cap) return 0;
    for (size_t i = hash(s) & (t->cap - 1);; i = (i + 1) & (t->cap - 1)) {
        if (!t->slot[i]) return 0;
        if (!strcmp(t->slot[i], s)) return 1;
    }
}

static void set_put(struct set *t, const char *s) {
    if ((t->n + 1) * 2 > t->cap) {
        size_t cap = t->cap ? t->cap * 2 : 4096;
        char **slot = calloc(cap, sizeof *slot);
        if (!slot) return;
        for (size_t i = 0; i < t->cap; i++) {
            if (!t->slot[i]) continue;
            size_t j = hash(t->slot[i]) & (cap - 1);
            while (slot[j]) j = (j + 1) & (cap - 1);
            slot[j] = t->slot[i];
        }
        free(t->slot);
        t->slot = slot;
        t->cap = cap;
    }
    size_t i = hash(s) & (t->cap - 1);
    while (t->slot[i]) {
        if (!strcmp(t->slot[i], s)) return;
        i = (i + 1) & (t->cap - 1);
    }
    t->slot[i] = strdup(s);
    if (t->slot[i]) t->n++;
}

// The path and its parents (a parent already there has its own parents too).
static void set_put_path(struct set *t, const char *path) {
    char p[4096];
    snprintf(p, sizeof p, "%s", path);
    for (;;) {
        if (set_has(t, p)) return;
        set_put(t, p);
        char *sl = strrchr(p, '/');
        if (!sl) return;
        *sl = 0;
    }
}

static void set_free(struct set *t) {
    for (size_t i = 0; i < t->cap; i++) free(t->slot[i]);
    free(t->slot);
}

// ------------------------------------------------------------------ the root's directories

// `name` in `dir` and everything under it.
static void remove_at(int dir, const char *name) {
    if (unlinkat(dir, name, 0) == 0 || errno == ENOENT) return;
    // Its contents go too, which needs it open and writable (0555 in an image is common).
    fchmodat(dir, name, 0700, 0);
    int fd = openat(dir, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd >= 0) {
        DIR *d = fdopendir(fd);
        if (d) {
            struct dirent *e;
            while ((e = readdir(d))) {
                if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
                remove_at(dirfd(d), e->d_name);
            }
            closedir(d);
        } else {
            close(fd);
        }
    }
    unlinkat(dir, name, AT_REMOVEDIR);
}

// A directory of the root by its root-relative path, symlinks followed inside the root; made
// when missing (`make`). The slow way, for what the cached walk below cannot take.
static int open_dir_slow(int root, const char *path, int make) {
    char todo[8192], cur[4096] = "";
    snprintf(todo, sizeof todo, "%s", path);
    int links = 0;
    char *p = todo;
    for (;;) {
        while (*p == '/') p++;
        if (!*p) break;
        char *e = strchr(p, '/');
        size_t n = e ? (size_t)(e - p) : strlen(p);
        char comp[256];
        if (n >= sizeof comp) return -1;
        memcpy(comp, p, n);
        comp[n] = 0;
        p += n;
        if (!strcmp(comp, ".")) continue;
        if (!strcmp(comp, "..")) {
            char *sl = strrchr(cur, '/');
            if (sl) *sl = 0;
            else cur[0] = 0;
            continue;
        }
        char next[4096];
        if (snprintf(next, sizeof next, "%s%s%s", cur, cur[0] ? "/" : "", comp) >= (int)sizeof next) return -1;
        // `cur` holds directories only: the kernel walks it as we did.
        int fd = openat(root, next, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (fd >= 0) {
            close(fd);
            snprintf(cur, sizeof cur, "%s", next);
            continue;
        }
        char target[4096];
        ssize_t t = readlinkat(root, next, target, sizeof target - 1);
        if (t > 0) {
            if (++links > 40) return -1;
            target[t] = 0;
            // The link's target, then what was left: from the root (absolute) or from here.
            char rest[8192];
            snprintf(rest, sizeof rest, "%s/%s", target, p);
            if (target[0] != '/') snprintf(todo, sizeof todo, "%s/%s", cur, rest);
            else snprintf(todo, sizeof todo, "%s", rest);
            cur[0] = 0;
            p = todo;
            continue;
        }
        if (!make) return -1;
        struct stat st;
        if (fstatat(root, next, &st, AT_SYMLINK_NOFOLLOW) == 0) remove_at(root, next);  // a file where a directory goes
        if (mkdirat(root, next, 0755) != 0 && errno != EEXIST) return -1;
        snprintf(cur, sizeof cur, "%s", next);
    }
    return openat(root, cur[0] ? cur : ".", O_PATH | O_DIRECTORY | O_CLOEXEC);
}

#define MAX_LEVELS 256

// The open directories of the last entry's path: level i is components 0..i.
struct dirs {
    int root;
    int n;
    int fd[MAX_LEVELS];
    char *name[MAX_LEVELS];
};

static void dirs_cut(struct dirs *d, int keep) {
    while (d->n > keep) {
        d->n--;
        close(d->fd[d->n]);
        free(d->name[d->n]);
    }
}

// The directory holding `comps[0..n)`, made when missing; -1 on failure.
static int dirs_open(struct dirs *d, char **comps, int n) {
    if (n > MAX_LEVELS) return -1;
    int k = 0;
    while (k < d->n && k < n && !strcmp(d->name[k], comps[k])) k++;
    dirs_cut(d, k);
    for (int i = k; i < n; i++) {
        int parent = i ? d->fd[i - 1] : d->root;
        int fd = openat(parent, comps[i], O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0 && errno == ENOENT) {
            mkdirat(parent, comps[i], 0755);
            fd = openat(parent, comps[i], O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        }
        if (fd < 0) {
            // A symlink, or a file in the way: the slow walk from the root decides.
            char path[4096] = "";
            size_t len = 0;
            for (int j = 0; j <= i; j++) len += (size_t)snprintf(path + len, sizeof path - len, "%s%s", j ? "/" : "", comps[j]);
            if (len >= sizeof path) return -1;
            fd = open_dir_slow(d->root, path, 1);
            if (fd < 0) return -1;
        }
        d->fd[i] = fd;
        d->name[i] = strdup(comps[i]);
        d->n = i + 1;
    }
    return n ? d->fd[n - 1] : d->root;
}

// ------------------------------------------------------------------ one entry

struct entry {
    char type;
    char *path, *link;  // root-relative, cleaned
    unsigned long long size;
    unsigned mode;
    unsigned long long uid, gid;
    long long mtime;
};

// Splits a path into components, `.` and empty ones dropped; -1 for `..` (never extracted).
static int split(char *path, char **comps, int max) {
    int n = 0;
    char *save = NULL;
    for (char *p = strtok_r(path, "/", &save); p; p = strtok_r(NULL, "/", &save)) {
        if (!strcmp(p, ".")) continue;
        if (!strcmp(p, "..") || n == max) return -1;
        comps[n++] = p;
    }
    return n;
}

static void set_times(int dir, const char *name, int fd, long long mtime) {
    struct timespec ts[2] = {{mtime, 0}, {mtime, 0}};
    if (fd >= 0) futimens(fd, ts);
    else utimensat(dir, name, ts, AT_SYMLINK_NOFOLLOW);
}

// Copies the stream's file data to `fd` (or drops it when fd < 0).
static int copy_data(struct in *s, int fd, unsigned long long size) {
    int ok = 1;
    while (size > 0) {
        if (s->pos == s->len) {
            ssize_t r = read(s->fd, s->buf, 1 << 20);
            if (r < 0 && errno == EINTR) continue;
            if (r <= 0) return -1;
            s->len = (size_t)r;
            s->pos = 0;
        }
        size_t k = s->len - s->pos < size ? s->len - s->pos : (size_t)size;
        if (fd >= 0 && ok) {
            const unsigned char *b = s->buf + s->pos;
            size_t left = k;
            while (left > 0) {
                ssize_t w = write(fd, b, left);
                if (w < 0 && errno == EINTR) continue;
                if (w <= 0) {
                    ok = 0;
                    break;
                }
                b += w;
                left -= (size_t)w;
            }
        }
        s->pos += k;
        size -= k;
    }
    return ok ? 0 : 1;
}

static int regular(char type) {
    return type == '0' || type == '7' || type == 0;
}

// A directory's mode and time, set when the layer is done (as GNU tar does): the runtime's root
// is the app, which permission bits bind, so a 0555 directory set at once would refuse its own
// files, and each file made in a directory would change its time again.
struct later {
    char *path;
    unsigned mode;
    long long mtime;
};

struct untar {
    struct in in;
    struct dirs dirs;
    struct set mine;
    struct later *later;
    size_t nlater, caplater;
    int failed;
    char first_err[300];
};

static void defer(struct untar *u, const char *path, unsigned mode, long long mtime) {
    if (u->nlater == u->caplater) {
        size_t cap = u->caplater ? u->caplater * 2 : 1024;
        struct later *l = realloc(u->later, cap * sizeof *l);
        if (!l) return;
        u->later = l;
        u->caplater = cap;
    }
    u->later[u->nlater++] = (struct later){strdup(path), mode, mtime};
}

// The entry's directory (components 0..n-1 of `comps`), from an earlier layer, made writable
// for now when it is not: its own mode and time come back at the end. 1 when changed.
static int unlock(struct untar *u, char **comps, int n, const char *full) {
    if (n < 2 || errno != EACCES) return 0;
    int parent = n > 2 ? u->dirs.fd[n - 3] : u->dirs.root;
    const char *name = comps[n - 2];
    struct stat st;
    if (fstatat(parent, name, &st, AT_SYMLINK_NOFOLLOW) != 0 || (st.st_mode & 0700) == 0700) return 0;
    if (fchmodat(parent, name, (st.st_mode & 07777) | 0700, 0) != 0) return 0;
    char dir[4096];
    const char *sl = strrchr(full, '/');
    snprintf(dir, sizeof dir, "%.*s", sl ? (int)(sl - full) : 0, full);
    defer(u, dir, st.st_mode & 07777, (long long)st.st_mtim.tv_sec);
    return 1;
}

// Applies the deferred modes and times, deepest first.
static void finish_dirs(struct untar *u) {
    for (size_t i = u->nlater; i-- > 0;) {
        struct later *l = &u->later[i];
        if (!l->path) continue;
        char parent[4096];
        const char *sl = strrchr(l->path, '/');
        snprintf(parent, sizeof parent, "%.*s", sl ? (int)(sl - l->path) : 0, l->path);
        const char *base = sl ? sl + 1 : l->path;
        int fd = open_dir_slow(u->dirs.root, parent, 0);
        if (fd >= 0) {
            fchmodat(fd, base, l->mode, 0);
            struct timespec ts[2] = {{l->mtime, 0}, {l->mtime, 0}};
            utimensat(fd, base, ts, AT_SYMLINK_NOFOLLOW);
            close(fd);
        }
        free(l->path);
    }
    free(u->later);
}

static void fail(struct untar *u, const char *path, const char *what) {
    if (!u->failed++) snprintf(u->first_err, sizeof u->first_err, "%s: %s: %s", path, what, strerror(errno));
}

static int extract(struct untar *u, struct entry *e) {
    char full[4096];
    snprintf(full, sizeof full, "%s", e->path);
    char *comps[MAX_LEVELS];
    int n = split(e->path, comps, MAX_LEVELS);
    unsigned long long data = regular(e->type) ? e->size : 0;
    if (n <= 0) return copy_data(&u->in, -1, data) < 0 ? -1 : 0;  // the root itself, or `..`
    // The path as cleaned, for the opaque bookkeeping.
    size_t len = 0;
    for (int i = 0; i < n; i++) len += (size_t)snprintf(full + len, sizeof full - len, "%s%s", i ? "/" : "", comps[i]);
    const char *base = comps[n - 1];
    int dir = dirs_open(&u->dirs, comps, n - 1);
    if (dir < 0) {
        fail(u, full, "cannot make its directory");
        return copy_data(&u->in, -1, data) < 0 ? -1 : 0;
    }

    // Whiteouts: `.wh..wh..opq` empties its directory of the layers below; `.wh.NAME` deletes NAME.
    if (!strncmp(base, ".wh.", 4)) {
        if (!strcmp(base, ".wh..wh..opq")) {
            errno = EACCES;
            unlock(u, comps, n, full);  // its entries are removed from it
            int rd = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
            DIR *d = rd >= 0 ? fdopendir(rd) : NULL;
            if (d) {
                char *slash = strrchr(full, '/');
                size_t plen = slash ? (size_t)(slash - full) : 0;
                struct dirent *de;
                char **gone = NULL;
                size_t ng = 0;
                while ((de = readdir(d))) {
                    if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
                    char child[4096];
                    snprintf(child, sizeof child, "%.*s%s%s", (int)plen, full, plen ? "/" : "", de->d_name);
                    if (set_has(&u->mine, child)) continue;
                    char **g = realloc(gone, (ng + 1) * sizeof *g);
                    if (!g) break;
                    gone = g;
                    gone[ng++] = strdup(de->d_name);
                }
                for (size_t i = 0; i < ng; i++) {
                    if (gone[i]) remove_at(dirfd(d), gone[i]);
                    free(gone[i]);
                }
                free(gone);
                closedir(d);
            } else if (rd >= 0) {
                close(rd);
            }
        } else {
            if (unlinkat(dir, base + 4, 0) != 0 && unlock(u, comps, n, full)) unlinkat(dir, base + 4, 0);
            struct stat ws;
            if (fstatat(dir, base + 4, &ws, AT_SYMLINK_NOFOLLOW) == 0) remove_at(dir, base + 4);  // a directory
        }
        dirs_cut(&u->dirs, n - 1);  // a directory kept open may be gone
        return copy_data(&u->in, -1, data) < 0 ? -1 : 0;
    }
    set_put_path(&u->mine, full);

    struct stat st;
    int exists = fstatat(dir, base, &st, AT_SYMLINK_NOFOLLOW) == 0;
    if (e->type == '5') {
        if (exists && !S_ISDIR(st.st_mode)) {
            unlinkat(dir, base, 0);
            exists = 0;
        }
        if (!exists && mkdirat(dir, base, 0700) != 0 && errno != EEXIST) {
            if (!unlock(u, comps, n, full) || (mkdirat(dir, base, 0700) != 0 && errno != EEXIST)) fail(u, full, "mkdir");
        }
        if (fchownat(dir, base, (uid_t)e->uid, (gid_t)e->gid, AT_SYMLINK_NOFOLLOW) != 0) fail(u, full, "chown");
        // Writable by its owner until the end, then its own mode (and time).
        fchmodat(dir, base, 0700, 0);
        defer(u, full, e->mode & 07777, e->mtime);
        return 0;
    }
    if (exists) {
        if (S_ISDIR(st.st_mode)) {
            remove_at(dir, base);
            dirs_cut(&u->dirs, n - 1);
        } else if (unlinkat(dir, base, 0) != 0 && unlock(u, comps, n, full)) {
            unlinkat(dir, base, 0);
        }
    }
    switch (e->type) {
    case '2':
        if (symlinkat(e->link ? e->link : "", dir, base) != 0 &&
            (!unlock(u, comps, n, full) || symlinkat(e->link ? e->link : "", dir, base) != 0))
            fail(u, full, "symlink");
        else {
            if (fchownat(dir, base, (uid_t)e->uid, (gid_t)e->gid, AT_SYMLINK_NOFOLLOW) != 0) fail(u, full, "chown");
            set_times(dir, base, -1, e->mtime);
        }
        return 0;
    case '1': {
        // A hard link: to an entry of this archive, root-relative.
        char *lc[MAX_LEVELS];
        char lp[4096];
        snprintf(lp, sizeof lp, "%s", e->link ? e->link : "");
        int ln = split(lp, lc, MAX_LEVELS);
        if (ln <= 0) {
            errno = EINVAL;
            fail(u, full, "hard link");
            return 0;
        }
        char ldir[4096] = "";
        size_t l = 0;
        for (int i = 0; i < ln - 1; i++) l += (size_t)snprintf(ldir + l, sizeof ldir - l, "%s%s", i ? "/" : "", lc[i]);
        int td = open_dir_slow(u->dirs.root, ldir, 0);
        if (td < 0 || linkat(td, lc[ln - 1], dir, base, 0) != 0) {
            // No hard links here: a copy, as the same content.
            int src = td >= 0 ? openat(td, lc[ln - 1], O_RDONLY | O_NOFOLLOW | O_CLOEXEC) : -1;
            int dst = src >= 0 ? openat(dir, base, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600) : -1;
            if (dst < 0) fail(u, full, "hard link");
            else {
                char b[65536];
                ssize_t r;
                while ((r = read(src, b, sizeof b)) > 0)
                    if (write(dst, b, (size_t)r) != r) break;
                struct stat ss;
                if (fstat(src, &ss) == 0) {
                    if (fchown(dst, ss.st_uid, ss.st_gid) != 0) fail(u, full, "chown");
                    fchmod(dst, ss.st_mode & 07777);
                    struct timespec ts[2] = {ss.st_atim, ss.st_mtim};
                    futimens(dst, ts);
                }
                close(dst);
            }
            if (src >= 0) close(src);
        }
        if (td >= 0) close(td);
        return 0;
    }
    case '3':
    case '4':
        return 0;  // device nodes: an app cannot make them (/dev is the host's)
    case '6':
        mkfifoat(dir, base, e->mode & 07777);
        return 0;
    default: {
        int fd = openat(dir, base, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
        if (fd < 0 && unlock(u, comps, n, full)) fd = openat(dir, base, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
        if (fd < 0) fail(u, full, "create");
        int rc = copy_data(&u->in, fd, data);
        if (rc < 0) {
            if (fd >= 0) close(fd);
            return -1;
        }
        if (fd >= 0) {
            if (rc) fail(u, full, "write");
            // Owner first: a chown clears set-id bits, which the mode then sets.
            if (fchown(fd, (uid_t)e->uid, (gid_t)e->gid) != 0) fail(u, full, "chown");
            if (fchmod(fd, e->mode & 07777) != 0) fail(u, full, "chmod");
            set_times(dir, base, fd, e->mtime);
            close(fd);
        }
        return 0;
    }
    }
}

// PAX records ("LEN key=value\n") over the next entry's fields.
static void pax(char *t, char **path, char **link, unsigned long long *size, unsigned long long *uid,
                unsigned long long *gid, long long *mtime, int *has_size, int *has_uid, int *has_gid, int *has_mtime) {
    char *p = t;
    while (*p) {
        char *sp = strchr(p, ' ');
        if (!sp) return;
        long len = strtol(p, NULL, 10);
        if (len <= 0) return;
        char *rec_end = p + len;
        char *kv = sp + 1, *eq = strchr(kv, '=');
        if (!eq || eq > rec_end) return;
        *eq = 0;
        char *v = eq + 1;
        size_t vlen = (size_t)(rec_end - v);
        if (vlen && v[vlen - 1] == '\n') vlen--;
        char *val = strndup(v, vlen);
        if (!strcmp(kv, "path")) {
            free(*path);
            *path = val;
            val = NULL;
        } else if (!strcmp(kv, "linkpath")) {
            free(*link);
            *link = val;
            val = NULL;
        } else if (!strcmp(kv, "size")) {
            *size = strtoull(val, NULL, 10);
            *has_size = 1;
        } else if (!strcmp(kv, "uid")) {
            *uid = strtoull(val, NULL, 10);
            *has_uid = 1;
        } else if (!strcmp(kv, "gid")) {
            *gid = strtoull(val, NULL, 10);
            *has_gid = 1;
        } else if (!strcmp(kv, "mtime")) {
            *mtime = strtoll(val, NULL, 10);
            *has_mtime = 1;
        }
        free(val);
        p = rec_end;
    }
}

// Unpacks the tar stream on `fd` into `root`. 0 when the archive was read to its end (entries
// that could not be made are logged), -1 when it is not a valid archive.
int untar_fd(int fd, const char *root, char *err, size_t errn) {
    struct untar u = {0};
    u.in.fd = fd;
    u.in.buf = malloc(1 << 20);
    u.dirs.root = open(root, O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (!u.in.buf || u.dirs.root < 0) {
        free(u.in.buf);
        if (u.dirs.root >= 0) close(u.dirs.root);
        snprintf(err, errn, "cannot open %s", root);
        return -1;
    }
    char *path = NULL, *link = NULL;  // from PAX or GNU long-name entries, for the next entry
    unsigned long long psize = 0, puid = 0, pgid = 0;
    long long pmtime = 0;
    int has_size = 0, has_uid = 0, has_gid = 0, has_mtime = 0, rc = -1, entries = 0;
    unsigned char h[512];
    for (;;) {
        if (in_read(&u.in, h, 512) != 0) {
            rc = entries ? 0 : -1;  // ended without its zero blocks: what was there is kept
            break;
        }
        int zero = 1;
        for (int i = 0; i < 512 && zero; i++) zero = h[i] == 0;
        if (zero) {
            rc = 0;
            break;
        }
        unsigned sum = 0;
        for (int i = 0; i < 512; i++) sum += (i >= 148 && i < 156) ? ' ' : h[i];
        if (sum != num(h + 148, 8)) break;  // not a tar header
        entries++;
        char type = (char)h[156];
        unsigned long long size = num(h + 124, 12);
        if (type == 'x' || type == 'g' || type == 'L' || type == 'K') {
            char *t = read_text(&u.in, size);
            if (!t) break;
            if (type == 'x') pax(t, &path, &link, &psize, &puid, &pgid, &pmtime, &has_size, &has_uid, &has_gid, &has_mtime);
            if (type == 'L') {
                free(path);
                path = t;
                t = NULL;
            }
            if (type == 'K') {
                free(link);
                link = t;
                t = NULL;
            }
            free(t);
            continue;
        }
        struct entry e = {0};
        e.type = type;
        e.size = has_size ? psize : size;
        e.mode = (unsigned)num(h + 100, 8);
        e.uid = has_uid ? puid : num(h + 108, 8);
        e.gid = has_gid ? pgid : num(h + 116, 8);
        e.mtime = has_mtime ? pmtime : (long long)num(h + 136, 12);
        char name[512];
        if (path) {
            e.path = path;
        } else {
            // ustar: prefix "/" name.
            if (!memcmp(h + 257, "ustar", 5) && h[345]) snprintf(name, sizeof name, "%.155s/%.100s", (char *)h + 345, (char *)h);
            else snprintf(name, sizeof name, "%.100s", (char *)h);
            e.path = strdup(name);
        }
        if (link) e.link = link;
        else e.link = strndup((char *)h + 157, 100);
        path = link = NULL;
        has_size = has_uid = has_gid = has_mtime = 0;
        // Old archives mark a directory by its name's final `/` only.
        if (regular(type) && e.path && *e.path && e.path[strlen(e.path) - 1] == '/') e.type = type = '5';
        // The entry's data: links and directories have none, whatever their size field says.
        unsigned long long body = (type == '1' || type == '2' || type == '5') ? 0 : e.size;
        int r = e.path ? extract(&u, &e) : -1;
        // extract() reads a regular file's data; the rest (devices, FIFOs, unknown) is skipped.
        if (r == 0 && !regular(type)) r = in_skip(&u.in, body);
        if (r == 0) r = in_skip(&u.in, (512 - body % 512) % 512);
        free(e.path);
        free(e.link);
        if (r != 0) break;
    }
    free(path);
    free(link);
    dirs_cut(&u.dirs, 0);
    finish_dirs(&u);
    close(u.dirs.root);
    set_free(&u.mine);
    free(u.in.buf);
    if (u.failed) log_engine("unpack: %d entries could not be made; first: %s", u.failed, u.first_err);
    if (rc != 0) snprintf(err, errn, "a layer is not a valid archive");
    return rc;
}
