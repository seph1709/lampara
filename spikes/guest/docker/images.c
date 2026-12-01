// The image store: DATA/images/<id>/{config.json, info.json, rootfs/}, the id being the
// image config's SHA-256 (as Docker's), and DATA/tags: one "name:tag id" per line.
#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

static pthread_mutex_t tags_lock = PTHREAD_MUTEX_INITIALIZER;

struct tag {
    char name[700];
    char id[65];
};

static int load_tags(struct tag *out, int max) {
    char *text = read_all(DATA "/tags", NULL);
    int n = 0;
    for (char *line = text, *nl; line && *line && n < max; line = nl ? nl + 1 : NULL) {
        nl = strchr(line, '\n');
        if (nl) *nl = 0;
        char *sp = strrchr(line, ' ');
        if (sp && strlen(sp + 1) == 64) {
            snprintf(out[n].name, sizeof out[n].name, "%.*s", (int)(sp - line), line);
            snprintf(out[n].id, sizeof out[n].id, "%s", sp + 1);
            n++;
        }
    }
    free(text);
    return n;
}

static void save_tags(struct tag *t, int n) {
    struct buf b = {0};
    for (int i = 0; i < n; i++) buf_printf(&b, "%s %s\n", t[i].name, t[i].id);
    mkdirs(DATA);
    write_all_file(DATA "/tags", b.p ? b.p : "", b.len);
    buf_free(&b);
}

void image_tag(const char *display, const char *id) {
    static struct tag t[1024];
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024), found = 0;
    for (int i = 0; i < n; i++) {
        if (!strcmp(t[i].name, display)) {
            snprintf(t[i].id, sizeof t[i].id, "%s", id);
            found = 1;
        }
    }
    if (!found && n < 1024) {
        snprintf(t[n].name, sizeof t[n].name, "%s", display);
        snprintf(t[n].id, sizeof t[n].id, "%s", id);
        n++;
    }
    save_tags(t, n);
    pthread_mutex_unlock(&tags_lock);
}

int image_find(const char *name, char id[65]) {
    static struct tag t[1024];
    char want[800];
    const char *n0 = name;
    if (!strncmp(n0, "sha256:", 7)) n0 += 7;
    // A full or short id.
    size_t l = strlen(n0);
    if (l >= 4 && l <= 64 && strspn(n0, "0123456789abcdef") == l) {
        DIR *d = opendir(DATA "/images");
        struct dirent *e;
        int hits = 0;
        while (d && (e = readdir(d))) {
            if (strlen(e->d_name) == 64 && !strncmp(e->d_name, n0, l)) {
                snprintf(id, 65, "%s", e->d_name);
                hits++;
            }
        }
        if (d) closedir(d);
        if (hits == 1) return 1;
    }
    struct image_ref ref;
    if (parse_ref(name, &ref) != 0) return 0;
    snprintf(want, sizeof want, "%s", ref.display);
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024), found = 0;
    for (int i = 0; i < n; i++) {
        if (!strcmp(t[i].name, want)) {
            snprintf(id, 65, "%s", t[i].id);
            found = 1;
        }
    }
    pthread_mutex_unlock(&tags_lock);
    if (!found) return 0;
    char cpath[300];
    snprintf(cpath, sizeof cpath, DATA "/images/%s/config.json", id);
    return file_exists(cpath);
}

struct json *image_config(const char *id) {
    char p[300];
    snprintf(p, sizeof p, DATA "/images/%s/config.json", id);
    char *text = read_all(p, NULL);
    struct json *j = json_parse(text);
    free(text);
    return j;
}

static double image_size(const char *id) {
    char p[300];
    snprintf(p, sizeof p, DATA "/images/%s/info.json", id);
    char *text = read_all(p, NULL);
    struct json *j = json_parse(text);
    double s = json_num(j, "Size", 0);
    json_free(j);
    free(text);
    return s;
}


void image_list(const struct json *filters, struct buf *out) {
    static struct tag t[1024];
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024);
    pthread_mutex_unlock(&tags_lock);
    buf_puts(out, "[");
    DIR *d = opendir(DATA "/images");
    struct dirent *e;
    int first = 1;
    while (d && (e = readdir(d))) {
        if (strlen(e->d_name) != 64) continue;
        struct json *cfg = image_config(e->d_name);
        if (!cfg) continue;
        // Filters: dangling (no tag), reference (a tag, glob), label.
        int tagged = 0, ref_hit = !json_get(filters, "reference");
        for (int i = 0; i < n; i++) {
            if (strcmp(t[i].id, e->d_name)) continue;
            tagged = 1;
            if (!ref_hit) {
                char repo[700];
                snprintf(repo, sizeof repo, "%s", t[i].name);
                char *colon = strrchr(repo, ':');
                ref_hit = filter_match(filters, "reference", t[i].name);
                if (!ref_hit && colon) {
                    *colon = 0;
                    ref_hit = filter_match(filters, "reference", repo);
                }
            }
        }
        const char *dang[4];
        int nd = filter_values(filters, "dangling", dang, 4);
        int want_dangling = nd && !strcmp(dang[0], "true"), want_tagged = nd && !strcmp(dang[0], "false");
        if ((want_dangling && tagged) || (want_tagged && !tagged) || !ref_hit ||
            !labels_match(filters, json_get(json_get(cfg, "config"), "Labels"))) {
            json_free(cfg);
            continue;
        }
        if (!first) buf_puts(out, ",");
        first = 0;
        buf_printf(out, "{\"Id\":\"sha256:%s\",\"ParentId\":\"\",\"RepoTags\":[", e->d_name);
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (!strcmp(t[i].id, e->d_name)) {
                if (k++) buf_puts(out, ",");
                json_quote(out, t[i].name);
            }
        }
        double size = image_size(e->d_name);
        buf_printf(out, "],\"RepoDigests\":[],\"Created\":%ld,\"Size\":%.0f,\"SharedSize\":-1,\"VirtualSize\":%.0f,"
                        "\"Labels\":{},\"Containers\":%d}", iso_to_epoch(json_str(cfg, "created")), size, size, image_users(e->d_name));
        json_free(cfg);
    }
    if (d) closedir(d);
    buf_puts(out, "]");
}

void image_inspect(const char *id, struct buf *out) {
    static struct tag t[1024];
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024);
    pthread_mutex_unlock(&tags_lock);
    struct json *cfg = image_config(id);
    buf_printf(out, "{\"Id\":\"sha256:%s\",\"RepoTags\":[", id);
    int k = 0;
    for (int i = 0; i < n; i++) {
        if (!strcmp(t[i].id, id)) {
            if (k++) buf_puts(out, ",");
            json_quote(out, t[i].name);
        }
    }
    buf_puts(out, "],\"RepoDigests\":[],\"Parent\":\"\",\"Comment\":\"\",\"Created\":");
    json_quote(out, json_str(cfg, "created"));
    buf_puts(out, ",\"Config\":");
    json_write(out, json_get(cfg, "config"));
    buf_puts(out, ",\"Architecture\":");
    json_quote(out, json_str(cfg, "architecture") ? json_str(cfg, "architecture") : platform_arch());
    buf_puts(out, ",\"Os\":\"linux\",\"Size\":");
    buf_printf(out, "%.0f,\"GraphDriver\":{\"Name\":\"lampara-copy\",\"Data\":{}},\"RootFS\":", image_size(id));
    json_write(out, json_get(cfg, "rootfs"));
    buf_puts(out, ",\"Metadata\":{\"LastTagTime\":\"0001-01-01T00:00:00Z\"}}");
    json_free(cfg);
}

int image_remove(const char *name, struct buf *out, char *err, size_t errn) {
    static struct tag t[1024];
    char id[65];
    if (!image_find(name, id)) {
        snprintf(err, errn, "No such image: %s", name);
        return 404;
    }
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024), kept = 0, untagged = 0, others = 0;
    struct image_ref ref;
    int by_name = parse_ref(name, &ref) == 0;
    buf_puts(out, "[");
    for (int i = 0; i < n; i++) {
        if (!strcmp(t[i].id, id) && (!by_name || !strcmp(t[i].name, ref.display) || !strncmp(name, id, strlen(name)))) {
            if (untagged++) buf_puts(out, ",");
            buf_puts(out, "{\"Untagged\":");
            json_quote(out, t[i].name);
            buf_puts(out, "}");
            continue;
        }
        if (!strcmp(t[i].id, id)) others++;
        t[kept++] = t[i];
    }
    pthread_mutex_unlock(&tags_lock);
    if (!others) {
        if (image_in_use(id)) {
            buf_free(out);
            snprintf(err, errn, "conflict: unable to remove repository reference \"%s\" - container is using its image", name);
            return 409;
        }
        char dir[300];
        snprintf(dir, sizeof dir, DATA "/images/%s", id);
        remove_tree(dir);
        buf_printf(out, "%s{\"Deleted\":\"sha256:%s\"}", untagged ? "," : "", id);
    }
    buf_puts(out, "]");
    pthread_mutex_lock(&tags_lock);
    save_tags(t, kept);
    pthread_mutex_unlock(&tags_lock);
    return 200;
}

// Untagged images no container uses (with `all`, every image no container uses).
void image_prune(int all_unused, struct buf *out) {
    static struct tag t[1024];
    pthread_mutex_lock(&tags_lock);
    int n = load_tags(t, 1024);
    pthread_mutex_unlock(&tags_lock);
    buf_puts(out, "{\"ImagesDeleted\":[");
    double reclaimed = 0;
    int k = 0;
    DIR *d = opendir(DATA "/images");
    struct dirent *e;
    char ids[256][65];
    int nids = 0;
    while (d && (e = readdir(d)) && nids < 256) {
        if (strlen(e->d_name) == 64) snprintf(ids[nids++], 65, "%s", e->d_name);
    }
    if (d) closedir(d);
    for (int i = 0; i < nids; i++) {
        int tagged = 0;
        for (int j = 0; j < n; j++) tagged |= !strcmp(t[j].id, ids[i]);
        if ((tagged && !all_unused) || image_in_use(ids[i])) continue;
        reclaimed += image_size(ids[i]);
        char dir[300];
        snprintf(dir, sizeof dir, DATA "/images/%s", ids[i]);
        remove_tree(dir);
        buf_printf(out, "%s{\"Deleted\":\"sha256:%s\"}", k++ ? "," : "", ids[i]);
    }
    if (all_unused) {
        // Their tags go with them.
        pthread_mutex_lock(&tags_lock);
        int kept = 0;
        for (int j = 0; j < n; j++) {
            char cpath[300];
            snprintf(cpath, sizeof cpath, DATA "/images/%s/config.json", t[j].id);
            if (file_exists(cpath)) t[kept++] = t[j];
        }
        save_tags(t, kept);
        pthread_mutex_unlock(&tags_lock);
    }
    buf_printf(out, "],\"SpaceReclaimed\":%.0f}", reclaimed);
}
