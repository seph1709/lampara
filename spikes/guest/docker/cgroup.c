// The memory controller, kept by the engine (ADR-0023). Android gives apps no cgroups, so the
// kernel cannot limit a container's memory. The engine does what the kernel's memory controller
// does: every 250 ms it measures each running container's memory (the resident pages of its
// processes), and a container over its limit (`docker run --memory`) is killed as the kernel's
// OOM killer would: SIGKILL to every process, exit code 137, State.OOMKilled, an "oom" event.
//
// It writes the cgroup v2 files that show it, read at /sys/fs/cgroup through the runtime
// (LAMPARA_CGROUP):
//   - each container's own cgroup, in its root at /.lampara-cgroup (a container sees its cgroup
//     as its root, as with a cgroup namespace): memory.max, memory.current, memory.peak,
//     memory.events, memory.stat, cgroup.procs, cgroup.controllers;
//   - the system's view at /run/lampara-cgroup: the root (cgroup.controllers) and each running
//     container under system.slice/docker-<id>.scope, as Docker lays them out with systemd.
// Only `memory` is listed as a controller: CPU and pid limits are accepted and not enforced.
// Between two measurements a container can briefly go over its limit, which the kernel would
// not allow; it is killed at the next one.

#include "engine.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define SYSTEM_VIEW "/run/lampara-cgroup"
#define PERIOD_MS 250

static void put(const char *dir, const char *name, const char *text) {
    char path[600], tmp[620];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    // Unchanged: not written again (most files, most of the time).
    char old[512];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        ssize_t n = read(fd, old, sizeof old - 1);
        close(fd);
        if (n >= 0) {
            old[n] = 0;
            if (!strcmp(old, text)) return;
        }
    }
    // Readers never see half a file: written beside it, then renamed over it.
    snprintf(tmp, sizeof tmp, "%s/.%s.new", dir, name);
    fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    if (write_full(fd, text, strlen(text)) == 0) {
        close(fd);
        rename(tmp, path);
    } else {
        close(fd);
        unlink(tmp);
    }
}

// One process from /proc/<pid>/stat: its session and resident pages.
static int proc_session_rss(int pid, int *session, long *rss) {
    char path[64], text[1024];
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, text, sizeof text - 1);
    close(fd);
    if (n <= 0) return -1;
    text[n] = 0;
    char *p = strrchr(text, ')');  // the name may hold spaces and parentheses
    if (!p) return -1;
    // After ") ": state(3) ppid(4) pgrp(5) session(6) ... rss(24).
    int field = 2;
    char *tok = p + 1;
    long vals[25] = {0};
    while (*tok && field < 24) {
        while (*tok == ' ') tok++;
        field++;
        vals[field] = strtol(tok, &tok, 10);
        while (*tok && *tok != ' ') tok++;
    }
    if (field < 24) return -1;
    *session = (int)vals[6];
    *rss = vals[24];
    return 0;
}

struct sample {
    int pids[512];
    int n;
    long long mem;
};

// The container's processes (its session) and their memory. `procs`: pid, session, rss of
// every process, read once per round for all containers.
static void measure(const struct container *c, const int *pid, const int *session, const long *rss, int np, long page, struct sample *s) {
    s->n = 0;
    s->mem = 0;
    for (int i = 0; i < np; i++) {
        if (pid[i] != c->pid && session[i] != c->pid) continue;
        if (s->n < 512) s->pids[s->n++] = pid[i];
        s->mem += (long long)rss[i] * page;
    }
}

void cgroup_dir(const struct container *c, char *out, size_t n) {
    snprintf(out, n, DATA "/containers/%s/rootfs/.lampara-cgroup", c->id);
}

long long container_memory_limit(const struct container *c) {
    struct json *hc = c->config ? json_get(c->config, "HostConfig") : NULL;
    double m = hc ? json_num(hc, "Memory", 0) : 0;
    return m > 0 ? (long long)m : 0;
}

static void write_files(const char *dir, const struct container *c, const struct sample *s, long long limit) {
    char t[256];
    put(dir, "cgroup.controllers", "memory\n");
    put(dir, "cgroup.type", "domain\n");
    if (limit > 0) snprintf(t, sizeof t, "%lld\n", limit);
    else snprintf(t, sizeof t, "max\n");
    put(dir, "memory.max", t);
    snprintf(t, sizeof t, "%lld\n", s->mem);
    put(dir, "memory.current", t);
    snprintf(t, sizeof t, "%lld\n", c->mem_peak > s->mem ? c->mem_peak : s->mem);
    put(dir, "memory.peak", t);
    snprintf(t, sizeof t, "low 0\nhigh 0\nmax %d\noom %d\noom_kill %d\noom_group_kill 0\n", c->oom_kills, c->oom_kills, c->oom_kills);
    put(dir, "memory.events", t);
    snprintf(t, sizeof t, "anon %lld\nfile 0\nkernel 0\nsock 0\nshmem 0\n", s->mem);
    put(dir, "memory.stat", t);
    struct buf b = {0};
    for (int i = 0; i < s->n; i++) buf_printf(&b, "%d\n", s->pids[i]);
    put(dir, "cgroup.procs", b.p ? b.p : "");
    buf_free(&b);
    snprintf(t, sizeof t, "%d\n", s->n);
    put(dir, "pids.current", t);
}

static void remove_dir(const char *dir) {
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *e;
    char p[700];
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.' && (!e->d_name[1] || (e->d_name[1] == '.' && !e->d_name[2]))) continue;
        snprintf(p, sizeof p, "%s/%s", dir, e->d_name);
        unlink(p);
    }
    closedir(d);
    rmdir(dir);
}

static void kill_out_of_memory(struct container *c, const struct sample *s, long long limit) {
    for (int i = 0; i < s->n; i++) kill(s->pids[i], SIGKILL);
    c->oom_killed = 1;
    c->oom_kills++;
    log_engine("%s: out of memory (%lld bytes used, limit %lld): killed", c->name, s->mem, limit);
    event_container(c, "oom", NULL);
}

static void *watch(void *arg) {
    (void)arg;
    static int pid[4096], session[4096];
    static long rss[4096];
    long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) page = 4096;
    for (;;) {
        // Every process once per round.
        int np = 0;
        DIR *d = opendir("/proc");
        struct dirent *e;
        while (d && (e = readdir(d)) && np < 4096) {
            int p = atoi(e->d_name);
            if (p > 0 && proc_session_rss(p, &session[np], &rss[np]) == 0) pid[np++] = p;
        }
        if (d) closedir(d);

        pthread_mutex_lock(&big_lock);
        for (struct container *c = containers_head(); c; c = c->next) {
            char scope[300], own[300];
            snprintf(scope, sizeof scope, SYSTEM_VIEW "/system.slice/docker-%s.scope", c->id);
            if (!c->running || c->removing) {
                remove_dir(scope);
                continue;
            }
            static struct sample s;
            measure(c, pid, session, rss, np, page, &s);
            long long limit = container_memory_limit(c);
            if (s.mem > c->mem_peak) c->mem_peak = s.mem;
            if (limit > 0 && s.mem > limit && !c->oom_killed_now) {
                kill_out_of_memory(c, &s, limit);
                c->oom_killed_now = 1;  // once per run: its processes are going
            }
            cgroup_dir(c, own, sizeof own);
            mkdirs(own);
            write_files(own, c, &s, limit);
            mkdirs(scope);
            write_files(scope, c, &s, limit);
        }
        pthread_mutex_unlock(&big_lock);

        struct timespec ts = {0, PERIOD_MS * 1000000L};
        while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {}
    }
    return NULL;
}

// Before a container's first process: its cgroup holds its limit already (Java and Node read
// it at their start).
void cgroup_prepare(struct container *c) {
    char own[300];
    cgroup_dir(c, own, sizeof own);
    mkdirs(own);
    static struct sample none;
    write_files(own, c, &none, container_memory_limit(c));
}

void cgroup_start(void) {
    remove_dir(SYSTEM_VIEW "/system.slice");  // scopes of an earlier run
    mkdirs(SYSTEM_VIEW "/system.slice");
    put(SYSTEM_VIEW, "cgroup.controllers", "memory\n");
    put(SYSTEM_VIEW, "cgroup.subtree_control", "memory\n");
    put(SYSTEM_VIEW, "cgroup.type", "domain\n");
    put(SYSTEM_VIEW "/system.slice", "cgroup.controllers", "memory\n");
    pthread_t t;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    if (pthread_create(&t, &at, watch, NULL) != 0) log_engine("cannot start the memory controller");
    pthread_attr_destroy(&at);
}

// The engine stops: no controller keeps the system's view.
void cgroup_stop(void) {
    remove_dir(SYSTEM_VIEW "/system.slice");
    unlink(SYSTEM_VIEW "/cgroup.controllers");
    unlink(SYSTEM_VIEW "/cgroup.subtree_control");
    unlink(SYSTEM_VIEW "/cgroup.type");
    rmdir(SYSTEM_VIEW);
}
