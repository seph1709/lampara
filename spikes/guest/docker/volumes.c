// Volumes: DATA/volumes/<name>/{_data/, meta.json}. A container sees a volume's _data at its
// path through the runtime's mounts (LAMPARA_BINDS, ADR-0023).
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

static pthread_mutex_t vol_lock = PTHREAD_MUTEX_INITIALIZER;

int volume_name_ok(const char *n) {
    size_t l = strlen(n);
    if (l < 2 || l > 200) return 0;
    if (!((n[0] >= 'a' && n[0] <= 'z') || (n[0] >= 'A' && n[0] <= 'Z') || (n[0] >= '0' && n[0] <= '9'))) return 0;
    return strspn(n, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-") == l;
}

void volume_path(const char *name, char *out, size_t n) {
    snprintf(out, n, DATA "/volumes/%s/_data", name);
}

static void meta_path(const char *name, char *out, size_t n) {
    snprintf(out, n, DATA "/volumes/%s/meta.json", name);
}

int volume_exists(const char *name) {
    char p[400];
    meta_path(name, p, sizeof p);
    return volume_name_ok(name) && file_exists(p);
}

// 1 when the volume's directory holds nothing.
int volume_empty(const char *name) {
    char p[400];
    volume_path(name, p, sizeof p);
    DIR *d = opendir(p);
    if (!d) return 1;
    struct dirent *e;
    int empty = 1;
    while ((e = readdir(d))) {
        if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..")) {
            empty = 0;
            break;
        }
    }
    closedir(d);
    return empty;
}

// Creates the volume unless it exists. 1 when created, 0 when it existed, -1 on error.
int volume_ensure(const char *name, const struct json *labels, const struct json *options, int anonymous) {
    if (!volume_name_ok(name)) return -1;
    pthread_mutex_lock(&vol_lock);
    if (volume_exists(name)) {
        pthread_mutex_unlock(&vol_lock);
        return 0;
    }
    char p[400];
    volume_path(name, p, sizeof p);
    mkdirs(p);
    chmod(p, 0755);
    struct buf b = {0};
    char now[64];
    iso_time(time(NULL), now, sizeof now);
    buf_puts(&b, "{\"Name\":");
    json_quote(&b, name);
    buf_puts(&b, ",\"CreatedAt\":");
    json_quote(&b, now);
    buf_puts(&b, ",\"Labels\":");
    if (labels && labels->type == J_OBJ) json_write(&b, labels);
    else if (anonymous) buf_puts(&b, "{\"com.docker.volume.anonymous\":\"\"}");
    else buf_puts(&b, "{}");
    buf_puts(&b, ",\"Options\":");
    if (options && options->type == J_OBJ) json_write(&b, options);
    else buf_puts(&b, "{}");
    buf_printf(&b, ",\"Anonymous\":%d}\n", anonymous);
    meta_path(name, p, sizeof p);
    int ok = write_all_file(p, b.p, b.len) == 0;
    buf_free(&b);
    pthread_mutex_unlock(&vol_lock);
    if (ok) {
        log_engine("volume %s created", name);
        event_emit("volume", "create", name, NULL, "\"driver\":\"local\"");
    }
    return ok ? 1 : -1;
}

static struct json *volume_meta(const char *name) {
    char p[400];
    meta_path(name, p, sizeof p);
    char *text = read_all(p, NULL);
    struct json *j = json_parse(text);
    free(text);
    return j;
}

int volume_anonymous(const char *name) {
    struct json *m = volume_meta(name);
    int a = (int)json_num(m, "Anonymous", 0);
    json_free(m);
    return a;
}

static double dir_size(const char *path) {
    const char *argv[] = {BUSYBOX, "du", "-sk", path, NULL};
    struct buf out = {0};
    double kb = 0;
    if (run_capture(argv, &out) == 0 && out.p) kb = atof(out.p);
    buf_free(&out);
    return kb * 1024;
}

void volume_json(const char *name, int with_usage, struct buf *out) {
    struct json *m = volume_meta(name);
    char mp[400];
    volume_path(name, mp, sizeof mp);
    buf_puts(out, "{\"Name\":");
    json_quote(out, name);
    buf_puts(out, ",\"Driver\":\"local\",\"Mountpoint\":");
    json_quote(out, mp);
    buf_puts(out, ",\"CreatedAt\":");
    json_quote(out, json_str(m, "CreatedAt") ? json_str(m, "CreatedAt") : "");
    buf_puts(out, ",\"Labels\":");
    struct json *l = json_get(m, "Labels");
    if (l) json_write(out, l);
    else buf_puts(out, "{}");
    buf_puts(out, ",\"Scope\":\"local\",\"Options\":");
    struct json *o = json_get(m, "Options");
    if (o && o->child) json_write(out, o);
    else buf_puts(out, "null");
    if (with_usage) buf_printf(out, ",\"UsageData\":{\"Size\":%.0f,\"RefCount\":%d}", dir_size(mp), volume_users(name));
    buf_puts(out, "}");
    json_free(m);
}

static int volume_matches(const char *name, const struct json *f) {
    if (!f) return 1;
    const char *v[32];
    int n = filter_values(f, "name", v, 32), hit = !n;
    for (int i = 0; i < n; i++) hit |= strstr(name, v[i]) != NULL;
    if (!hit) return 0;
    if (!filter_match(f, "driver", "local")) return 0;
    n = filter_values(f, "dangling", v, 32);
    if (n) {
        int dangling = !volume_users(name), want = !strcmp(v[0], "true") || !strcmp(v[0], "1");
        if (dangling != want) return 0;
    }
    struct json *m = volume_meta(name);
    int ok = labels_match(f, json_get(m, "Labels"));
    json_free(m);
    return ok;
}

// Names of every volume (at most `max`).
static int volume_names(char (*names)[256], int max) {
    DIR *d = opendir(DATA "/volumes");
    struct dirent *e;
    int n = 0;
    while (d && (e = readdir(d)) && n < max) {
        if (e->d_name[0] != '.' && volume_exists(e->d_name)) snprintf(names[n++], 256, "%s", e->d_name);
    }
    if (d) closedir(d);
    return n;
}

void volume_list(const struct json *filters, struct buf *out) {
    static char names[1024][256];
    pthread_mutex_lock(&vol_lock);
    int n = volume_names(names, 1024);
    pthread_mutex_unlock(&vol_lock);
    buf_puts(out, "{\"Volumes\":[");
    int k = 0;
    for (int i = 0; i < n; i++) {
        if (!volume_matches(names[i], filters)) continue;
        if (k++) buf_puts(out, ",");
        volume_json(names[i], 0, out);
    }
    buf_puts(out, "],\"Warnings\":[]}");
}

// For /system/df: every volume with its size and users.
void volume_usage(struct buf *out) {
    static char names[1024][256];
    pthread_mutex_lock(&vol_lock);
    int n = volume_names(names, 1024);
    pthread_mutex_unlock(&vol_lock);
    buf_puts(out, "[");
    for (int i = 0; i < n; i++) {
        if (i) buf_puts(out, ",");
        volume_json(names[i], 1, out);
    }
    buf_puts(out, "]");
}

int volume_remove(const char *name, int force, char *err, size_t errn) {
    if (!volume_exists(name)) {
        snprintf(err, errn, "get %s: no such volume", name);
        return 404;
    }
    if (volume_users(name) && !force) {
        snprintf(err, errn, "remove %s: volume is in use - [%s]", name, "a container uses it");
        return 409;
    }
    char dir[400];
    snprintf(dir, sizeof dir, DATA "/volumes/%s", name);
    pthread_mutex_lock(&vol_lock);
    remove_tree(dir);
    pthread_mutex_unlock(&vol_lock);
    log_engine("volume %s removed", name);
    event_emit("volume", "destroy", name, NULL, "\"driver\":\"local\"");
    return 204;
}

// Unused volumes: anonymous ones only, unless the filter "all" is true (API 1.42 and later).
void volume_prune(const struct json *filters, struct buf *out) {
    static char names[1024][256];
    pthread_mutex_lock(&vol_lock);
    int n = volume_names(names, 1024);
    pthread_mutex_unlock(&vol_lock);
    const char *v[4];
    int all = filter_values(filters, "all", v, 4) && (!strcmp(v[0], "true") || !strcmp(v[0], "1"));
    buf_puts(out, "{\"VolumesDeleted\":[");
    double reclaimed = 0;
    int k = 0;
    for (int i = 0; i < n; i++) {
        if (volume_users(names[i]) || (!all && !volume_anonymous(names[i]))) continue;
        struct json *m = volume_meta(names[i]);
        int ok = labels_match(filters, json_get(m, "Labels"));
        json_free(m);
        if (!ok) continue;
        char mp[400], err[256];
        volume_path(names[i], mp, sizeof mp);
        double size = dir_size(mp);
        if (volume_remove(names[i], 0, err, sizeof err) != 204) continue;
        reclaimed += size;
        if (k++) buf_puts(out, ",");
        json_quote(out, names[i]);
    }
    buf_printf(out, "],\"SpaceReclaimed\":%.0f}", reclaimed);
}
