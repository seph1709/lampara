// The events stream (GET /events): what happened to containers, images, volumes and
// networks, as Docker's JSON messages. The last events are kept for `since`.
#define _GNU_SOURCE
#include "engine.h"

#include <poll.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#define KEEP 512

struct event {
    long long nano;
    char type[16];
    char action[64];
    char id[300];
    char *text;  // the JSON message
    char *attrs; // the Actor's attributes as JSON (for filters)
};

static struct event ring[KEEP];
static long long seq;  // events emitted so far
static pthread_mutex_t ev_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t ev_new = PTHREAD_COND_INITIALIZER;

static long long now_nano(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

// attrs: a JSON object's members without braces ("\"name\":\"x\",...") or "". from: a
// container's image (or NULL).
void event_emit(const char *type, const char *action, const char *id, const char *from, const char *attrs) {
    long long t = now_nano();
    struct buf b = {0};
    buf_puts(&b, "{");
    if (!strcmp(type, "container") || !strcmp(type, "image")) {
        buf_puts(&b, "\"status\":");
        json_quote(&b, action);
        buf_puts(&b, ",\"id\":");
        json_quote(&b, id);
        buf_puts(&b, ",");
        if (from) {
            buf_puts(&b, "\"from\":");
            json_quote(&b, from);
            buf_puts(&b, ",");
        }
    }
    buf_puts(&b, "\"Type\":");
    json_quote(&b, type);
    buf_puts(&b, ",\"Action\":");
    json_quote(&b, action);
    buf_puts(&b, ",\"Actor\":{\"ID\":");
    json_quote(&b, id);
    buf_printf(&b, ",\"Attributes\":{%s}},\"scope\":\"local\",\"time\":%lld,\"timeNano\":%lld}\n", attrs ? attrs : "", t / 1000000000LL, t);
    pthread_mutex_lock(&ev_lock);
    struct event *e = &ring[seq % KEEP];
    free(e->text);
    free(e->attrs);
    e->nano = t;
    snprintf(e->type, sizeof e->type, "%s", type);
    snprintf(e->action, sizeof e->action, "%s", action);
    snprintf(e->id, sizeof e->id, "%s", id);
    e->text = b.p;
    struct buf a = {0};
    buf_printf(&a, "{%s}", attrs ? attrs : "");
    e->attrs = a.p;
    seq++;
    pthread_cond_broadcast(&ev_new);
    pthread_mutex_unlock(&ev_lock);
}

// A container's attributes: image, name, its labels (and `extra`, members or "").
void event_container(struct container *c, const char *action, const char *extra) {
    struct buf a = {0};
    buf_puts(&a, "\"image\":");
    json_quote(&a, c->image);
    buf_puts(&a, ",\"name\":");
    json_quote(&a, c->name);
    struct json *labels = json_get(c->config, "Labels");
    for (struct json *l = labels ? labels->child : NULL; l; l = l->next) {
        if (!l->key || l->type != J_STR) continue;
        buf_puts(&a, ",");
        json_quote(&a, l->key);
        buf_puts(&a, ":");
        json_quote(&a, l->str);
    }
    if (extra && *extra) buf_printf(&a, ",%s", extra);
    event_emit("container", action, c->id, c->image, a.p);
    buf_free(&a);
}

static long long parse_time(const char *s) {
    if (!s || !*s) return 0;
    if (strchr(s, '-') && strchr(s, 'T')) return (long long)iso_to_epoch(s) * 1000000000LL;
    double v = atof(s);  // seconds, maybe with a fraction
    return (long long)(v * 1e9);
}

static int event_matches(const struct event *e, const struct json *f) {
    if (!f) return 1;
    if (!filter_match(f, "type", e->type)) return 0;
    if (!filter_match(f, "event", e->action)) {
        // "health_status" matches "health_status: healthy".
        const char *v[16];
        int n = filter_values(f, "event", v, 16), hit = 0;
        for (int i = 0; i < n; i++) hit |= !strncmp(e->action, v[i], strlen(v[i]));
        if (!hit) return 0;
    }
    struct json *attrs = json_parse(e->attrs);
    int ok = labels_match(f, attrs);
    const char *keys[] = {"container", "image", "volume", "network"};
    for (int k = 0; ok && k < 4; k++) {
        const char *v[16];
        int n = filter_values(f, keys[k], v, 16);
        if (!n) continue;
        if (strcmp(e->type, keys[k]) && !(k == 1 && !strcmp(e->type, "container"))) {
            ok = 0;
            break;
        }
        int hit = 0;
        const char *name = json_str(attrs, k == 1 ? "image" : "name");
        for (int i = 0; i < n; i++) hit |= !strncmp(e->id, v[i], strlen(v[i])) || (name && !strcmp(name, v[i]));
        ok = hit;
    }
    json_free(attrs);
    return ok;
}

// Streams events to the client until it leaves (or `until` passes).
void events_stream(int fd, const char *since_s, const char *until_s, const struct json *filters) {
    long long since = parse_time(since_s), until = parse_time(until_s);
    http_stream_begin(fd, "application/json");
    pthread_mutex_lock(&ev_lock);
    long long next = seq;
    if (since) {
        long long first = seq > KEEP ? seq - KEEP : 0;
        for (next = first; next < seq && ring[next % KEEP].nano < since; next++) {}
    }
    for (;;) {
        while (next < seq) {
            struct event *e = &ring[next % KEEP];
            next++;
            if (until && e->nano > until) goto out;
            if (!event_matches(e, filters)) continue;
            char *text = strdup(e->text);
            pthread_mutex_unlock(&ev_lock);
            http_chunk(fd, text, strlen(text));
            free(text);
            pthread_mutex_lock(&ev_lock);
        }
        if (until && now_nano() > until) break;
        struct timespec wake;
        clock_gettime(CLOCK_REALTIME, &wake);
        wake.tv_sec += 1;
        pthread_cond_timedwait(&ev_new, &ev_lock, &wake);
        // The client left: its socket reads end of file (or fails).
        pthread_mutex_unlock(&ev_lock);
        struct pollfd p = {fd, POLLIN, 0};
        char c;
        int gone = poll(&p, 1, 0) > 0 && (p.revents & (POLLHUP | POLLERR) || recv(fd, &c, 1, MSG_PEEK | MSG_DONTWAIT) == 0);
        pthread_mutex_lock(&ev_lock);
        if (gone) break;
    }
out:
    pthread_mutex_unlock(&ev_lock);
    http_stream_end(fd);
}
