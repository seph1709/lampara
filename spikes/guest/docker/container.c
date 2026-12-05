// Containers: DATA/containers/<id>/{meta.json, log, rootfs/}. A container's root is a copy of its
// image's; its programs run in it through the runtime's chroot (ADR-0023), with the image's
// and the request's command, environment, directory and user, and published ports rewritten
// by the runtime (LAMPARA_PORTS). One thread per running container carries its output to its
// log (Docker's frames: stream, 0, 0, 0, length) and to attached clients, and records its exit.
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <regex.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

pthread_mutex_t big_lock = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static struct container *all;
static pthread_mutex_t create_lock = PTHREAD_MUTEX_INITIALIZER;

struct attach {
    int fd, out, err, mux;
    struct attach *next;
};

static void cdir(const struct container *c, const char *what, char *out, size_t n) {
    snprintf(out, n, DATA "/containers/%s%s%s", c->id, what ? "/" : "", what ? what : "");
}

// ------------------------------------------------------------------ records

static void strv_free(char **v) {
    if (!v) return;
    for (char **p = v; *p; p++) free(*p);
    free(v);
}

static char **strv_from_json(const struct json *arr) {
    int n = json_len(arr);
    char **v = calloc((size_t)n + 1, sizeof *v);
    int k = 0;
    for (int i = 0; i < n; i++) {
        struct json *e = json_at(arr, i);
        if (e && e->type == J_STR) v[k++] = strdup(e->str);
    }
    return v;
}

static void strv_json(struct buf *b, char **v) {
    buf_puts(b, "[");
    for (int i = 0; v && v[i]; i++) {
        if (i) buf_puts(b, ",");
        json_quote(b, v[i]);
    }
    buf_puts(b, "]");
}

static void save(struct container *c) {
    struct buf b = {0};
    buf_puts(&b, "{\"Id\":");
    json_quote(&b, c->id);
    buf_puts(&b, ",\"Name\":");
    json_quote(&b, c->name);
    buf_puts(&b, ",\"Image\":");
    json_quote(&b, c->image);
    buf_puts(&b, ",\"ImageID\":");
    json_quote(&b, c->image_id);
    buf_puts(&b, ",\"Argv\":");
    strv_json(&b, c->argv);
    buf_puts(&b, ",\"Env\":");
    strv_json(&b, c->env);
    buf_puts(&b, ",\"WorkingDir\":");
    json_quote(&b, c->workdir);
    buf_puts(&b, ",\"User\":");
    json_quote(&b, c->user);
    buf_puts(&b, ",\"Ports\":");
    json_quote(&b, c->ports);
    buf_puts(&b, ",\"PortsJSON\":");
    json_quote(&b, c->ports_json);
    buf_puts(&b, ",\"Binds\":");
    json_quote(&b, c->binds);
    buf_puts(&b, ",\"ROPaths\":");
    json_quote(&b, c->ro_paths ? c->ro_paths : "");
    buf_printf(&b, ",\"ReadOnly\":%d,\"OOMKilled\":%d,\"OOMKills\":%d", c->read_only, c->oom_killed, c->oom_kills);
    buf_puts(&b, ",\"MountsJSON\":");
    json_quote(&b, c->mounts_json);
    buf_puts(&b, ",\"Volumes\":");
    json_quote(&b, c->volumes);
    buf_puts(&b, ",\"IP\":");
    json_quote(&b, c->ip);
    buf_puts(&b, ",\"Hostname\":");
    json_quote(&b, c->hostname);
    buf_puts(&b, ",\"NetworkMode\":");
    json_quote(&b, c->netmode);
    buf_puts(&b, ",\"Nets\":");
    json_quote(&b, c->nets ? c->nets : "{}");
    buf_puts(&b, ",\"HealthcheckJSON\":");
    json_quote(&b, c->healthcheck ? c->healthcheck : "");
    buf_printf(&b, ",\"Pid\":%d", c->running ? c->pid : 0);
    buf_puts(&b, ",\"StopSignal\":");
    json_quote(&b, c->stopsignal);
    buf_puts(&b, ",\"Restart\":");
    json_quote(&b, c->restart);
    buf_printf(&b, ",\"Tty\":%d,\"OpenStdin\":%d,\"StdinOnce\":%d,\"AutoRemove\":%d,\"Created\":%ld,\"Started\":%ld,"
                   "\"Finished\":%ld,\"Running\":%d,\"ExitCode\":%d,\"Config\":",
               c->tty, c->open_stdin, c->stdin_once, c->auto_remove, (long)c->created, (long)c->started,
               (long)c->finished, c->running, c->exit_code);
    json_write(&b, c->config);
    buf_puts(&b, "}\n");
    char p[300];
    cdir(c, "meta.json", p, sizeof p);
    write_all_file(p, b.p, b.len);
    buf_free(&b);
}

static struct container *load_one(const char *id) {
    char p[300];
    snprintf(p, sizeof p, DATA "/containers/%s/meta.json", id);
    char *text = read_all(p, NULL);
    struct json *j = json_parse(text);
    free(text);
    if (!j) return NULL;
    struct container *c = calloc(1, sizeof *c);
    snprintf(c->id, sizeof c->id, "%s", json_str(j, "Id") ? json_str(j, "Id") : id);
    snprintf(c->name, sizeof c->name, "%s", json_str(j, "Name") ? json_str(j, "Name") : "");
    snprintf(c->image, sizeof c->image, "%s", json_str(j, "Image") ? json_str(j, "Image") : "");
    snprintf(c->image_id, sizeof c->image_id, "%s", json_str(j, "ImageID") ? json_str(j, "ImageID") : "");
    snprintf(c->workdir, sizeof c->workdir, "%s", json_str(j, "WorkingDir") ? json_str(j, "WorkingDir") : "/");
    snprintf(c->user, sizeof c->user, "%s", json_str(j, "User") ? json_str(j, "User") : "");
    snprintf(c->ports, sizeof c->ports, "%s", json_str(j, "Ports") ? json_str(j, "Ports") : "");
    snprintf(c->ports_json, sizeof c->ports_json, "%s", json_str(j, "PortsJSON") ? json_str(j, "PortsJSON") : "[]");
    snprintf(c->restart, sizeof c->restart, "%s", json_str(j, "Restart") ? json_str(j, "Restart") : "no");
    c->binds = strdup(json_str(j, "Binds") ? json_str(j, "Binds") : "");
    c->mounts_json = strdup(json_str(j, "MountsJSON") ? json_str(j, "MountsJSON") : "[]");
    c->ro_paths = strdup(json_str(j, "ROPaths") ? json_str(j, "ROPaths") : "");
    c->read_only = (int)json_num(j, "ReadOnly", 0);
    c->oom_killed = (int)json_num(j, "OOMKilled", 0);
    c->oom_kills = (int)json_num(j, "OOMKills", 0);
    c->volumes = strdup(json_str(j, "Volumes") ? json_str(j, "Volumes") : "\n");
    snprintf(c->ip, sizeof c->ip, "%s", json_str(j, "IP") ? json_str(j, "IP") : "");
    snprintf(c->hostname, sizeof c->hostname, "%s", json_str(j, "Hostname") ? json_str(j, "Hostname") : "");
    snprintf(c->netmode, sizeof c->netmode, "%s", json_str(j, "NetworkMode") ? json_str(j, "NetworkMode") : "host");
    c->nets = strdup(json_str(j, "Nets") ? json_str(j, "Nets") : "{}");
    c->healthcheck = strdup(json_str(j, "HealthcheckJSON") ? json_str(j, "HealthcheckJSON") : "");
    c->health_log = strdup("[]");
    snprintf(c->stopsignal, sizeof c->stopsignal, "%s", json_str(j, "StopSignal") ? json_str(j, "StopSignal") : "");
    c->argv = strv_from_json(json_get(j, "Argv"));
    c->env = strv_from_json(json_get(j, "Env"));
    c->tty = (int)json_num(j, "Tty", 0);
    c->open_stdin = (int)json_num(j, "OpenStdin", 0);
    c->stdin_once = (int)json_num(j, "StdinOnce", 0);
    c->auto_remove = (int)json_num(j, "AutoRemove", 0);
    c->created = (time_t)json_num(j, "Created", 0);
    c->started = (time_t)json_num(j, "Started", 0);
    c->finished = (time_t)json_num(j, "Finished", 0);
    c->exit_code = (int)json_num(j, "ExitCode", 0);
    c->running = (int)json_num(j, "Running", 0);
    c->pid = (pid_t)json_num(j, "Pid", 0);
    struct json *cfg = json_get(j, "Config");
    if (cfg) {
        struct buf b = {0};
        json_write(&b, cfg);
        c->config = json_parse(b.p);
        buf_free(&b);
    }
    json_free(j);
    c->in_fd = c->out_fd = c->err_fd = -1;
    return c;
}

// The session id of a process (from /proc/<pid>/stat), or -1.
static pid_t session_of(pid_t pid) {
    char path[64], text[1024];
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    FILE *f = fopen(path, "re");
    if (!f) return -1;
    size_t n = fread(text, 1, sizeof text - 1, f);
    fclose(f);
    text[n] = 0;
    char *p = strrchr(text, ')');
    int ppid, pgrp, sid;
    char st;
    if (!p || sscanf(p + 2, "%c %d %d %d", &st, &ppid, &pgrp, &sid) != 4) return -1;
    return (pid_t)sid;
}

int engine_stopping;

// The engine is stopping (SIGTERM: `systemctl stop docker`): its containers stop too, as
// Docker's, and keep their running state, so restart policies bring them back when it starts.
void containers_shutdown(void) {
    pthread_mutex_lock(&big_lock);
    engine_stopping = 1;
    struct container *was[512];
    int n = 0;
    for (struct container *c = all; c && n < 512; c = c->next) {
        if (c->removing || !c->running) continue;
        was[n++] = c;
        int sig = c->stopsignal[0] ? sig_number(c->stopsignal) : SIGTERM;
        if (c->frozen) kill(-c->pid, SIGCONT);
        kill(-c->pid, sig);
        kill(c->pid, sig);
    }
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 8;
    for (;;) {
        int left = 0;
        for (int i = 0; i < n; i++) left += was[i]->running;
        if (!left) break;
        if (pthread_cond_timedwait(&changed, &big_lock, &until) == ETIMEDOUT) {
            for (int i = 0; i < n; i++)
                if (was[i]->running) {
                    kill(-was[i]->pid, SIGKILL);
                    kill(was[i]->pid, SIGKILL);
                }
            until.tv_sec += 2;
        }
    }
    for (int i = 0; i < n; i++) {
        was[i]->running = 1;  // "running when the engine stopped"
        was[i]->pid = 0;
        save(was[i]);
    }
    pthread_mutex_unlock(&big_lock);
    log_engine("stopped (%d containers stopped with it)", n);
}

void containers_load(void) {
    mkdirs(DATA "/containers");
    DIR *d = opendir(DATA "/containers");
    struct dirent *e;
    struct container *restart[256];
    int nr = 0;
    while (d && (e = readdir(d))) {
        if (strlen(e->d_name) != 64) continue;
        struct container *c = load_one(e->d_name);
        if (!c) continue;
        // Running when the engine last stopped: its processes ended with the app, or, when
        // the engine alone was stopped without stopping them, they are still there, holding
        // its address and ports (a new container given that address could not bind). Those
        // go: the container's first program is its session's leader.
        if (c->running && c->pid > 0 && session_of(c->pid) == c->pid) {
            kill(-c->pid, SIGKILL);
            kill(c->pid, SIGKILL);
            log_engine("stopped %s's processes left from before", c->name);
        }
        if (c->running) {
            c->running = 0;
            c->exit_code = 255;
            c->finished = time(NULL);
            save(c);
            if ((!strcmp(c->restart, "always") || !strcmp(c->restart, "unless-stopped")) && nr < 256) restart[nr++] = c;
        }
        c->next = all;
        all = c;
    }
    if (d) closedir(d);
    for (int i = 0; i < nr; i++) {
        char err[512];
        pthread_mutex_lock(&big_lock);
        if (container_start(restart[i], err, sizeof err) != 0) log_engine("restarting %s: %s", restart[i]->name, err);
        pthread_mutex_unlock(&big_lock);
    }
}

void container_rootfs(struct container *c, char *out, size_t n) {
    cdir(c, "rootfs", out, n);
}

struct container *containers_head(void) {
    return all;
}

void container_save(struct container *c) {
    save(c);
}

struct container *container_find(const char *name) {
    if (name[0] == '/') name++;
    size_t l = strlen(name);
    struct container *prefix = NULL;
    int hits = 0;
    for (struct container *c = all; c; c = c->next) {
        if (c->removing) continue;
        if (!strcmp(c->id, name) || !strcmp(c->name, name)) return c;
        if (l >= 3 && !strncmp(c->id, name, l)) {
            prefix = c;
            hits++;
        }
    }
    return hits == 1 ? prefix : NULL;
}

int containers_count(int running_only) {
    int n = 0;
    pthread_mutex_lock(&big_lock);
    for (struct container *c = all; c; c = c->next) n += !c->removing && (!running_only || c->running);
    pthread_mutex_unlock(&big_lock);
    return n;
}

int image_users(const char *id) {
    pthread_mutex_lock(&big_lock);
    int n = 0;
    for (struct container *c = all; c; c = c->next) n += !c->removing && !strcmp(c->image_id, id);
    pthread_mutex_unlock(&big_lock);
    return n;
}

int image_in_use(const char *id) {
    pthread_mutex_lock(&big_lock);
    int used = 0;
    for (struct container *c = all; c; c = c->next) used |= !c->removing && !strcmp(c->image_id, id);
    pthread_mutex_unlock(&big_lock);
    return used;
}

int volume_users(const char *name) {
    char key[300];
    snprintf(key, sizeof key, "\n%s\n", name);
    pthread_mutex_lock(&big_lock);
    int n = 0;
    for (struct container *c = all; c; c = c->next) n += !c->removing && c->volumes && strstr(c->volumes, key) != NULL;
    pthread_mutex_unlock(&big_lock);
    return n;
}

// ------------------------------------------------------------------ mounts

// `path` inside the container's root `root`, following the container's own symlinks there
// (an absolute link is relative to `root`), into `out` (a path on this system).
int path_in_root(const char *root, const char *path, char *out, size_t n) {
    char rest[4096], cur[4096] = "", next[8192];
    snprintf(rest, sizeof rest, "%s", path);
    int links = 0;
    char *p = rest;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        size_t l = strcspn(p, "/");
        char comp[256];
        if (l >= sizeof comp) return -1;
        memcpy(comp, p, l);
        comp[l] = 0;
        p += l;
        if (!strcmp(comp, ".")) continue;
        if (!strcmp(comp, "..")) {
            char *slash = strrchr(cur, '/');
            if (slash) *slash = 0;
            continue;
        }
        char full[8400], target[4096];
        snprintf(full, sizeof full, "%s%s/%s", root, cur, comp);
        struct stat st;
        if (lstat(full, &st) == 0 && S_ISLNK(st.st_mode)) {
            ssize_t tl = readlink(full, target, sizeof target - 1);
            if (tl <= 0 || ++links > 40) return -1;
            target[tl] = 0;
            snprintf(next, sizeof next, "%s/%s", target, p);
            if (target[0] == '/') cur[0] = 0;
            snprintf(rest, sizeof rest, "%s", next);
            p = rest;
            continue;
        }
        size_t cl = strlen(cur);
        if (cl + l + 2 > sizeof cur) return -1;
        snprintf(cur + cl, sizeof cur - cl, "/%s", comp);
    }
    snprintf(out, n, "%s%s", root, cur[0] ? cur : "/");
    return 0;
}

// A path in the container as a path on this system: in a mount, under the mount's source;
// else in its root (its own symlinks followed there). Under big_lock.
int container_host_path(struct container *c, const char *path, char *out, size_t n) {
    size_t best = 0;
    char src[1100] = "";
    for (const char *b = c->binds; b && *b;) {
        const char *eq = strchr(b, '='), *end = strchr(b, ';');
        if (!end) end = b + strlen(b);
        if (!eq || eq > end) break;
        size_t dl = (size_t)(eq - b);
        if (dl > best && !strncmp(path, b, dl) && (path[dl] == 0 || path[dl] == '/')) {
            best = dl;
            snprintf(src, sizeof src, "%.*s", (int)(end - eq - 1), eq + 1);
        }
        b = *end ? end + 1 : end;
    }
    if (best) {
        snprintf(out, n, "%s%s", src, path + best);
        return 0;
    }
    char root[400];
    cdir(c, "rootfs", root, sizeof root);
    return path_in_root(root, path, out, n);
}

struct mnt {
    char type[8];     // bind, volume, tmpfs
    char name[256];   // a volume's
    char src[1024];   // a bind's path; a volume's _data
    char dst[512];
    int rw, nocopy, from_binds;
    const struct json *labels;
};

#define MAX_MOUNTS 16

static int add_mount(struct mnt *m, int *n, const struct mnt *one) {
    for (int i = 0; i < *n; i++)
        if (!strcmp(m[i].dst, one->dst)) return 0;  // the first given for a path wins
    if (*n == MAX_MOUNTS) return -1;
    m[(*n)++] = *one;
    return 0;
}

static void clean_dst(char *dst) {
    size_t l = strlen(dst);
    while (l > 1 && dst[l - 1] == '/') dst[--l] = 0;
}

// The mounts a create request asks for: HostConfig.Binds, HostConfig.Mounts, HostConfig.Tmpfs,
// HostConfig.VolumesFrom, then the request's and the image's Volumes (anonymous volumes).
static int collect_mounts(struct json *body, struct json *icfg, struct mnt *m, int *n, char *err, size_t errn) {
    struct json *hc = json_get(body, "HostConfig");
    struct mnt one;
    struct json *binds = json_get(hc, "Binds");
    for (int i = 0; i < json_len(binds); i++) {
        const char *spec = json_at(binds, i)->str;
        if (!spec) continue;
        memset(&one, 0, sizeof one);
        char text[1600];
        snprintf(text, sizeof text, "%s", spec);
        char *f1 = text, *f2 = strchr(f1, ':'), *f3 = NULL;
        if (f2) {
            *f2++ = 0;
            f3 = strchr(f2, ':');
            if (f3) *f3++ = 0;
        }
        one.rw = !(f3 && strstr(f3, "ro") && !strstr(f3, "rw"));
        one.from_binds = 1;
        if (!f2) {  // "dst" alone: an anonymous volume
            snprintf(one.type, sizeof one.type, "volume");
            snprintf(one.dst, sizeof one.dst, "%s", f1);
        } else if (f1[0] == '/') {
            snprintf(one.type, sizeof one.type, "bind");
            snprintf(one.src, sizeof one.src, "%s", f1);
            snprintf(one.dst, sizeof one.dst, "%s", f2);
        } else {
            snprintf(one.type, sizeof one.type, "volume");
            snprintf(one.name, sizeof one.name, "%s", f1);
            snprintf(one.dst, sizeof one.dst, "%s", f2);
        }
        if (one.dst[0] != '/') {
            snprintf(err, errn, "invalid volume specification: '%s': invalid mount config: mount path must be absolute", spec);
            return 400;
        }
        clean_dst(one.dst);
        if (add_mount(m, n, &one)) goto many;
    }
    struct json *mounts = json_get(hc, "Mounts");
    for (int i = 0; i < json_len(mounts); i++) {
        struct json *e = json_at(mounts, i);
        const char *type = json_str(e, "Type"), *src = json_str(e, "Source"), *dst = json_str(e, "Target");
        memset(&one, 0, sizeof one);
        if (!type) type = "volume";
        if (!dst || dst[0] != '/') {
            snprintf(err, errn, "invalid mount config for type \"%s\": invalid mount path: '%s' mount path must be absolute", type, dst ? dst : "");
            return 400;
        }
        if (strcmp(type, "bind") && strcmp(type, "volume") && strcmp(type, "tmpfs")) {
            snprintf(err, errn, "mount type \"%s\" is not supported by Lampara's engine", type);
            return 400;
        }
        snprintf(one.type, sizeof one.type, "%s", type);
        snprintf(one.dst, sizeof one.dst, "%s", dst);
        clean_dst(one.dst);
        one.rw = !json_bool(e, "ReadOnly", 0);
        struct json *vo = json_get(e, "VolumeOptions");
        one.nocopy = json_bool(vo, "NoCopy", 0);
        one.labels = json_get(vo, "Labels");
        if (!strcmp(type, "bind")) {
            if (!src || src[0] != '/') {
                snprintf(err, errn, "invalid mount config for type \"bind\": invalid mount path: '%s' mount path must be absolute", src ? src : "");
                return 400;
            }
            struct stat st;
            if (stat(src, &st) != 0 && !json_bool(json_get(e, "BindOptions"), "CreateMountpoint", 0)) {
                snprintf(err, errn, "invalid mount config for type \"bind\": bind source path does not exist: %s", src);
                return 400;
            }
            snprintf(one.src, sizeof one.src, "%s", src);
        } else if (!strcmp(type, "volume") && src && *src) {
            snprintf(one.name, sizeof one.name, "%s", src);
        }
        if (add_mount(m, n, &one)) goto many;
    }
    struct json *tmpfs = json_get(hc, "Tmpfs");
    for (struct json *e = tmpfs ? tmpfs->child : NULL; e; e = e->next) {
        if (!e->key || e->key[0] != '/') continue;
        memset(&one, 0, sizeof one);
        snprintf(one.type, sizeof one.type, "tmpfs");
        snprintf(one.dst, sizeof one.dst, "%s", e->key);
        clean_dst(one.dst);
        one.rw = 1;
        if (add_mount(m, n, &one)) goto many;
    }
    struct json *from = json_get(hc, "VolumesFrom");
    for (int i = 0; i < json_len(from); i++) {
        const char *spec = json_at(from, i)->str;
        if (!spec) continue;
        char cname[200];
        snprintf(cname, sizeof cname, "%s", spec);
        char *colon = strchr(cname, ':');
        if (colon) *colon = 0;
        pthread_mutex_lock(&big_lock);
        struct container *o = container_find(cname);
        struct json *om = o ? json_parse(o->mounts_json) : NULL;
        pthread_mutex_unlock(&big_lock);
        if (!o) {
            snprintf(err, errn, "No such container: %s", cname);
            return 404;
        }
        for (int k = 0; k < json_len(om); k++) {
            struct json *e = json_at(om, k);
            const char *type = json_str(e, "Type");
            if (!type || !strcmp(type, "tmpfs")) continue;
            memset(&one, 0, sizeof one);
            snprintf(one.type, sizeof one.type, "%s", type);
            snprintf(one.name, sizeof one.name, "%s", json_str(e, "Name") ? json_str(e, "Name") : "");
            snprintf(one.src, sizeof one.src, "%s", json_str(e, "Source") ? json_str(e, "Source") : "");
            snprintf(one.dst, sizeof one.dst, "%s", json_str(e, "Destination") ? json_str(e, "Destination") : "");
            one.rw = json_bool(e, "RW", 1) && !(colon && !strcmp(colon + 1, "ro"));
            one.nocopy = 1;
            if (one.dst[0] == '/' && add_mount(m, n, &one)) {
                json_free(om);
                goto many;
            }
        }
        json_free(om);
    }
    struct json *vols[2] = {json_get(body, "Volumes"), json_get(icfg, "Volumes")};
    for (int v = 0; v < 2; v++) {
        for (struct json *e = vols[v] ? vols[v]->child : NULL; e; e = e->next) {
            if (!e->key || e->key[0] != '/') continue;
            memset(&one, 0, sizeof one);
            snprintf(one.type, sizeof one.type, "volume");
            snprintf(one.dst, sizeof one.dst, "%s", e->key);
            clean_dst(one.dst);
            one.rw = 1;
            if (add_mount(m, n, &one)) goto many;
        }
    }
    return 0;
many:
    snprintf(err, errn, "too many mounts: Lampara's engine gives a container at most %d", MAX_MOUNTS);
    return 400;
}

// Makes the volumes, the mount points in the container's root and the runtime's table.
static int prepare_mounts(struct container *c, struct mnt *m, int n, const char *root, char *err, size_t errn) {
    struct buf binds = {0}, mj = {0}, vols = {0}, rop = {0};
    buf_puts(&mj, "[");
    buf_puts(&vols, "\n");
    for (int i = 0; i < n; i++) {
        char at[4200];
        if (path_in_root(root, m[i].dst, at, sizeof at) != 0) {
            snprintf(err, errn, "cannot place the mount %s in the container", m[i].dst);
            goto fail;
        }
        if (!strcmp(m[i].type, "tmpfs")) {
            mkdirs(at);
            buf_printf(&mj, "%s{\"Type\":\"tmpfs\",\"Source\":\"\",\"Destination\":", mj.len > 1 ? "," : "");
            json_quote(&mj, m[i].dst);
            buf_puts(&mj, ",\"Mode\":\"\",\"RW\":true,\"Propagation\":\"\"}");
            buf_printf(&rop, "%s%s=rw", rop.len ? ";" : "", m[i].dst); // writable under --read-only
            continue;
        }
        if (!strcmp(m[i].type, "volume")) {
            int anon = !m[i].name[0];
            if (anon) random_hex(m[i].name, 64);
            int made = volume_ensure(m[i].name, m[i].labels, NULL, anon);
            if (made < 0) {
                snprintf(err, errn, "create %s: \"%s\" includes invalid characters for a local volume name, only \"[a-zA-Z0-9][a-zA-Z0-9_.-]\" are allowed", m[i].name, m[i].name);
                goto fail;
            }
            volume_path(m[i].name, m[i].src, sizeof m[i].src);
            // An empty volume first takes the image's files at its path (as Docker's).
            struct stat st;
            if (!m[i].nocopy && volume_empty(m[i].name) && stat(at, &st) == 0 && S_ISDIR(st.st_mode)) {
                char from[4300];
                snprintf(from, sizeof from, "%s/.", at);
                const char *cp[] = {BUSYBOX, "cp", "-a", from, m[i].src, NULL};
                if (run(cp, NULL) != 0) log_engine("volume %s: copying the image's %s failed", m[i].name, m[i].dst);
            }
            char key[300];
            snprintf(key, sizeof key, "\n%s\n", m[i].name);
            if (!strstr(vols.p, key)) buf_printf(&vols, "%s\n", m[i].name);
        } else if (m[i].from_binds) {
            struct stat st;
            if (stat(m[i].src, &st) != 0) mkdirs(m[i].src);  // -v creates a missing source directory
        }
        if (strpbrk(m[i].dst, ";=") || strpbrk(m[i].src, ";=")) {
            snprintf(err, errn, "mount paths with ';' or '=' are not supported: %s", m[i].dst);
            goto fail;
        }
        // The mount point: a directory, or a file for a file.
        struct stat st;
        int is_dir = stat(m[i].src, &st) != 0 || S_ISDIR(st.st_mode);
        if (is_dir) {
            mkdirs(at);
        } else {
            char parent[4200];
            snprintf(parent, sizeof parent, "%s", at);
            char *slash = strrchr(parent, '/');
            if (slash && slash != parent) {
                *slash = 0;
                mkdirs(parent);
            }
            if (lstat(at, &st) != 0) {
                int fd = open(at, O_WRONLY | O_CREAT | O_CLOEXEC, 0644);
                if (fd >= 0) close(fd);
            }
        }
        buf_printf(&binds, "%s%s=%s", binds.len ? ";" : "", m[i].dst, m[i].src);
        buf_printf(&rop, "%s%s=%s", rop.len ? ";" : "", m[i].dst, m[i].rw ? "rw" : "ro");
        buf_printf(&mj, "%s{\"Type\":\"%s\",", mj.len > 1 ? "," : "", m[i].type);
        if (m[i].name[0]) {
            buf_puts(&mj, "\"Name\":");
            json_quote(&mj, m[i].name);
            buf_puts(&mj, ",");
        }
        buf_puts(&mj, "\"Source\":");
        json_quote(&mj, m[i].src);
        buf_puts(&mj, ",\"Destination\":");
        json_quote(&mj, m[i].dst);
        buf_printf(&mj, ",%s\"Mode\":\"%s\",\"RW\":%s,\"Propagation\":\"%s\"}",
                   !strcmp(m[i].type, "volume") ? "\"Driver\":\"local\"," : "", !strcmp(m[i].type, "volume") ? "z" : "",
                   m[i].rw ? "true" : "false", !strcmp(m[i].type, "bind") ? "rprivate" : "");
    }
    buf_puts(&mj, "]");
    c->binds = strdup(binds.p ? binds.p : "");
    c->ro_paths = strdup(rop.p ? rop.p : "");
    buf_free(&rop);
    c->mounts_json = strdup(mj.p);
    c->volumes = strdup(vols.p);
    buf_free(&binds);
    buf_free(&mj);
    buf_free(&vols);
    return 0;
fail:
    buf_free(&rop);
    // Anonymous volumes made for it go with it.
    for (int i = 0; i < n; i++) {
        if (!strcmp(m[i].type, "volume") && m[i].name[0] && volume_anonymous(m[i].name)) {
            char e2[256];
            volume_remove(m[i].name, 1, e2, sizeof e2);
        }
    }
    buf_free(&binds);
    buf_free(&mj);
    buf_free(&vols);
    return -1;
}

// ------------------------------------------------------------------ create

static const char *ADJ[] = {"brave", "calm", "eager", "fancy", "gentle", "happy", "jolly", "kind", "lively", "nice", "proud", "silly", "quiet", "witty", "zen", "bold"};
static const char *NOUN[] = {"lamp", "falcon", "otter", "maple", "comet", "harbor", "lotus", "pixel", "raven", "summit", "tiger", "willow", "ember", "quartz", "nova", "cedar"};

static void random_name(char *out, size_t n) {
    char r[5];
    random_hex(r, 4);
    unsigned v = (unsigned)strtoul(r, NULL, 16);
    snprintf(out, n, "%s_%s", ADJ[v % 16], NOUN[(v >> 4) % 16]);
}

static void add_env(char ***env, int *n, int *cap, const char *kv) {
    const char *eq = strchr(kv, '=');
    size_t kl = eq ? (size_t)(eq - kv) : strlen(kv);
    for (int i = 0; i < *n; i++) {
        if (!strncmp((*env)[i], kv, kl) && (*env)[i][kl] == '=') {
            if (!eq) return; // "NAME" alone: keep the image's
            free((*env)[i]);
            (*env)[i] = strdup(kv);
            return;
        }
    }
    if (!eq) return;
    if (*n + 2 > *cap) {
        *cap = *cap ? *cap * 2 : 16;
        *env = realloc(*env, (size_t)*cap * sizeof **env);
    }
    (*env)[(*n)++] = strdup(kv);
    (*env)[*n] = NULL;
}

static void add_endpoint(struct buf *nb, const char *name, const struct json *ep) {
    if (nb->len > 1) buf_puts(nb, ",");
    json_quote(nb, name);
    buf_puts(nb, ":{\"Aliases\":");
    struct json *al = json_get(ep, "Aliases");
    if (al && al->type == J_ARR && strcmp(name, "bridge")) json_write(nb, al);
    else buf_puts(nb, "[]");
    buf_puts(nb, "}");
}

int container_create(const char *name, struct json *body, struct buf *out, char *err, size_t errn) {
    const char *image = json_str(body, "Image");
    if (!image || !*image) {
        snprintf(err, errn, "config cannot be empty in order to create a container");
        return 400;
    }
    char image_id[65];
    if (!image_find(image, image_id)) {
        struct image_ref ref;
        snprintf(err, errn, "No such image: %s", parse_ref(image, &ref) == 0 ? ref.display : image);
        return 404;
    }
    char cname[128];
    if (name && *name) snprintf(cname, sizeof cname, "%s", name[0] == '/' ? name + 1 : name);
    else random_name(cname, sizeof cname);
    pthread_mutex_lock(&big_lock);
    struct container *dup = container_find(cname);
    if (dup && !strcmp(dup->name, cname)) {
        snprintf(err, errn, "Conflict. The container name \"/%s\" is already in use by container \"%s\". You have to remove (or rename) that container to be able to reuse that name.", cname, dup->id);
        pthread_mutex_unlock(&big_lock);
        return 409;
    }
    pthread_mutex_unlock(&big_lock);

    struct json *icfg_all = image_config(image_id), *icfg = json_get(icfg_all, "config");
    struct container *c = calloc(1, sizeof *c);
    random_hex(c->id, 64);
    snprintf(c->name, sizeof c->name, "%s", cname);
    snprintf(c->image, sizeof c->image, "%s", image);
    snprintf(c->image_id, sizeof c->image_id, "%s", image_id);
    c->created = time(NULL);
    c->in_fd = c->out_fd = c->err_fd = -1;
    // Command: the request's Entrypoint replaces the image's (and drops the image's Cmd).
    struct json *ep = json_get(body, "Entrypoint"), *cmd = json_get(body, "Cmd");
    int ep_given = ep && ep->type != J_NULL;
    if (!ep_given) ep = json_get(icfg, "Entrypoint");
    if (!cmd || cmd->type == J_NULL) cmd = ep_given ? NULL : json_get(icfg, "Cmd");
    int n = 0;
    char **argv = calloc((size_t)(json_len(ep) + json_len(cmd) + 2), sizeof *argv);
    if (ep && ep->type == J_STR) argv[n++] = strdup(ep->str);
    for (int i = 0; ep && ep->type == J_ARR && i < json_len(ep); i++) argv[n++] = strdup(json_at(ep, i)->str ? json_at(ep, i)->str : "");
    if (cmd && cmd->type == J_STR) argv[n++] = strdup(cmd->str);
    for (int i = 0; cmd && cmd->type == J_ARR && i < json_len(cmd); i++) argv[n++] = strdup(json_at(cmd, i)->str ? json_at(cmd, i)->str : "");
    if (!n) {
        free(argv);
        free(c);
        json_free(icfg_all);
        snprintf(err, errn, "no command specified");
        return 400;
    }
    c->argv = argv;
    int en = 0, ecap = 0;
    char **env = NULL;
    add_env(&env, &en, &ecap, "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    struct json *ie = json_get(icfg, "Env"), *be = json_get(body, "Env");
    for (int i = 0; i < json_len(ie); i++) if (json_at(ie, i)->str) add_env(&env, &en, &ecap, json_at(ie, i)->str);
    for (int i = 0; i < json_len(be); i++) if (json_at(be, i)->str) add_env(&env, &en, &ecap, json_at(be, i)->str);
    c->env = env ? env : calloc(1, sizeof(char *));
    const char *wd = json_str(body, "WorkingDir");
    if (!wd || !*wd) wd = json_str(icfg, "WorkingDir");
    snprintf(c->workdir, sizeof c->workdir, "%s", wd && *wd ? wd : "/");
    const char *user = json_str(body, "User");
    if (!user || !*user) user = json_str(icfg, "User");
    snprintf(c->user, sizeof c->user, "%s", user ? user : "");
    c->tty = json_bool(body, "Tty", 0);
    c->open_stdin = json_bool(body, "OpenStdin", 0);
    c->stdin_once = json_bool(body, "StdinOnce", 0);
    struct json *hc = json_get(body, "HostConfig");
    c->auto_remove = json_bool(hc, "AutoRemove", 0);
    c->read_only = json_bool(hc, "ReadonlyRootfs", 0);
    const char *rp = json_str(json_get(hc, "RestartPolicy"), "Name");
    snprintf(c->restart, sizeof c->restart, "%s", rp && *rp ? rp : "no");
    // Network: its own address on a network (bridge by default), or the system's (host).
    const char *nm = json_str(hc, "NetworkMode");
    if (!nm || !*nm || !strcmp(nm, "default")) nm = "bridge";
    snprintf(c->netmode, sizeof c->netmode, "%s", nm);
    int host_net = !strcmp(nm, "host");
    struct json *eps = json_get(json_get(body, "NetworkingConfig"), "EndpointsConfig");
    struct buf nb = {0};
    buf_puts(&nb, "{");
    if (!host_net && strncmp(nm, "container:", 10)) {
        char netname[256];
        if (!network_name(nm, netname, sizeof netname)) {
            snprintf(err, errn, "network %s not found", nm);
            buf_free(&nb);
            strv_free(c->argv);
            strv_free(c->env);
            free(c);
            json_free(icfg_all);
            return 404;
        }
        snprintf(c->netmode, sizeof c->netmode, "%s", netname);
        // The primary network first, then any other the request names (API 1.44).
        struct json *ep0 = json_get(eps, netname);
        add_endpoint(&nb, netname, ep0 ? ep0 : json_get(eps, nm));
        for (struct json *e = eps ? eps->child : NULL; e; e = e->next) {
            char name2[256];
            if (e->key && network_name(e->key, name2, sizeof name2) && strcmp(name2, netname)) add_endpoint(&nb, name2, e);
        }
    }
    buf_puts(&nb, "}");
    c->nets = nb.p;
    const char *hn = json_str(body, "Hostname");
    if (hn && *hn) snprintf(c->hostname, sizeof c->hostname, "%.63s", hn);
    else snprintf(c->hostname, sizeof c->hostname, "%.12s", c->id);
    // Published ports: {"80/tcp":[{"HostIp":"","HostPort":"8080"}]}. TCP: the engine's proxy
    // (own address) or the runtime's rewrite (host network); UDP: the runtime's rewrite.
    struct buf ports = {0}, pj = {0};
    buf_puts(&pj, "[");
    struct json *pb = json_get(hc, "PortBindings");
    struct buf all_ports = {0};  // "-P": every exposed port, at a free one of the system's
    buf_puts(&all_ports, "{");
    if (json_bool(hc, "PublishAllPorts", 0)) {
        struct json *ex[2] = {json_get(body, "ExposedPorts"), json_get(icfg, "ExposedPorts")};
        for (int k = 0; k < 2; k++) {
            for (struct json *e = ex[k] ? ex[k]->child : NULL; e; e = e->next) {
                if (!e->key || json_get(pb, e->key) || strstr(all_ports.p, e->key)) continue;
                if (all_ports.len > 1) buf_puts(&all_ports, ",");
                json_quote(&all_ports, e->key);
                buf_printf(&all_ports, ":[{\"HostIp\":\"\",\"HostPort\":\"%d\"}]", free_port());
            }
        }
    }
    buf_puts(&all_ports, "}");
    struct json *pall = json_parse(all_ports.p);
    buf_free(&all_ports);
    struct json *pbs[2] = {pb, pall};
    for (int k = 0; k < 2; k++) {
        for (struct json *e = pbs[k] ? pbs[k]->child : NULL; e; e = e->next) {
            int inside = atoi(e->key ? e->key : "0");
            const char *proto = e->key && strchr(e->key, '/') ? strchr(e->key, '/') + 1 : "tcp";
            for (int i = 0; i < json_len(e); i++) {
                const char *hp = json_str(json_at(e, i), "HostPort");
                const char *hip = json_str(json_at(e, i), "HostIp");
                int outside = hp && *hp ? atoi(hp) : free_port();
                if (inside <= 0 || outside <= 0) continue;
                if (host_net || strcmp(proto, "tcp"))
                    buf_printf(&ports, "%s%d:%d%s%s", ports.len ? "," : "", inside, outside, host_net ? "" : "/", host_net ? "" : proto);
                buf_printf(&pj, "%s{\"IP\":\"%s\",\"PrivatePort\":%d,\"PublicPort\":%d,\"Type\":\"%s\"}", pj.len > 1 ? "," : "",
                           hip && *hip ? hip : "0.0.0.0", inside, outside, proto);
            }
        }
    }
    json_free(pall);
    buf_puts(&pj, "]");
    snprintf(c->ports, sizeof c->ports, "%s", ports.p ? ports.p : "");
    snprintf(c->ports_json, sizeof c->ports_json, "%s", pj.p);
    buf_free(&ports);
    buf_free(&pj);
    const char *ss = json_str(body, "StopSignal");
    if (!ss || !*ss) ss = json_str(icfg, "StopSignal");
    snprintf(c->stopsignal, sizeof c->stopsignal, "%s", ss ? ss : "");
    struct json *hcfg = json_get(body, "Healthcheck");
    if (!hcfg || hcfg->type != J_OBJ || !json_get(hcfg, "Test")) {
        // The request may set only some fields: the image's test with them.
        struct json *ih = json_get(icfg, "Healthcheck");
        hcfg = (hcfg && hcfg->type == J_OBJ && ih) ? hcfg : ih ? ih : hcfg;
    }
    struct buf hb = {0};
    if (hcfg && hcfg->type == J_OBJ) json_write(&hb, hcfg);
    c->healthcheck = hb.p ? hb.p : strdup("");
    c->health_log = strdup("[]");
    static struct mnt mounts[MAX_MOUNTS];  // under create_lock
    int nmounts = 0;
    pthread_mutex_lock(&create_lock);
    int mcode = collect_mounts(body, icfg, mounts, &nmounts, err, errn);
    if (mcode) {
        pthread_mutex_unlock(&create_lock);
        strv_free(c->argv);
        strv_free(c->env);
        free(c);
        json_free(icfg_all);
        return mcode;
    }
    struct buf cfgcopy = {0};
    json_write(&cfgcopy, body);
    c->config = json_parse(cfgcopy.p);
    buf_free(&cfgcopy);
    json_free(icfg_all);

    // The container's root: a copy of the image's, with its own name and resolver.
    char dir[300], root[400], src[300];
    cdir(c, NULL, dir, sizeof dir);
    mkdirs(dir);
    snprintf(root, sizeof root, "%s/rootfs", dir);
    snprintf(src, sizeof src, DATA "/images/%s/rootfs", image_id);
    const char *cp[] = {BUSYBOX, "cp", "-a", src, root, NULL};
    if (run(cp, NULL) != 0 || !file_exists(root) || prepare_mounts(c, mounts, nmounts, root, err, errn) != 0) {
        pthread_mutex_unlock(&create_lock);
        remove_tree(dir);
        if (!file_exists(root)) snprintf(err, errn, "cannot copy the image's files for the container");
        strv_free(c->argv);
        strv_free(c->env);
        json_free(c->config);
        free(c);
        return 500;
    }
    char p[600], text[512];
    snprintf(p, sizeof p, "%s/etc", root);
    mkdirs(p);
    snprintf(p, sizeof p, "%s/etc/hostname", root);
    int tl = snprintf(text, sizeof text, "%s\n", c->hostname);
    unlink(p);
    write_all_file(p, text, (size_t)tl);
    snprintf(p, sizeof p, "%s/etc/hosts", root);
    tl = snprintf(text, sizeof text, "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n127.0.1.1\t%.12s %s\n", c->id, c->name);
    unlink(p);
    write_all_file(p, text, (size_t)tl);
    size_t rl;
    char *resolv = read_all("/etc/resolv.conf", &rl);
    snprintf(p, sizeof p, "%s/etc/resolv.conf", root);
    unlink(p);
    if (resolv) write_all_file(p, resolv, rl);
    free(resolv);
    static const char *const dirs[] = {"dev", "proc", "sys", "tmp"};
    for (size_t i = 0; i < sizeof dirs / sizeof dirs[0]; i++) {
        snprintf(p, sizeof p, "%s/%s", root, dirs[i]);
        mkdirs(p);
    }
    snprintf(p, sizeof p, "%s/tmp", root);
    chmod(p, 01777);
    // Programs tell they run in a container by it (as in Docker's).
    snprintf(p, sizeof p, "%s/.dockerenv", root);
    write_all_file(p, "", 0);
    pthread_mutex_unlock(&create_lock);

    pthread_mutex_lock(&big_lock);
    struct container *dup2 = container_find(c->name);
    if (dup2 && !strcmp(dup2->name, c->name)) {
        // Another create of the same name finished first (compose and scripts create in parallel).
        snprintf(err, errn, "Conflict. The container name \"/%s\" is already in use by container \"%s\". You have to remove (or rename) that container to be able to reuse that name.", c->name, dup2->id);
        pthread_mutex_unlock(&big_lock);
        remove_tree(dir);
        return 409;
    }
    if (!strncmp(c->netmode, "container:", 10)) {
        struct container *o = container_find(c->netmode + 10);
        if (o) snprintf(c->ip, sizeof c->ip, "%s", o->ip);
    } else if (strcmp(c->netmode, "host")) {
        network_allocate_ip(strcmp(c->netmode, "none") ? c->netmode : "bridge", c->ip);
    }
    c->next = all;
    all = c;
    save(c);
    hosts_refresh();
    pthread_mutex_unlock(&big_lock);
    buf_printf(out, "{\"Id\":\"%s\",\"Warnings\":[]}", c->id);
    log_engine("created %s (%s) from %s", c->name, c->id, image);
    pthread_mutex_lock(&big_lock);
    event_container(c, "create", NULL);
    pthread_mutex_unlock(&big_lock);
    return 201;
}

// ------------------------------------------------------------------ running programs

// /etc/passwd and /etc/group of the container (read after chroot, so its own).
static void set_user(const char *spec) {
    if (!spec || !*spec) return;
    char user[128], group[128] = "";
    snprintf(user, sizeof user, "%s", spec);
    char *colon = strchr(user, ':');
    if (colon) {
        *colon = 0;
        snprintf(group, sizeof group, "%s", colon + 1);
    }
    uid_t uid = 0;
    gid_t gid = 0;
    char home[512] = "/";
    int found = 0;
    FILE *f = fopen("/etc/passwd", "re");
    char line[1024];
    while (f && fgets(line, sizeof line, f)) {
        char *fields[7] = {0};
        int k = 0;
        for (char *p = line, *s; k < 7 && (s = strsep(&p, ":")); ) fields[k++] = s;
        if (k >= 6 && (!strcmp(fields[0], user) || !strcmp(fields[2], user))) {
            uid = (uid_t)atol(fields[2]);
            gid = (gid_t)atol(fields[3]);
            snprintf(home, sizeof home, "%s", fields[5]);
            found = 1;
            break;
        }
    }
    if (f) fclose(f);
    if (!found) {
        uid = (uid_t)atol(user);
        gid = uid;
    }
    if (group[0]) {
        int gfound = 0;
        f = fopen("/etc/group", "re");
        while (f && fgets(line, sizeof line, f)) {
            char *n = strtok(line, ":");
            strtok(NULL, ":");
            char *g = strtok(NULL, ":");
            if (n && g && (!strcmp(n, group) || !strcmp(g, group))) {
                gid = (gid_t)atol(g);
                gfound = 1;
                break;
            }
        }
        if (f) fclose(f);
        if (!gfound) gid = (gid_t)atol(group);
    }
    if (!getenv("HOME")) setenv("HOME", home, 1);
    setgroups(1, &gid);
    if (setgid(gid) != 0 || setuid(uid) != 0) {
        dprintf(2, "lampara-docker: cannot switch to user %s\n", spec);
        _exit(126);
    }
}

// Starts argv in the container's root. Fills the parent's ends: in (stdin or pty), out, err.
// Returns the pid, or -1 with `err` set (as Docker words a failed start).
pid_t container_launch(struct container *c, char **argv, char **env, const char *workdir, const char *user, int tty,
                    int *in, int *out, int *errfd, char *err, size_t errn) {
    int pin[2] = {-1, -1}, pout[2] = {-1, -1}, perr[2] = {-1, -1}, status[2];
    int master = -1;
    char slave[128] = "";
    if (tty) {
        master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0 || ptsname_r(master, slave, sizeof slave) != 0) {
            snprintf(err, errn, "cannot open a terminal for the container: %s", strerror(errno));
            if (master >= 0) close(master);
            return -1;
        }
    } else if (pipe2(pin, O_CLOEXEC) || pipe2(pout, O_CLOEXEC) || pipe2(perr, O_CLOEXEC)) {
        snprintf(err, errn, "cannot make pipes: %s", strerror(errno));
        return -1;
    }
    if (pipe2(status, O_CLOEXEC) != 0) {
        snprintf(err, errn, "cannot make a pipe: %s", strerror(errno));
        return -1;
    }
    char root[400];
    cdir(c, "rootfs", root, sizeof root);
    // LAMPARA_RO, built before the fork (the child only sets it): a read-only root, then each
    // mount as it was asked (volumes and tmpfs under a read-only root stay writable).
    char ro_env[4096] = "";
    {
        int any_ro = c->read_only || (c->ro_paths && strstr(c->ro_paths, "=ro"));
        if (any_ro) snprintf(ro_env, sizeof ro_env, "%s%s%s", c->read_only ? "/=ro" : "",
                             c->read_only && c->ro_paths && c->ro_paths[0] ? ";" : "", c->ro_paths ? c->ro_paths : "");
    }
    pid_t pid = fork();
    if (pid < 0) {
        snprintf(err, errn, "fork: %s", strerror(errno));
        return -1;
    }
    if (pid == 0) {
        setsid();
        if (tty) {
            int s = open(slave, O_RDWR);
            if (s < 0) _exit(126);
            ioctl(s, TIOCSCTTY, 0);
            dup2(s, 0);
            dup2(s, 1);
            dup2(s, 2);
            if (s > 2) close(s);
        } else {
            dup2(pin[0], 0);
            dup2(pout[1], 1);
            dup2(perr[1], 2);
        }
        signal(SIGPIPE, SIG_DFL);
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL);
        int e = 0;
        const char *what = "chroot";
        // A working directory in a mount: entered from the mount's source (opened before the
        // chroot), so the program starts in the mounted directory and not its mount point.
        const char *wd = workdir && *workdir ? workdir : "/";
        int wfd = -1;
        const char *wrest = NULL;
        size_t best = 0;
        for (const char *b = c->binds; b && *b;) {
            const char *eq = strchr(b, '='), *end = strchr(b, ';');
            if (!end) end = b + strlen(b);
            if (!eq || eq > end) break;
            size_t dl = (size_t)(eq - b);
            if (dl > best && !strncmp(wd, b, dl) && (wd[dl] == 0 || wd[dl] == '/' || dl == 1)) {
                char src[1100];
                snprintf(src, sizeof src, "%.*s", (int)(end - eq - 1), eq + 1);
                int fd = open(src, O_PATH | O_DIRECTORY | O_CLOEXEC);
                if (fd >= 0) {
                    if (wfd >= 0) close(wfd);
                    wfd = fd;
                    best = dl;
                    wrest = wd + dl;
                }
            }
            b = *end ? end + 1 : end;
        }
        if (chroot(root) != 0) e = errno;
        if (!e) {
            clearenv();
            for (int i = 0; env && env[i]; i++) putenv(env[i]);
            setenv("HOSTNAME", c->hostname[0] ? c->hostname : "localhost", 0);
            if (c->ip[0]) setenv("LAMPARA_IP", c->ip, 1);
            // The container's init is no process 1 here: tini (n8n, many images) reaps its
            // descendants as a subreaper instead, which an app may be (prctl), and stops
            // warning that zombie reaping won't work.
            setenv("TINI_SUBREAPER", "1", 0);
            if (tty) setenv("TERM", "xterm", 0);
            if (c->ports[0]) setenv("LAMPARA_PORTS", c->ports, 1);
            if (c->binds && c->binds[0]) setenv("LAMPARA_BINDS", c->binds, 1);
            // --read-only and read-only volumes, refused by the runtime (EROFS); the
            // container's own hostname, answered by uname (not with the host's network).
            if (ro_env[0]) setenv("LAMPARA_RO", ro_env, 1);
            if (strcmp(c->netmode, "host") && c->hostname[0]) setenv("LAMPARA_HOSTNAME", c->hostname, 1);
            // Its own cgroup at /sys/fs/cgroup (cgroup.c writes it): limits Java, Node and
            // others size themselves by, and the limit the engine enforces.
            setenv("LAMPARA_CGROUP", "/.lampara-cgroup", 1);
            set_user(user);
            if (!getenv("HOME")) setenv("HOME", "/root", 1);
            what = "chdir";
            if (wfd >= 0) {
                while (*wrest == '/') wrest++;
                if (fchdir(wfd) != 0) e = errno;
                else if (*wrest) {
                    mkdirs(wrest);
                    if (chdir(wrest) != 0) e = errno;
                }
                close(wfd);
            } else {
                mkdirs(wd);
                if (chdir(wd) != 0) e = errno;
            }
        }
        if (!e) {
            what = "exec";
            execvp(argv[0], argv);
            e = errno;
        }
        char msg[600];
        int n = snprintf(msg, sizeof msg, "%s %d", what, e);
        if (write(status[1], msg, (size_t)n) < 0) { /* the engine left */ }
        _exit(127);
    }
    close(status[1]);
    char msg[600] = "";
    ssize_t got = read(status[0], msg, sizeof msg - 1);
    close(status[0]);
    if (got > 0) {
        msg[got] = 0;
        char what[32] = "exec";
        int e = 0;
        sscanf(msg, "%31s %d", what, &e);
        if (!strcmp(what, "exec") && e == ENOENT)
            snprintf(err, errn, "failed to create task for container: exec: \"%s\": executable file not found in $PATH: unknown", argv[0]);
        else
            snprintf(err, errn, "failed to start the container: %s: %s", what, strerror(e));
        waitpid(pid, NULL, 0);
        if (tty) close(master);
        else {
            close(pin[0]); close(pin[1]); close(pout[0]); close(pout[1]); close(perr[0]); close(perr[1]);
        }
        return -1;
    }
    if (tty) {
        *in = master;
        *out = dup(master);
        *errfd = -1;
    } else {
        close(pin[0]);
        close(pout[1]);
        close(perr[1]);
        *in = pin[1];
        *out = pout[0];
        *errfd = perr[0];
    }
    return pid;
}

static void frame(struct buf *b, int stream, const char *data, size_t len) {
    unsigned char h[8] = {(unsigned char)stream, 0, 0, 0, (unsigned char)(len >> 24), (unsigned char)(len >> 16), (unsigned char)(len >> 8), (unsigned char)len};
    buf_add(b, (const char *)h, 8);
    buf_add(b, data, len);
}

// Output to the log and the attached clients. Under big_lock.
static void deliver(struct container *c, int logfd, int stream, const char *data, size_t len) {
    // The log holds one frame per line, so `docker logs --tail N` counts lines.
    struct buf b = {0};
    size_t start = 0;
    for (size_t i = 0; i < len; i++) {
        if (data[i] == '\n' || i == len - 1) {
            frame(&b, stream, data + start, i - start + 1);
            start = i + 1;
        }
    }
    if (logfd >= 0) write_full(logfd, b.p, b.len);
    buf_free(&b);
    for (struct attach *a = c->attachers; a; a = a->next) {
        if ((stream == 1 && !a->out) || (stream == 2 && !a->err)) continue;
        if (a->mux) {
            struct buf f = {0};
            frame(&f, stream, data, len);
            if (write_full(a->fd, f.p, f.len) != 0) a->out = a->err = 0;
            buf_free(&f);
        } else if (write_full(a->fd, data, len) != 0) {
            a->out = a->err = 0;
        }
    }
}

static void *supervise(void *arg) {
    struct container *c = arg;
    char lp[300];
    cdir(c, "log", lp, sizeof lp);
    int logfd = open(lp, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    int out = c->out_fd, err = c->err_fd;
    char data[65536];
    while (out >= 0 || err >= 0) {
        struct pollfd p[2] = {{out, POLLIN, 0}, {err, POLLIN, 0}};
        if (poll(p, 2, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 2; i++) {
            int *fd = i ? &err : &out;
            if (*fd < 0 || !(p[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            ssize_t n = read(*fd, data, sizeof data);
            if (n <= 0) {
                close(*fd);
                *fd = -1;
                continue;
            }
            pthread_mutex_lock(&big_lock);
            deliver(c, logfd, i ? 2 : 1, data, (size_t)n);
            pthread_mutex_unlock(&big_lock);
        }
    }
    int st = 0;
    while (waitpid(c->pid, &st, 0) < 0 && errno == EINTR) {}
    if (logfd >= 0) close(logfd);
    pthread_mutex_lock(&big_lock);
    proxy_stop(c);
    c->running = 0;
    c->exit_code = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
    c->finished = time(NULL);
    c->exits++;
    if (c->in_fd >= 0) close(c->in_fd);
    c->in_fd = c->out_fd = c->err_fd = -1;
    for (struct attach *a = c->attachers; a; a = a->next) shutdown(a->fd, SHUT_RDWR);
    c->frozen = 0;
    if (c->health[0]) c->health[0] = 0;
    save(c);
    log_engine("%s exited with %d", c->name, c->exit_code);
    char code[48];
    snprintf(code, sizeof code, "\"exitCode\":\"%d\"", c->exit_code);
    event_container(c, "die", code);
    int again = !engine_stopping && !c->removing && !c->paused &&
                (!strcmp(c->restart, "always") || !strcmp(c->restart, "unless-stopped") ||
                 (!strcmp(c->restart, "on-failure") && c->exit_code != 0));
    pthread_cond_broadcast(&changed);
    if (c->auto_remove && !again && !engine_stopping) {
        char e[256];
        container_remove(c, 1, 1, e, sizeof e);
    } else if (again) {
        pthread_mutex_unlock(&big_lock);
        sleep(1);
        pthread_mutex_lock(&big_lock);
        char e[512];
        if (!c->removing && !c->paused && !c->running && container_start(c, e, sizeof e) != 0) log_engine("restart %s: %s", c->name, e);
    }
    pthread_mutex_unlock(&big_lock);
    return NULL;
}

// ------------------------------------------------------------------ health checks

struct health_run {
    struct container *c;
    int exits;  // the run it checks
};

static long long hc_ns(struct json *h, const char *k, long long dflt) {
    double v = json_num(h, k, 0);
    return v > 0 ? (long long)v : dflt;
}

static void sleep_ns(long long ns) {
    struct timespec ts = {(time_t)(ns / 1000000000LL), (long)(ns % 1000000000LL)};
    while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {}
}

// One check: the test in the container, its exit code and output (up to 4 KiB).
static int health_probe(struct container *c, char **argv, long long timeout, struct buf *output) {
    int in = -1, out = -1, errfd = -1;
    char err[512];
    pthread_mutex_lock(&big_lock);
    pid_t pid = c->running ? container_launch(c, argv, c->env, c->workdir, c->user, 0, &in, &out, &errfd, err, sizeof err) : -1;
    pthread_mutex_unlock(&big_lock);
    if (pid < 0) {
        buf_puts(output, err);
        return -1;
    }
    close(in);
    struct timespec t0, t;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    int open_fds = 2, timed_out = 0;
    struct pollfd p[2] = {{out, POLLIN, 0}, {errfd, POLLIN, 0}};
    while (open_fds) {
        clock_gettime(CLOCK_MONOTONIC, &t);
        long long left = timeout - ((long long)(t.tv_sec - t0.tv_sec) * 1000000000LL + (t.tv_nsec - t0.tv_nsec));
        if (left <= 0) {
            timed_out = 1;
            break;
        }
        if (poll(p, 2, (int)(left / 1000000) + 1) <= 0) continue;
        for (int i = 0; i < 2; i++) {
            if (p[i].fd < 0 || !p[i].revents) continue;
            char chunk[1024];
            ssize_t n = read(p[i].fd, chunk, sizeof chunk);
            if (n <= 0) {
                close(p[i].fd);
                p[i].fd = -1;
                open_fds--;
            } else if (output->len < 4096) {
                buf_add(output, chunk, (size_t)n);
            }
        }
    }
    for (int i = 0; i < 2; i++) if (p[i].fd >= 0) close(p[i].fd);
    if (timed_out) {
        kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
    }
    int st = 0;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    if (timed_out) {
        output->len = 0;
        buf_printf(output, "Health check exceeded timeout (%llds)", timeout / 1000000000LL);
        return -1;
    }
    return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static void *health_loop(void *arg) {
    struct health_run *hr = arg;
    struct container *c = hr->c;
    pthread_mutex_lock(&big_lock);
    struct json *h = json_parse(c->healthcheck);
    pthread_mutex_unlock(&big_lock);
    struct json *test = json_get(h, "Test");
    const char *kind = json_len(test) ? json_at(test, 0)->str : NULL;
    char *argv[64] = {0};
    int n = 0;
    if (kind && !strcmp(kind, "CMD-SHELL") && json_len(test) > 1) {
        argv[n++] = "/bin/sh";
        argv[n++] = "-c";
        argv[n++] = json_at(test, 1)->str;
    } else if (kind && !strcmp(kind, "CMD")) {
        for (int i = 1; i < json_len(test) && n < 63; i++) argv[n++] = json_at(test, i)->str;
    }
    long long interval = hc_ns(h, "Interval", 30000000000LL), timeout = hc_ns(h, "Timeout", 30000000000LL);
    long long start_period = hc_ns(h, "StartPeriod", 0), start_interval = hc_ns(h, "StartInterval", 5000000000LL);
    int retries = (int)json_num(h, "Retries", 3);
    if (retries <= 0) retries = 3;
    struct timespec began;
    clock_gettime(CLOCK_MONOTONIC, &began);
    while (n) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        long long since = (long long)(now.tv_sec - began.tv_sec) * 1000000000LL + (now.tv_nsec - began.tv_nsec);
        int starting = since < start_period;
        sleep_ns(starting && start_period ? start_interval : interval);
        pthread_mutex_lock(&big_lock);
        int live = c->running && c->exits == hr->exits && !c->removing;
        pthread_mutex_unlock(&big_lock);
        if (!live) break;
        char t_start[64], t_end[64];
        iso_time(time(NULL), t_start, sizeof t_start);
        struct buf output = {0};
        int code = health_probe(c, argv, timeout, &output);
        iso_time(time(NULL), t_end, sizeof t_end);
        pthread_mutex_lock(&big_lock);
        if (!c->running || c->exits != hr->exits) {
            pthread_mutex_unlock(&big_lock);
            buf_free(&output);
            break;
        }
        char before[16];
        snprintf(before, sizeof before, "%s", c->health);
        if (code == 0) {
            snprintf(c->health, sizeof c->health, "healthy");
            c->failing = 0;
        } else if (!starting || !strcmp(c->health, "healthy")) {
            if (++c->failing >= retries) snprintf(c->health, sizeof c->health, "unhealthy");
        }
        // The log: the last five checks.
        struct json *log = json_parse(c->health_log);
        struct buf nl = {0};
        buf_puts(&nl, "[");
        int count = json_len(log), k = 0;
        for (int i = count >= 5 ? count - 4 : 0; i < count; i++) {
            if (k++) buf_puts(&nl, ",");
            json_write(&nl, json_at(log, i));
        }
        buf_printf(&nl, "%s{\"Start\":\"%s\",\"End\":\"%s\",\"ExitCode\":%d,\"Output\":", k ? "," : "", t_start, t_end, code);
        json_quote(&nl, output.p ? output.p : "");
        buf_puts(&nl, "}]");
        json_free(log);
        free(c->health_log);
        c->health_log = nl.p;
        if (strcmp(before, c->health)) {
            char action[48];
            snprintf(action, sizeof action, "health_status: %s", c->health);
            event_container(c, action, NULL);
            pthread_cond_broadcast(&changed);
        }
        pthread_mutex_unlock(&big_lock);
        buf_free(&output);
    }
    json_free(h);
    free(hr);
    return NULL;
}

// Under big_lock: a check thread for this run, if the container has a test.
static void health_start(struct container *c) {
    c->failing = 0;
    free(c->health_log);
    c->health_log = strdup("[]");
    c->health[0] = 0;
    if (!c->healthcheck || !*c->healthcheck) return;
    struct json *h = json_parse(c->healthcheck);
    struct json *test = json_get(h, "Test");
    const char *kind = json_len(test) ? json_at(test, 0)->str : NULL;
    int on = kind && (!strcmp(kind, "CMD") || !strcmp(kind, "CMD-SHELL")) && json_len(test) > 1;
    json_free(h);
    if (!on) return;
    snprintf(c->health, sizeof c->health, "starting");
    struct health_run *hr = malloc(sizeof *hr);
    hr->c = c;
    hr->exits = c->exits;
    pthread_t t;
    pthread_create(&t, NULL, health_loop, hr);
    pthread_detach(t);
}

// Under big_lock.
int container_start(struct container *c, char *err, size_t errn) {
    if (c->running) return 304;
    int in, out, errfd;
    c->oom_killed = c->oom_killed_now = 0;
    c->mem_peak = 0;
    cgroup_prepare(c);
    if (proxy_start(c, err, errn) != 0) return 500;
    pid_t pid = container_launch(c, c->argv, c->env, c->workdir, c->user, c->tty, &in, &out, &errfd, err, errn);
    if (pid < 0) {
        proxy_stop(c);
        c->exit_code = 127;
        save(c);
        return 400;
    }
    if (!c->open_stdin && in >= 0 && !c->tty) {
        close(in); // no stdin: the program reads end of file
        in = -1;
    }
    c->pid = pid;
    c->in_fd = in;
    c->out_fd = out;
    c->err_fd = errfd;
    c->running = 1;
    c->paused = 0;
    c->started = time(NULL);
    save(c);
    pthread_t t;
    pthread_create(&t, NULL, supervise, c);
    pthread_detach(t);
    pthread_cond_broadcast(&changed);
    log_engine("started %s (pid %d)", c->name, pid);
    event_container(c, "start", NULL);
    health_start(c);
    return 204;
}

// Under big_lock (released while waiting).
int container_stop(struct container *c, int timeout) {
    if (!c->running) return 304;
    c->paused = 1; // "stopped by the user": no restart
    int exits = c->exits;
    // The image's stop signal (nginx: SIGQUIT, a graceful stop), else SIGTERM.
    int sig = c->stopsignal[0] ? sig_number(c->stopsignal) : SIGTERM;
    char attr[32];
    snprintf(attr, sizeof attr, "\"signal\":\"%d\"", sig);
    event_container(c, "kill", attr);
    if (c->frozen) {
        kill(-c->pid, SIGCONT);
        c->frozen = 0;
    }
    kill(-c->pid, sig);
    kill(c->pid, sig);
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += timeout < 0 ? 10 : timeout;
    while (c->exits == exits) {
        if (pthread_cond_timedwait(&changed, &big_lock, &until) == ETIMEDOUT) {
            kill(-c->pid, SIGKILL);
            kill(c->pid, SIGKILL);
            while (c->exits == exits) pthread_cond_wait(&changed, &big_lock);
        }
    }
    event_container(c, "stop", NULL);
    return 204;
}

int container_kill(struct container *c, int sig) {
    if (!c->running) return 409;
    char attr[32];
    snprintf(attr, sizeof attr, "\"signal\":\"%d\"", sig);
    event_container(c, "kill", attr);
    if (c->frozen) {
        kill(-c->pid, SIGCONT);
        c->frozen = 0;
    }
    if (sig == SIGKILL || sig == SIGTERM) c->paused = 1;
    kill(-c->pid, sig);
    kill(c->pid, sig);
    return 204;
}

// Under big_lock.
int container_remove(struct container *c, int force, int volumes, char *err, size_t errn) {
    if (c->running) {
        if (!force) {
            snprintf(err, errn, "cannot remove container \"/%s\": container is running: stop the container before removing or force remove", c->name);
            return 409;
        }
        c->paused = 1;
        int exits = c->exits;
        kill(-c->pid, SIGKILL);
        kill(c->pid, SIGKILL);
        while (c->exits == exits) pthread_cond_wait(&changed, &big_lock);
    }
    if (c->removing) return 204;
    c->removing = 1;
    char dir[300];
    cdir(c, NULL, dir, sizeof dir);
    pthread_mutex_unlock(&big_lock);
    remove_tree(dir);
    pthread_mutex_lock(&big_lock);
    for (struct container **p = &all; *p; p = &(*p)->next) {
        if (*p == c) {
            *p = c->next;
            break;
        }
    }
    c->exits++;
    pthread_cond_broadcast(&changed);
    hosts_refresh();
    log_engine("removed %s", c->name);
    event_container(c, "destroy", NULL);
    if (volumes && c->volumes) {
        // Its anonymous volumes no other container uses (`rm -v`, `run --rm`).
        pthread_mutex_unlock(&big_lock);
        char *text = strdup(c->volumes);
        for (char *name = strtok(text, "\n"); name; name = strtok(NULL, "\n")) {
            char e2[256];
            if (volume_anonymous(name) && !volume_users(name)) volume_remove(name, 0, e2, sizeof e2);
        }
        free(text);
        pthread_mutex_lock(&big_lock);
    }
    // The record stays allocated: threads may still hold it (it is no longer listed).
    return 204;
}

int container_rename(struct container *c, const char *name, char *err, size_t errn) {
    if (name[0] == '/') name++;
    if (!*name || strlen(name) >= sizeof c->name || strspn(name, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-") != strlen(name)) {
        snprintf(err, errn, "Invalid container name (%s), only [a-zA-Z0-9][a-zA-Z0-9_.-] are allowed", name);
        return 400;
    }
    struct container *o = container_find(name);
    if (o && o != c && !strcmp(o->name, name)) {
        snprintf(err, errn, "Conflict. The container name \"/%s\" is already in use by container \"%s\". You have to remove (or rename) that container to be able to reuse that name.", name, o->id);
        return 409;
    }
    char old[160];
    snprintf(old, sizeof old, "\"oldName\":\"/%s\"", c->name);
    snprintf(c->name, sizeof c->name, "%s", name);
    save(c);
    hosts_refresh();
    event_container(c, "rename", old);
    return 204;
}

// ------------------------------------------------------------------ views

void container_prune(struct buf *out) {
    buf_puts(out, "{\"ContainersDeleted\":[");
    int k = 0;
    pthread_mutex_lock(&big_lock);
    for (int again = 1; again;) {
        again = 0;
        for (struct container *c = all; c; c = c->next) {
            if (c->removing || c->running) continue;
            char err[256];
            if (k++) buf_puts(out, ",");
            json_quote(out, c->id);
            container_remove(c, 0, 0, err, sizeof err);
            again = 1; // the list changed: walk it again
            break;
        }
    }
    pthread_mutex_unlock(&big_lock);
    buf_puts(out, "],\"SpaceReclaimed\":0}");
}

static void state_json(struct container *c, struct buf *b) {
    char started[64], finished[64];
    iso_time(c->started, started, sizeof started);
    iso_time(c->finished, finished, sizeof finished);
    const char *status = c->running ? "running" : c->started ? "exited" : "created";
    buf_printf(b, "{\"Status\":\"%s\",\"Running\":%s,\"Paused\":%s,\"Restarting\":false,\"OOMKilled\":%s,"
                  "\"Dead\":false,\"Pid\":%d,\"ExitCode\":%d,\"Error\":\"\",\"StartedAt\":\"%s\",\"FinishedAt\":\"%s\"}",
               c->frozen ? "paused" : status, c->running ? "true" : "false", c->frozen ? "true" : "false", c->oom_killed ? "true" : "false",
               c->running ? c->pid : 0, c->exit_code,
               c->started ? started : "0001-01-01T00:00:00Z", c->finished ? finished : "0001-01-01T00:00:00Z");
    if (c->health[0]) {
        b->len--;  // the closing brace
        buf_printf(b, ",\"Health\":{\"Status\":\"%s\",\"FailingStreak\":%d,\"Log\":%s}}", c->health, c->failing, c->health_log);
    }
}

static void command_text(struct container *c, struct buf *b) {
    struct buf t = {0};
    for (int i = 0; c->argv && c->argv[i]; i++) {
        if (i) buf_puts(&t, " ");
        buf_puts(&t, c->argv[i]);
    }
    json_quote(b, t.p ? t.p : "");
    buf_free(&t);
}

static int container_matches(struct container *c, const struct json *f) {
    const char *state = c->frozen ? "paused" : c->running ? "running" : c->started ? "exited" : "created";
    char idq[66];
    if (!filter_match(f, "status", state)) return 0;
    {
        // Docker matches names as regular expressions, against "/name" ("^dupe$", "web-1").
        const char *vals[32];
        int n = filter_values(f, "name", vals, 32), hit = !n;
        char slashed[140];
        snprintf(slashed, sizeof slashed, "/%s", c->name);
        for (int i = 0; i < n && !hit; i++) {
            regex_t re;
            if (regcomp(&re, vals[i], REG_EXTENDED | REG_NOSUB) == 0) {
                hit = !regexec(&re, slashed, 0, NULL, 0) || !regexec(&re, c->name, 0, NULL, 0);
                regfree(&re);
            } else {
                hit = strstr(c->name, vals[i][0] == '/' ? vals[i] + 1 : vals[i]) != NULL;
            }
        }
        if (!hit) return 0;
    }
    const char *ids[32];
    int ni = filter_values(f, "id", ids, 32), idhit = !ni;
    for (int i = 0; i < ni; i++) idhit |= !strncmp(c->id, ids[i], strlen(ids[i]));
    if (!idhit) return 0;
    snprintf(idq, sizeof idq, "%s", c->image_id);
    const char *anc[32];
    int na = filter_values(f, "ancestor", anc, 32), ahit = !na;
    for (int i = 0; i < na; i++) {
        char id[65];
        ahit |= !strcmp(c->image, anc[i]) || (image_find(anc[i], id) && !strcmp(id, c->image_id));
    }
    if (!ahit) return 0;
    char code[16];
    snprintf(code, sizeof code, "%d", c->exit_code);
    if (json_get(f, "exited") && (c->running || !c->started || !filter_match(f, "exited", code))) return 0;
    if (!filter_match(f, "health", c->health[0] ? c->health : "none")) return 0;
    const char *nv[16];
    int nn = filter_values(f, "network", nv, 16), nhit = !nn;
    for (int i = 0; i < nn; i++) {
        char name[256];
        nhit |= network_name(nv[i], name, sizeof name) && strstr(c->nets ? c->nets : "", name) != NULL;
    }
    if (!nhit) return 0;
    const char *vv[16];
    int vn = filter_values(f, "volume", vv, 16), vhit = !vn;
    for (int i = 0; i < vn; i++) vhit |= strstr(c->mounts_json, vv[i]) != NULL;
    if (!vhit) return 0;
    return labels_match(f, json_get(c->config, "Labels"));
}

void container_list(int show_all, const struct json *filters, struct buf *out) {
    buf_puts(out, "[");
    int first = 1;
    // A status filter lists stopped ones too, as Docker does.
    if (json_get(filters, "status") || json_get(filters, "exited")) show_all = 1;
    pthread_mutex_lock(&big_lock);
    for (struct container *c = all; c; c = c->next) {
        if (c->removing || (!show_all && !c->running) || !container_matches(c, filters)) continue;
        if (!first) buf_puts(out, ",");
        first = 0;
        char ago[64], status[160];
        human_ago(c->running ? c->started : c->finished, ago, sizeof ago);
        if (c->running) {
            snprintf(status, sizeof status, "Up %s%s%s%s%s", ago, c->frozen ? " (Paused)" : "",
                     c->health[0] ? (!strcmp(c->health, "starting") ? " (health: " : " (") : "", c->health[0] ? c->health : "",
                     c->health[0] ? ")" : "");
        }
        else if (c->started) snprintf(status, sizeof status, "Exited (%d) %s ago", c->exit_code, ago);
        else snprintf(status, sizeof status, "Created");
        buf_printf(out, "{\"Id\":\"%s\",\"Names\":[\"/%s\"],\"Image\":", c->id, c->name);
        json_quote(out, c->image);
        buf_printf(out, ",\"ImageID\":\"sha256:%s\",\"Command\":", c->image_id);
        command_text(c, out);
        buf_printf(out, ",\"Created\":%ld,\"Ports\":%s,\"Labels\":", (long)c->created, c->ports_json);
        struct json *labels = json_get(c->config, "Labels");
        json_write(out, labels ? labels : NULL);
        buf_printf(out, ",\"State\":\"%s\",\"Status\":", c->frozen ? "paused" : c->running ? "running" : c->started ? "exited" : "created");
        json_quote(out, status);
        buf_puts(out, ",\"HostConfig\":{\"NetworkMode\":");
        json_quote(out, c->netmode);
        buf_puts(out, "},\"NetworkSettings\":{\"Networks\":");
        network_endpoints_json(c, out);
        buf_printf(out, "},\"Mounts\":%s}", c->mounts_json);
    }
    pthread_mutex_unlock(&big_lock);
    buf_puts(out, "]");
}

void container_inspect(struct container *c, struct buf *out) {
    char created[64];
    iso_time(c->created, created, sizeof created);
    buf_printf(out, "{\"Id\":\"%s\",\"Created\":\"%s\",\"Path\":", c->id, created);
    json_quote(out, c->argv && c->argv[0] ? c->argv[0] : "");
    buf_puts(out, ",\"Args\":");
    strv_json(out, c->argv && c->argv[0] ? c->argv + 1 : NULL);
    buf_puts(out, ",\"State\":");
    state_json(c, out);
    char hosts[300];
    cdir(c, "rootfs/etc/hosts", hosts, sizeof hosts);
    buf_printf(out, ",\"Image\":\"sha256:%s\",\"ResolvConfPath\":\"\",\"HostnamePath\":\"\",\"HostsPath\":\"%s\",\"LogPath\":\"\",\"Name\":\"/%s\",\"RestartCount\":0,"
                    "\"Driver\":\"lampara-copy\",\"Platform\":\"linux\",\"MountLabel\":\"\",\"ProcessLabel\":\"\",\"AppArmorProfile\":\"\",\"HostConfig\":",
               c->image_id, hosts, c->name);
    // The request's HostConfig as given, with the engine's view of the network.
    struct json *hc = json_get(c->config, "HostConfig");
    buf_puts(out, "{");
    int k = 0;
    for (struct json *e = hc ? hc->child : NULL; e; e = e->next) {
        if (!strcmp(e->key, "NetworkMode")) continue;
        if (k++) buf_puts(out, ",");
        json_quote(out, e->key);
        buf_puts(out, ":");
        json_write(out, e);
    }
    buf_printf(out, "%s\"NetworkMode\":", k ? "," : "");
    json_quote(out, c->netmode);
    buf_printf(out, "},\"GraphDriver\":{\"Name\":\"lampara-copy\",\"Data\":null},\"Mounts\":%s,\"Config\":{\"Hostname\":", c->mounts_json);
    json_quote(out, c->hostname);
    buf_printf(out, ",\"Domainname\":\"\",\"User\":");
    json_quote(out, c->user);
    buf_printf(out, ",\"AttachStdin\":false,\"AttachStdout\":false,\"AttachStderr\":false,\"Tty\":%s,\"OpenStdin\":%s,\"StdinOnce\":%s,\"Env\":",
               c->tty ? "true" : "false", c->open_stdin ? "true" : "false", c->stdin_once ? "true" : "false");
    strv_json(out, c->env);
    buf_puts(out, ",\"Cmd\":");
    struct json *cmd = json_get(c->config, "Cmd");
    if (cmd) json_write(out, cmd);
    else strv_json(out, c->argv);
    buf_puts(out, ",\"Image\":");
    json_quote(out, c->image);
    buf_puts(out, ",\"Volumes\":");
    json_write(out, json_get(c->config, "Volumes"));
    buf_puts(out, ",\"WorkingDir\":");
    json_quote(out, c->workdir);
    buf_puts(out, ",\"Entrypoint\":");
    json_write(out, json_get(c->config, "Entrypoint"));
    buf_puts(out, ",\"ExposedPorts\":");
    json_write(out, json_get(c->config, "ExposedPorts"));
    buf_puts(out, ",\"Healthcheck\":");
    json_write(out, json_get(c->config, "Healthcheck"));
    buf_puts(out, ",\"Labels\":");
    struct json *labels = json_get(c->config, "Labels");
    if (labels) json_write(out, labels);
    else buf_puts(out, "{}");
    buf_puts(out, "},\"NetworkSettings\":{\"Bridge\":\"\",\"SandboxID\":\"\",\"SandboxKey\":\"\",\"Ports\":{");
    struct json *pj = json_parse(c->ports_json);
    for (int i = 0; i < json_len(pj); i++) {
        struct json *p = json_at(pj, i);
        if (i) buf_puts(out, ",");
        buf_printf(out, "\"%d/%s\":[{\"HostIp\":\"%s\",\"HostPort\":\"%d\"}]", (int)json_num(p, "PrivatePort", 0),
                   json_str(p, "Type") ? json_str(p, "Type") : "tcp", json_str(p, "IP") ? json_str(p, "IP") : "0.0.0.0",
                   (int)json_num(p, "PublicPort", 0));
    }
    json_free(pj);
    int on_bridge = strstr(c->nets ? c->nets : "", "\"bridge\"") != NULL;
    buf_printf(out, "},\"Gateway\":\"%s\",\"IPAddress\":\"%s\",\"IPPrefixLen\":%d,\"MacAddress\":\"\",\"Networks\":",
               on_bridge ? "127.17.0.1" : "", on_bridge ? c->ip : "", on_bridge ? 16 : 0);
    network_endpoints_json(c, out);
    buf_puts(out, "},\"LamparaPorts\":");
    json_quote(out, c->ports);
    buf_puts(out, "}");
}

// ------------------------------------------------------------------ streams

static void replay_log(struct container *c, int fd, int want_out, int want_err, int tail, int tty) {
    char lp[300];
    cdir(c, "log", lp, sizeof lp);
    size_t len = 0;
    char *log = read_all(lp, &len);
    if (!log) return;
    // Frames: count them for --tail.
    size_t pos = 0;
    int total = 0;
    while (pos + 8 <= len) {
        size_t n = (size_t)(unsigned char)log[pos + 4] << 24 | (size_t)(unsigned char)log[pos + 5] << 16 | (size_t)(unsigned char)log[pos + 6] << 8 | (unsigned char)log[pos + 7];
        pos += 8 + n;
        total++;
    }
    int skip = tail >= 0 && total > tail ? total - tail : 0;
    pos = 0;
    struct buf out = {0};
    while (pos + 8 <= len) {
        int stream = log[pos];
        size_t n = (size_t)(unsigned char)log[pos + 4] << 24 | (size_t)(unsigned char)log[pos + 5] << 16 | (size_t)(unsigned char)log[pos + 6] << 8 | (unsigned char)log[pos + 7];
        if (pos + 8 + n > len) break;
        if (skip > 0) skip--;
        else if ((stream == 1 && want_out) || (stream == 2 && want_err)) {
            if (tty) buf_add(&out, log + pos + 8, n);
            else buf_add(&out, log + pos, 8 + n);
        }
        pos += 8 + n;
    }
    if (out.len) write_full(fd, out.p, out.len);
    buf_free(&out);
    free(log);
}

struct stdin_job {
    struct container *c;
    int fd;
};

static void *forward_stdin(void *arg) {
    struct stdin_job *j = arg;
    struct container *c = j->c;
    char data[16384];
    ssize_t n;
    while ((n = read(j->fd, data, sizeof data)) > 0) {
        pthread_mutex_lock(&big_lock);
        while (!c->removing && c->in_fd < 0 && !c->exits && !c->running) pthread_cond_wait(&changed, &big_lock);
        int in = c->in_fd;
        pthread_mutex_unlock(&big_lock);
        if (in < 0 || write_full(in, data, (size_t)n) != 0) break;
    }
    pthread_mutex_lock(&big_lock);
    if (c->stdin_once && !c->tty && c->in_fd >= 0) {
        close(c->in_fd); // end of the client's input: the program reads end of file
        c->in_fd = -1;
    }
    pthread_mutex_unlock(&big_lock);
    free(j);
    return NULL;
}

// Blocks until the container (started or not yet) next exits, or is removed.
void container_attach(struct container *c, int fd, int want_stdin, int want_stdout, int want_stderr, int logs, int stream) {
    http_hijack(fd, !c->tty);
    if (logs) replay_log(c, fd, want_stdout, want_stderr, -1, c->tty);
    if (!stream) return;
    pthread_mutex_lock(&big_lock);
    struct attach a = {fd, want_stdout, want_stderr, !c->tty, c->attachers};
    c->attachers = &a;
    int exits = c->exits;
    if (want_stdin && (c->open_stdin || c->tty)) {
        struct stdin_job *j = malloc(sizeof *j);
        j->c = c;
        j->fd = fd;
        pthread_t t;
        pthread_create(&t, NULL, forward_stdin, j);
        pthread_detach(t);
    }
    while (c->exits == exits && !c->removing) pthread_cond_wait(&changed, &big_lock);
    for (struct attach **p = &c->attachers; *p; p = &(*p)->next) {
        if (*p == &a) {
            *p = a.next;
            break;
        }
    }
    pthread_mutex_unlock(&big_lock);
}

void container_logs(struct container *c, int fd, int want_out, int want_err, int follow, int tail, int timestamps) {
    (void)timestamps;
    char h[300];
    int n = snprintf(h, sizeof h, "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.%s-stream\r\nApi-Version: " API_VERSION "\r\nConnection: close\r\n\r\n",
                     c->tty ? "raw" : "multiplexed");
    write_full(fd, h, (size_t)n);
    replay_log(c, fd, want_out, want_err, tail, c->tty);
    if (!follow) return;
    pthread_mutex_lock(&big_lock);
    if (!c->running) {
        pthread_mutex_unlock(&big_lock);
        return;
    }
    struct attach a = {fd, want_out, want_err, !c->tty, c->attachers};
    c->attachers = &a;
    int exits = c->exits;
    while (c->exits == exits && !c->removing) pthread_cond_wait(&changed, &big_lock);
    for (struct attach **p = &c->attachers; *p; p = &(*p)->next) {
        if (*p == &a) {
            *p = a.next;
            break;
        }
    }
    pthread_mutex_unlock(&big_lock);
}

// Under big_lock. Returns the exit status, or -1 if the container was removed.
int container_wait(struct container *c, const char *condition) {
    int exits = c->exits;
    if (!strcmp(condition, "removed")) {
        while (!c->removing) pthread_cond_wait(&changed, &big_lock);
        return c->exit_code;
    }
    if (!strcmp(condition, "next-exit") || c->running || !c->started) {
        // not-running on a created container waits for its run, as Docker does with next-exit.
        if (!strcmp(condition, "not-running") && !c->running && c->started) return c->exit_code;
        while (c->exits == exits && !c->removing) pthread_cond_wait(&changed, &big_lock);
    }
    return c->exit_code;
}

void container_resize(struct container *c, int h, int w) {
    if (!c->tty || c->in_fd < 0 || h <= 0 || w <= 0) return;
    struct winsize ws = {(unsigned short)h, (unsigned short)w, 0, 0};
    ioctl(c->in_fd, TIOCSWINSZ, &ws);
}

// ------------------------------------------------------------------ exec

struct execi {
    char id[65];
    struct container *c;
    char **argv, **env;
    char workdir[512], user[128];
    int tty, attach_stdin, running, exit_code, started;
    int in_fd;
    pid_t pid;
    struct execi *next;
};
static struct execi *execs;

int exec_create(struct container *c, struct json *body, struct buf *out, char *err, size_t errn) {
    if (!c->running) {
        snprintf(err, errn, "container %s is not running", c->id);
        return 409;
    }
    struct execi *e = calloc(1, sizeof *e);
    random_hex(e->id, 64);
    e->c = c;
    e->argv = strv_from_json(json_get(body, "Cmd"));
    if (!e->argv[0]) {
        free(e->argv);
        free(e);
        snprintf(err, errn, "No exec command specified");
        return 400;
    }
    // The container's environment, then the exec's own.
    int en = 0, ecap = 0;
    char **env = NULL;
    for (int i = 0; c->env && c->env[i]; i++) add_env(&env, &en, &ecap, c->env[i]);
    struct json *be = json_get(body, "Env");
    for (int i = 0; i < json_len(be); i++) if (json_at(be, i)->str) add_env(&env, &en, &ecap, json_at(be, i)->str);
    e->env = env ? env : calloc(1, sizeof(char *));
    const char *wd = json_str(body, "WorkingDir");
    snprintf(e->workdir, sizeof e->workdir, "%s", wd && *wd ? wd : c->workdir);
    const char *user = json_str(body, "User");
    snprintf(e->user, sizeof e->user, "%s", user && *user ? user : c->user);
    e->tty = json_bool(body, "Tty", 0);
    e->attach_stdin = json_bool(body, "AttachStdin", 0);
    e->in_fd = -1;
    e->next = execs;
    execs = e;
    buf_printf(out, "{\"Id\":\"%s\"}", e->id);
    return 201;
}

static struct execi *exec_find(const char *id) {
    for (struct execi *e = execs; e; e = e->next) {
        if (!strcmp(e->id, id)) return e;
    }
    return NULL;
}

void exec_start(const char *id, int fd, struct json *body) {
    pthread_mutex_lock(&big_lock);
    struct execi *e = exec_find(id);
    if (!e) {
        pthread_mutex_unlock(&big_lock);
        http_error(fd, 404, "No such exec instance: %s", id);
        return;
    }
    if (e->started) {
        pthread_mutex_unlock(&big_lock);
        http_error(fd, 409, "exec %s has already been started", id);
        return;
    }
    e->started = 1;
    int detach = json_bool(body, "Detach", 0);
    int tty = json_bool(body, "Tty", e->tty);
    int in, out, err;
    char msg[600];
    pid_t pid = container_launch(e->c, e->argv, e->env, e->workdir, e->user, tty, &in, &out, &err, msg, sizeof msg);
    if (pid < 0) {
        pthread_mutex_unlock(&big_lock);
        http_error(fd, 500, "%s", msg);
        return;
    }
    e->pid = pid;
    e->running = 1;
    e->in_fd = in;
    pthread_mutex_unlock(&big_lock);
    if (detach) {
        http_reply(fd, 200, "application/json", "", 0);
        close(out);
        if (err >= 0) close(err);
        int st;
        waitpid(pid, &st, 0);
        pthread_mutex_lock(&big_lock);
        e->running = 0;
        e->exit_code = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        close(in);
        e->in_fd = -1;
        pthread_mutex_unlock(&big_lock);
        return;
    }
    http_hijack(fd, !tty);
    if (e->attach_stdin) {
        // The client's input goes to the program until either ends.
        struct stdin_job *j = malloc(sizeof *j);
        struct container *shim = calloc(1, sizeof *shim); // the exec's own stdin, not the container's
        shim->in_fd = in;
        shim->running = 1;
        shim->tty = tty;
        shim->stdin_once = 1;
        j->c = shim;
        j->fd = fd;
        pthread_t t;
        pthread_create(&t, NULL, forward_stdin, j);
        pthread_detach(t);
    } else if (!tty) {
        close(in);
    }
    char data[65536];
    int outs[2] = {out, err};
    while (outs[0] >= 0 || outs[1] >= 0) {
        struct pollfd p[2] = {{outs[0], POLLIN, 0}, {outs[1], POLLIN, 0}};
        if (poll(p, 2, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 2; i++) {
            if (outs[i] < 0 || !(p[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            ssize_t n = read(outs[i], data, sizeof data);
            if (n <= 0) {
                close(outs[i]);
                outs[i] = -1;
                continue;
            }
            if (tty) write_full(fd, data, (size_t)n);
            else {
                struct buf f = {0};
                frame(&f, i ? 2 : 1, data, (size_t)n);
                write_full(fd, f.p, f.len);
                buf_free(&f);
            }
        }
    }
    int st = 0;
    waitpid(pid, &st, 0);
    pthread_mutex_lock(&big_lock);
    e->running = 0;
    e->exit_code = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
    pthread_mutex_unlock(&big_lock);
    shutdown(fd, SHUT_RDWR);
}

void exec_inspect(const char *id, struct buf *out, int *found) {
    pthread_mutex_lock(&big_lock);
    struct execi *e = exec_find(id);
    *found = e != NULL;
    if (e) {
        buf_printf(out, "{\"ID\":\"%s\",\"Running\":%s,\"ExitCode\":%d,\"Pid\":%d,\"ContainerID\":\"%s\",\"OpenStdin\":%s,"
                        "\"ProcessConfig\":{\"tty\":%s,\"entrypoint\":",
                   e->id, e->running ? "true" : "false", e->running ? 0 : e->exit_code, e->pid, e->c->id,
                   e->attach_stdin ? "true" : "false", e->tty ? "true" : "false");
        json_quote(out, e->argv[0]);
        buf_puts(out, ",\"arguments\":");
        strv_json(out, e->argv + 1);
        buf_puts(out, "}}");
    }
    pthread_mutex_unlock(&big_lock);
}

void exec_resize(const char *id, int h, int w) {
    pthread_mutex_lock(&big_lock);
    struct execi *e = exec_find(id);
    if (e && e->tty && e->in_fd >= 0 && h > 0 && w > 0) {
        struct winsize ws = {(unsigned short)h, (unsigned short)w, 0, 0};
        ioctl(e->in_fd, TIOCSWINSZ, &ws);
    }
    pthread_mutex_unlock(&big_lock);
}
