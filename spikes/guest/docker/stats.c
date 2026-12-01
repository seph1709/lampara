// A container's processes (its first program's session: launch() starts it with setsid), for
// `top`, `stats`, `pause`.
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <poll.h>
#include <sys/socket.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

struct proc {
    int pid, ppid, uid;
    long long utime, stime, start;  // clock ticks
    long rss_pages;
    char tty[16], state;
    char cmd[512];
};

static int read_proc(int pid, struct proc *p) {
    char path[64], text[1024];
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    FILE *f = fopen(path, "re");
    if (!f) return -1;
    size_t n = fread(text, 1, sizeof text - 1, f);
    fclose(f);
    text[n] = 0;
    char *close_paren = strrchr(text, ')');
    if (!close_paren) return -1;
    int session = 0, tty_nr = 0;
    long long fields[20] = {0};
    // After "pid (comm) ": state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt
    // cmajflt utime stime cutime cstime priority nice threads itrealvalue starttime
    char state = 0;
    if (sscanf(close_paren + 2, "%c %d %*d %d %d %*d %*u %*u %*u %*u %*u %lld %lld %*d %*d %*d %*d %*d %*d %lld", &state, &p->ppid,
               &session, &tty_nr, &fields[0], &fields[1], &fields[2]) < 7)
        return -1;
    p->pid = pid;
    p->state = state;
    p->utime = fields[0];
    p->stime = fields[1];
    p->start = fields[2];
    if (tty_nr) snprintf(p->tty, sizeof p->tty, "pts/%d", (tty_nr & 0xff) | ((tty_nr >> 12) & 0xfff00));
    else snprintf(p->tty, sizeof p->tty, "?");
    snprintf(path, sizeof path, "/proc/%d/statm", pid);
    f = fopen(path, "re");
    p->rss_pages = 0;
    if (f) {
        long size;
        if (fscanf(f, "%ld %ld", &size, &p->rss_pages) != 2) p->rss_pages = 0;
        fclose(f);
    }
    snprintf(path, sizeof path, "/proc/%d/cmdline", pid);
    f = fopen(path, "re");
    p->cmd[0] = 0;
    if (f) {
        size_t k = fread(p->cmd, 1, sizeof p->cmd - 1, f);
        fclose(f);
        for (size_t i = 0; i + 1 < k; i++) if (!p->cmd[i]) p->cmd[i] = ' ';
        p->cmd[k] = 0;
    }
    if (!p->cmd[0]) {
        char *open_paren = strchr(text, '(');
        snprintf(p->cmd, sizeof p->cmd, "[%.*s]", open_paren ? (int)(close_paren - open_paren - 1) : 0, open_paren ? open_paren + 1 : "");
    }
    snprintf(path, sizeof path, "/proc/%d/status", pid);
    f = fopen(path, "re");
    p->uid = 0;
    char line[256];
    while (f && fgets(line, sizeof line, f)) {
        if (!strncmp(line, "Uid:", 4)) {
            p->uid = atoi(line + 4);
            break;
        }
    }
    if (f) fclose(f);
    return session;
}

// The container's processes (at most `max`). Under big_lock (c->pid stable).
static int container_procs(struct container *c, struct proc *out, int max) {
    if (!c->running) return 0;
    DIR *d = opendir("/proc");
    struct dirent *e;
    int n = 0;
    while (d && (e = readdir(d)) && n < max) {
        int pid = atoi(e->d_name);
        if (pid <= 0) continue;
        int session = read_proc(pid, &out[n]);
        if (session == c->pid || pid == c->pid) n++;
    }
    if (d) closedir(d);
    return n;
}

void container_top(struct container *c, struct buf *out) {
    static struct proc procs[512];
    int n = container_procs(c, procs, 512);
    long hz = sysconf(_SC_CLK_TCK);
    buf_puts(out, "{\"Titles\":[\"UID\",\"PID\",\"PPID\",\"C\",\"STIME\",\"TTY\",\"TIME\",\"CMD\"],\"Processes\":[");
    for (int i = 0; i < n; i++) {
        struct proc *p = &procs[i];
        long long secs = (p->utime + p->stime) / (hz > 0 ? hz : 100);
        char t[32], uid[16];
        snprintf(t, sizeof t, "%02lld:%02lld:%02lld", secs / 3600, secs / 60 % 60, secs % 60);
        snprintf(uid, sizeof uid, "%d", p->uid);
        buf_printf(out, "%s[\"%s\",\"%d\",\"%d\",\"0\",\"-\",\"%s\",\"%s\",", i ? "," : "", p->uid == 0 ? "root" : uid, p->pid, p->ppid, p->tty, t);
        json_quote(out, p->cmd);
        buf_puts(out, "]");
    }
    buf_puts(out, "]}");
}

static long long mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static long long mem_total(void) {
    FILE *f = fopen("/proc/meminfo", "re");
    char line[256];
    long long kb = 0;
    while (f && fgets(line, sizeof line, f)) {
        if (!strncmp(line, "MemTotal:", 9)) {
            kb = atoll(line + 9);
            break;
        }
    }
    if (f) fclose(f);
    return kb * 1024;
}

struct sample {
    long long cpu_ns, user_ns, kernel_ns, sys_ns, mem;
    int pids;
    time_t when;
};

static void take_sample(struct container *c, struct sample *s) {
    static struct proc procs[512];
    pthread_mutex_lock(&big_lock);
    int n = container_procs(c, procs, 512);
    pthread_mutex_unlock(&big_lock);
    long hz = sysconf(_SC_CLK_TCK);
    long page = sysconf(_SC_PAGESIZE);
    if (hz <= 0) hz = 100;
    memset(s, 0, sizeof *s);
    for (int i = 0; i < n; i++) {
        s->user_ns += procs[i].utime * (1000000000LL / hz);
        s->kernel_ns += procs[i].stime * (1000000000LL / hz);
        s->mem += procs[i].rss_pages * page;
    }
    s->cpu_ns = s->user_ns + s->kernel_ns;
    s->pids = n;
    // The system's usage as the CLI computes CPU%: wall time on every CPU, so the percentage
    // is the container's CPU time over wall time (100% per busy CPU), with no /proc/stat
    // (closed to apps on recent Android).
    s->sys_ns = mono_ns() * sysconf(_SC_NPROCESSORS_ONLN);
    s->when = time(NULL);
}

static void cpu_json(struct buf *b, const struct sample *s) {
    buf_printf(b, "{\"cpu_usage\":{\"total_usage\":%lld,\"usage_in_kernelmode\":%lld,\"usage_in_usermode\":%lld},\"system_cpu_usage\":%lld,"
                  "\"online_cpus\":%ld,\"throttling_data\":{\"periods\":0,\"throttled_periods\":0,\"throttled_time\":0}}",
               s->cpu_ns, s->kernel_ns, s->user_ns, s->sys_ns, sysconf(_SC_NPROCESSORS_ONLN));
}

static void stats_json(struct container *c, const struct sample *now, const struct sample *pre, struct buf *b) {
    char read[64], preread[64];
    iso_time(now->when, read, sizeof read);
    iso_time(pre->when, preread, sizeof preread);
    buf_printf(b, "{\"read\":\"%s\",\"preread\":\"%s\",\"pids_stats\":{\"current\":%d},\"blkio_stats\":{},\"num_procs\":0,\"storage_stats\":{},\"cpu_stats\":",
               read, pre->when ? preread : "0001-01-01T00:00:00Z", now->pids);
    cpu_json(b, now);
    buf_puts(b, ",\"precpu_stats\":");
    cpu_json(b, pre);
    buf_printf(b, ",\"memory_stats\":{\"usage\":%lld,\"stats\":{},\"limit\":%lld},\"name\":\"/%s\",\"id\":\"%s\",\"networks\":{\"eth0\":{\"rx_bytes\":0,"
                  "\"rx_packets\":0,\"rx_errors\":0,\"rx_dropped\":0,\"tx_bytes\":0,\"tx_packets\":0,\"tx_errors\":0,\"tx_dropped\":0}}}\n",
               now->mem, mem_total(), c->name, c->id);
}

// The client closed its end (it reads end of file or fails).
int client_gone(int fd) {
    struct pollfd p = {fd, POLLIN, 0};
    char c;
    return poll(&p, 1, 0) > 0 && ((p.revents & (POLLHUP | POLLERR)) || recv(fd, &c, 1, MSG_PEEK | MSG_DONTWAIT) == 0);
}

void container_stats(struct container *c, int fd, int stream, int one_shot) {
    struct sample pre = {0}, now;
    if (!one_shot) {
        take_sample(c, &pre);
        if (!stream) sleep(1);
    }
    http_stream_begin(fd, "application/json");
    for (;;) {
        take_sample(c, &now);
        struct buf b = {0};
        stats_json(c, &now, &pre, &b);
        http_chunk(fd, b.p, b.len);
        buf_free(&b);
        if (!stream) break;
        pre = now;
        sleep(1);
        pthread_mutex_lock(&big_lock);
        int live = !c->removing;
        pthread_mutex_unlock(&big_lock);
        if (!live) break;
        if (client_gone(fd)) break;
    }
    http_stream_end(fd);
}

// Pause (SIGSTOP) or resume (SIGCONT) every process of the container. Under big_lock.
int container_pause(struct container *c, int pause, char *err, size_t errn) {
    if (!c->running) {
        snprintf(err, errn, "Container %s is not running", c->id);
        return 409;
    }
    if (pause == c->frozen) {
        snprintf(err, errn, pause ? "Container %s is already paused" : "Container %s is not paused", c->id);
        return 409;
    }
    static struct proc procs[512];
    int n = container_procs(c, procs, 512);
    for (int i = 0; i < n; i++) kill(procs[i].pid, pause ? SIGSTOP : SIGCONT);
    kill(-c->pid, pause ? SIGSTOP : SIGCONT);
    c->frozen = pause;
    event_container(c, pause ? "pause" : "unpause", NULL);
    return 204;
}
