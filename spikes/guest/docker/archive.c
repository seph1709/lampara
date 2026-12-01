// Files in and out of containers (`docker cp`: the archive endpoints), `export`, `commit`, and
// storing an image made here (commit, build).
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static const char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static void base64(const char *in, size_t n, struct buf *out) {
    for (size_t i = 0; i < n; i += 3) {
        unsigned v = (unsigned char)in[i] << 16 | (i + 1 < n ? (unsigned char)in[i + 1] << 8 : 0) | (i + 2 < n ? (unsigned char)in[i + 2] : 0);
        char q[5] = {B64[v >> 18 & 63], B64[v >> 12 & 63], i + 1 < n ? B64[v >> 6 & 63] : '=', i + 2 < n ? B64[v & 63] : '=', 0};
        buf_puts(out, q);
    }
}

// Runs argv and sends its output as a chunked response (with extra header lines).
// The command's exit status.
int stream_command(int fd, const char *const argv[], const char *extra) {
    int p[2];
    if (pipe2(p, O_CLOEXEC) != 0) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        dup2(p[1], 1);
        int null = open("/dev/null", O_WRONLY);
        if (null >= 0) dup2(null, 2);
        signal(SIGPIPE, SIG_DFL);
        execv(argv[0], (char *const *)argv);
        _exit(127);
    }
    close(p[1]);
    http_stream_begin_with(fd, "application/x-tar", extra);
    char chunk[1 << 16];
    ssize_t n;
    while ((n = read(p[0], chunk, sizeof chunk)) > 0) http_chunk(fd, chunk, (size_t)n);
    close(p[0]);
    http_stream_end(fd);
    int st = 0;
    while (pid > 0 && waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

// X-Docker-Container-Path-Stat: base64 of {name, size, mode (Go's FileMode), mtime, linkTarget}.
static int path_stat(const char *host, const char *guest, struct buf *header) {
    struct stat st;
    if (lstat(host, &st) != 0) return -1;
    unsigned long long mode = st.st_mode & 07777;
    if (S_ISDIR(st.st_mode)) mode |= 1ULL << 31;
    if (S_ISLNK(st.st_mode)) mode |= 1ULL << 27;
    if (st.st_mode & S_ISUID) mode |= 1ULL << 23;
    if (st.st_mode & S_ISGID) mode |= 1ULL << 22;
    char link[1024] = "";
    if (S_ISLNK(st.st_mode)) {
        ssize_t l = readlink(host, link, sizeof link - 1);
        if (l > 0) link[l] = 0;
    }
    const char *base = strrchr(guest, '/');
    base = base && base[1] ? base + 1 : guest;
    char mtime[64];
    iso_time(st.st_mtime, mtime, sizeof mtime);
    struct buf j = {0};
    buf_puts(&j, "{\"name\":");
    json_quote(&j, base);
    buf_printf(&j, ",\"size\":%lld,\"mode\":%llu,\"mtime\":\"%s\",\"linkTarget\":", (long long)st.st_size, mode, mtime);
    json_quote(&j, link);
    buf_puts(&j, "}");
    buf_puts(header, "X-Docker-Container-Path-Stat: ");
    base64(j.p, j.len, header);
    buf_puts(header, "\r\n");
    buf_free(&j);
    return 0;
}

// HEAD (stat) or GET (a tar of the path, named by its last component) /containers/x/archive.
void archive_head(struct container *c, const char *path, int fd, int head_only) {
    char host[4300];
    pthread_mutex_lock(&big_lock);
    int ok = path[0] == '/' && container_host_path(c, path, host, sizeof host) == 0;
    pthread_mutex_unlock(&big_lock);
    struct buf header = {0};
    if (!ok || path_stat(host, path, &header) != 0) {
        http_error(fd, 404, "Could not find the file %s in container %s", path, c->name);
        buf_free(&header);
        return;
    }
    if (head_only) {
        http_reply_with(fd, 200, "application/json", header.p, "", 0);
        buf_free(&header);
        return;
    }
    // "dir/." sends the directory's contents; else the path itself.
    size_t l = strlen(path);
    int contents = l >= 2 && !strcmp(path + l - 2, "/.");
    char parent[4300], base[1024];
    if (contents) {
        snprintf(parent, sizeof parent, "%s", host);
        snprintf(base, sizeof base, ".");
    } else {
        snprintf(parent, sizeof parent, "%s", host);
        char *slash = strrchr(parent, '/');
        snprintf(base, sizeof base, "%s", slash ? slash + 1 : parent);
        if (slash == parent) parent[1] = 0;
        else if (slash) *slash = 0;
    }
    const char *argv[] = {BUSYBOX, "tar", "-c", "-C", parent, "-f", "-", base, NULL};
    stream_command(fd, argv, header.p);
    buf_free(&header);
}

// PUT /containers/x/archive?path=dir: the body (a tar) unpacked into dir.
void archive_put(struct container *c, const char *path, const char *body, size_t len, int fd) {
    char host[4300];
    pthread_mutex_lock(&big_lock);
    int ok = path[0] == '/' && container_host_path(c, path, host, sizeof host) == 0;
    pthread_mutex_unlock(&big_lock);
    struct stat st;
    if (!ok || stat(host, &st) != 0) {
        http_error(fd, 404, "Could not find the file %s in container %s", path, c->name);
        return;
    }
    if (!S_ISDIR(st.st_mode)) {
        http_error(fd, 400, "extraction point is not a directory");
        return;
    }
    char tmp[300], rnd[17];
    random_hex(rnd, 16);
    mkdirs(DATA "/tmp");
    snprintf(tmp, sizeof tmp, DATA "/tmp/put-%s.tar", rnd);
    if (write_all_file(tmp, body ? body : "", len) != 0) {
        http_error(fd, 500, "cannot store the archive");
        return;
    }
    const char *argv[] = {BUSYBOX, "tar", "-x", "-C", host, "-f", tmp, NULL};
    int rc = run(argv, NULL);
    unlink(tmp);
    if (rc != 0) http_error(fd, 500, "cannot unpack the archive into %s", path);
    else http_reply(fd, 200, "text/plain", "", 0);
}

void container_export(struct container *c, int fd) {
    char root[400];
    container_rootfs(c, root, sizeof root);
    const char *argv[] = {BUSYBOX, "tar", "-c", "-C", root, "-f", "-", ".", NULL};
    stream_command(fd, argv, NULL);
}

// Stores an image: `rootfs_dir` is moved into the store with `config` (an image config, the
// id being its SHA-256, as Docker's).
int image_store(const char *rootfs_dir, struct json *config, char id[65]) {
    struct buf cfg = {0};
    json_write(&cfg, config);
    sha256_text(cfg.p, cfg.len, id);
    char dir[300], p[400];
    snprintf(dir, sizeof dir, DATA "/images/%s", id);
    snprintf(p, sizeof p, "%s/config.json", dir);
    if (file_exists(p)) {  // the same image exists: this copy is not needed
        remove_tree(rootfs_dir);
        buf_free(&cfg);
        return 0;
    }
    mkdirs(dir);
    snprintf(p, sizeof p, "%s/rootfs", dir);
    remove_tree(p);
    if (rename(rootfs_dir, p) != 0) {
        const char *cp[] = {BUSYBOX, "cp", "-a", rootfs_dir, p, NULL};
        if (run(cp, NULL) != 0) {
            buf_free(&cfg);
            return -1;
        }
        remove_tree(rootfs_dir);
    }
    // Its size: the files' (du).
    const char *du[] = {BUSYBOX, "du", "-sk", p, NULL};
    struct buf o = {0};
    double size = run_capture(du, &o) == 0 && o.p ? atof(o.p) * 1024 : 0;
    buf_free(&o);
    char info[128];
    int n = snprintf(info, sizeof info, "{\"Size\":%.0f,\"Pulled\":%ld}\n", size, (long)time(NULL));
    snprintf(p, sizeof p, "%s/info.json", dir);
    write_all_file(p, info, (size_t)n);
    snprintf(p, sizeof p, "%s/config.json", dir);
    int rc = write_all_file(p, cfg.p, cfg.len);
    buf_free(&cfg);
    return rc;
}

// A JSON object with `over`'s members replacing `base`'s (a new tree).
static struct json *merged(const struct json *base, const struct json *over) {
    struct buf b = {0};
    buf_puts(&b, "{");
    int k = 0;
    for (const struct json *e = base ? base->child : NULL; e; e = e->next) {
        const struct json *o = json_get(over, e->key);
        if (o && o->type != J_NULL) continue;
        if (k++) buf_puts(&b, ",");
        json_quote(&b, e->key);
        buf_puts(&b, ":");
        json_write(&b, e);
    }
    for (const struct json *e = over ? over->child : NULL; e; e = e->next) {
        if (e->type == J_NULL) continue;
        if (k++) buf_puts(&b, ",");
        json_quote(&b, e->key);
        buf_puts(&b, ":");
        json_write(&b, e);
    }
    buf_puts(&b, "}");
    struct json *j = json_parse(b.p);
    buf_free(&b);
    return j;
}

int container_commit(struct container *c, struct json *config, const char *repo, const char *tag, const char *comment,
                     const char *author, char **changes, int nchanges, struct buf *out, char *err, size_t errn) {
    char root[400], copy[400], rnd[17];
    container_rootfs(c, root, sizeof root);
    random_hex(rnd, 16);
    snprintf(copy, sizeof copy, DATA "/tmp/commit-%s", rnd);
    mkdirs(DATA "/tmp");
    const char *cp[] = {BUSYBOX, "cp", "-a", root, copy, NULL};
    if (run(cp, NULL) != 0) {
        remove_tree(copy);
        snprintf(err, errn, "cannot copy the container's files");
        return 500;
    }
    // The container's settings (its create request over its image's), then the request's.
    struct json *icfg_all = image_config(c->image_id);
    struct buf b = {0};
    buf_puts(&b, "{\"Env\":");
    buf_puts(&b, "[");
    for (int i = 0; c->env && c->env[i]; i++) {
        if (i) buf_puts(&b, ",");
        json_quote(&b, c->env[i]);
    }
    buf_puts(&b, "],\"WorkingDir\":");
    json_quote(&b, c->workdir);
    buf_puts(&b, ",\"User\":");
    json_quote(&b, c->user);
    const char *keys[] = {"Cmd", "Entrypoint", "ExposedPorts", "Volumes", "Labels", "Healthcheck", "StopSignal"};
    for (int i = 0; i < 7; i++) {
        struct json *v = json_get(c->config, keys[i]);
        if (v && v->type != J_NULL) {
            buf_printf(&b, ",\"%s\":", keys[i]);
            json_write(&b, v);
        }
    }
    buf_puts(&b, "}");
    struct json *from_container = json_parse(b.p);
    buf_free(&b);
    struct json *step = merged(json_get(icfg_all, "config"), from_container);
    struct json *final = merged(step, config);
    if (nchanges) {
        struct buf w = {0};
        buf_puts(&w, "{\"config\":");
        json_write(&w, final);
        buf_puts(&w, "}");
        struct json *wrapped = json_parse(w.p);
        buf_free(&w);
        struct json *changed = apply_changes(wrapped, changes, nchanges, err, errn);
        json_free(wrapped);
        if (!changed) {
            json_free(final);
            json_free(step);
            json_free(from_container);
            json_free(icfg_all);
            remove_tree(copy);
            return 400;
        }
        json_free(final);
        final = changed;
    }
    char now[64];
    iso_time(time(NULL), now, sizeof now);
    struct buf ic = {0};
    buf_printf(&ic, "{\"architecture\":\"%s\",\"os\":\"linux\",\"created\":\"%s\",", platform_arch(), now);
    if (author && *author) {
        buf_puts(&ic, "\"author\":");
        json_quote(&ic, author);
        buf_puts(&ic, ",");
    }
    buf_puts(&ic, "\"config\":");
    json_write(&ic, final);
    buf_puts(&ic, ",\"container\":");
    json_quote(&ic, c->id);
    buf_puts(&ic, ",\"history\":[");
    struct json *hist = json_get(icfg_all, "history");
    for (int i = 0; i < json_len(hist); i++) {
        json_write(&ic, json_at(hist, i));
        buf_puts(&ic, ",");
    }
    buf_printf(&ic, "{\"created\":\"%s\",\"comment\":", now);
    json_quote(&ic, comment && *comment ? comment : "");
    buf_puts(&ic, "}],\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[");
    struct json *diffs = json_get(json_get(icfg_all, "rootfs"), "diff_ids");
    for (int i = 0; i < json_len(diffs); i++) {
        json_write(&ic, json_at(diffs, i));
        buf_puts(&ic, ",");
    }
    char layer[65];
    sha256_text(rnd, strlen(rnd), layer);
    buf_printf(&ic, "\"sha256:%s\"]}}", layer);
    struct json *imgcfg = json_parse(ic.p);
    buf_free(&ic);
    char id[65];
    int rc = image_store(copy, imgcfg, id);
    json_free(imgcfg);
    json_free(final);
    json_free(step);
    json_free(from_container);
    json_free(icfg_all);
    if (rc != 0) {
        remove_tree(copy);
        snprintf(err, errn, "cannot store the image");
        return 500;
    }
    if (repo && *repo) {
        char name[1000];
        struct image_ref ref;
        if (tag && *tag) snprintf(name, sizeof name, "%s:%s", repo, tag);
        else snprintf(name, sizeof name, "%s", repo);
        if (parse_ref(name, &ref) == 0) image_tag(ref.display, id);
    }
    buf_printf(out, "{\"Id\":\"sha256:%s\"}", id);
    log_engine("committed %s as %.12s", c->name, id);
    return 201;
}

// GET /containers/x/changes: the container's files against its image's (Kind 0 changed,
// 1 added, 2 deleted), by type, size, mode and modification time (copies keep them).
static int skip_change(const char *rel) {
    return !strcmp(rel, "/etc/hosts") || !strcmp(rel, "/etc/hostname") || !strcmp(rel, "/etc/resolv.conf") || !strcmp(rel, "/.dockerenv");
}

static void walk_changes(const char *a_root, const char *b_root, const char *rel, int kind_missing, int compare, struct buf *out, int *n) {
    char path[4400];
    snprintf(path, sizeof path, "%s%s", a_root, rel);
    DIR *d = opendir(path);
    if (!d) return;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        char sub[4400], pa[8800], pb[8800];
        snprintf(sub, sizeof sub, "%s/%s", rel, e->d_name);
        if (skip_change(sub)) continue;
        snprintf(pa, sizeof pa, "%s%s", a_root, sub);
        snprintf(pb, sizeof pb, "%s%s", b_root, sub);
        struct stat sa, sb;
        if (lstat(pa, &sa) != 0) continue;
        int kind = -1;
        if (lstat(pb, &sb) != 0) kind = kind_missing;
        else if (compare && ((sa.st_mode & S_IFMT) != (sb.st_mode & S_IFMT) || sa.st_mode != sb.st_mode ||
                             (!S_ISDIR(sa.st_mode) && sa.st_size != sb.st_size) || sa.st_mtime != sb.st_mtime))
            kind = 0;
        if (kind >= 0 && *n < 10000) {
            if ((*n)++) buf_puts(out, ",");
            buf_puts(out, "{\"Path\":");
            json_quote(out, sub);
            buf_printf(out, ",\"Kind\":%d}", kind);
        }
        // Into directories both have (an added or deleted one is listed alone, as Docker's).
        if (S_ISDIR(sa.st_mode) && !S_ISLNK(sa.st_mode) && kind != kind_missing) walk_changes(a_root, b_root, sub, kind_missing, compare, out, n);
    }
    closedir(d);
}

void container_changes(struct container *c, struct buf *out) {
    char root[400], image[300];
    container_rootfs(c, root, sizeof root);
    snprintf(image, sizeof image, DATA "/images/%s/rootfs", c->image_id);
    int n = 0;
    buf_puts(out, "[");
    walk_changes(root, image, "", 1, 1, out, &n);
    walk_changes(image, root, "", 2, 0, out, &n);
    buf_puts(out, "]");
}
