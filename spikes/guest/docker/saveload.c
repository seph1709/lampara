// `docker save` (a docker-archive: manifest.json, the config, one layer: the image's files),
// `docker load` (docker-archive or OCI layout, layers unpacked in order with whiteouts) and
// `docker import` (a tar of a root).
#define _GNU_SOURCE
#include "engine.h"

#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static const char *media_of(const char *path) {
    unsigned char m[2] = {0};
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        if (read(fd, m, 2) < 0) m[0] = 0;
        close(fd);
    }
    return m[0] == 0x1f && m[1] == 0x8b ? "gzip" : "tar";
}

static void line(int fd, const char *key, const char *text) {
    struct buf b = {0};
    buf_printf(&b, "{\"%s\":", key);
    json_quote(&b, text);
    buf_puts(&b, "}\r\n");
    http_chunk(fd, b.p, b.len);
    buf_free(&b);
}

void images_save(struct req *r, char names[][800], int n) {
    char rnd[17], dir[300];
    random_hex(rnd, 16);
    snprintf(dir, sizeof dir, DATA "/tmp/save-%s", rnd);
    mkdirs(dir);
    struct buf manifest = {0}, repos = {0};
    buf_puts(&manifest, "[");
    buf_puts(&repos, "{");
    for (int i = 0; i < n; i++) {
        char id[65];
        if (!image_find(names[i], id)) {
            remove_tree(dir);
            buf_free(&manifest);
            buf_free(&repos);
            http_error(r->fd, 404, "No such image: %s", names[i]);
            return;
        }
        // The layer: the image's files.
        char layer_dir[400], layer[500], root[300];
        snprintf(root, sizeof root, DATA "/images/%s/rootfs", id);
        snprintf(layer_dir, sizeof layer_dir, "%s/%s", dir, id);
        mkdirs(layer_dir);
        snprintf(layer, sizeof layer, "%s/layer.tar", layer_dir);
        const char *tar[] = {BUSYBOX, "tar", "-c", "-C", root, "-f", layer, ".", NULL};
        if (run(tar, NULL) != 0) {
            remove_tree(dir);
            buf_free(&manifest);
            buf_free(&repos);
            http_error(r->fd, 500, "cannot archive %s", names[i]);
            return;
        }
        char diff[65];
        sha256_file(layer, diff);
        // The config with this one layer (Docker checks diff_ids against the layers).
        struct json *cfg = image_config(id);
        struct buf c = {0};
        buf_puts(&c, "{");
        int k = 0;
        for (struct json *e = cfg ? cfg->child : NULL; e; e = e->next) {
            if (!strcmp(e->key, "rootfs") || !strcmp(e->key, "history")) continue;
            if (k++) buf_puts(&c, ",");
            json_quote(&c, e->key);
            buf_puts(&c, ":");
            json_write(&c, e);
        }
        buf_printf(&c, "%s\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[\"sha256:%s\"]},\"history\":[{\"created\":", k ? "," : "", diff);
        json_quote(&c, json_str(cfg, "created") ? json_str(cfg, "created") : "1970-01-01T00:00:00Z");
        buf_puts(&c, ",\"comment\":\"lampara save\"}]}");
        json_free(cfg);
        char cid[65], cpath[400];
        sha256_text(c.p, c.len, cid);
        snprintf(cpath, sizeof cpath, "%s/%s.json", dir, cid);
        write_all_file(cpath, c.p, c.len);
        buf_free(&c);
        if (i) buf_puts(&manifest, ",");
        buf_printf(&manifest, "{\"Config\":\"%s.json\",\"RepoTags\":[", cid);
        struct image_ref ref;
        if (parse_ref(names[i], &ref) == 0 && strncmp(names[i], id, strlen(names[i]))) {
            json_quote(&manifest, ref.display);
            char repo[700];
            snprintf(repo, sizeof repo, "%s", ref.display);
            char *colon = strrchr(repo, ':');
            if (colon) {
                *colon = 0;
                if (repos.len > 1) buf_puts(&repos, ",");
                json_quote(&repos, repo);
                buf_puts(&repos, ":{");
                json_quote(&repos, colon + 1);
                buf_printf(&repos, ":\"%s\"}", id);
            }
        }
        buf_printf(&manifest, "],\"Layers\":[\"%s/layer.tar\"]}", id);
    }
    buf_puts(&manifest, "]");
    buf_puts(&repos, "}");
    char p[400];
    snprintf(p, sizeof p, "%s/manifest.json", dir);
    write_all_file(p, manifest.p, manifest.len);
    snprintf(p, sizeof p, "%s/repositories", dir);
    write_all_file(p, repos.p, repos.len);
    buf_free(&manifest);
    buf_free(&repos);
    const char *tar[] = {BUSYBOX, "tar", "-c", "-C", dir, "-f", "-", ".", NULL};
    stream_command(r->fd, tar, NULL);
    remove_tree(dir);
}

// Unpacks `layers` (paths in `dir`) into a new root and stores it with `config_path`.
static int store_layers(const char *dir, struct json *layers, const char *config_path, char id[65], char *err, size_t errn) {
    char root[400];
    snprintf(root, sizeof root, "%s/.root", dir);
    mkdirs(root);
    for (int i = 0; i < json_len(layers); i++) {
        const char *l = json_at(layers, i)->str;
        if (!l || strstr(l, "..")) continue;
        char lp[1200];
        snprintf(lp, sizeof lp, "%s/%s", dir, l);
        if (unpack_layer(lp, root, media_of(lp), err, errn) != 0) return -1;
    }
    char *text = read_all(config_path, NULL);
    struct json *cfg = json_parse(text);
    free(text);
    if (!cfg) {
        snprintf(err, errn, "the archive's image config is not valid");
        return -1;
    }
    int rc = image_store(root, cfg, id);
    json_free(cfg);
    if (rc != 0) snprintf(err, errn, "cannot store the image");
    return rc;
}

void images_load(struct req *r) {
    char rnd[17], dir[300], tarp[400];
    random_hex(rnd, 16);
    snprintf(dir, sizeof dir, DATA "/tmp/load-%s", rnd);
    mkdirs(dir);
    snprintf(tarp, sizeof tarp, "%s.tar", dir);
    http_stream_begin(r->fd, "application/json");
    char err[1024] = "";
    if (write_all_file(tarp, r->body ? r->body : "", r->body_len) != 0) {
        line(r->fd, "error", "cannot store the archive");
        goto out;
    }
    {
        const char *tar[] = {BUSYBOX, "tar", strcmp(media_of(tarp), "gzip") ? "-xf" : "-xzf", tarp, "-C", dir, NULL};
        if (run(tar, NULL) != 0) {
            line(r->fd, "error", "the archive is not a tar of images");
            goto out;
        }
    }
    char mp[400];
    snprintf(mp, sizeof mp, "%s/manifest.json", dir);
    char *text = read_all(mp, NULL);
    struct json *man = json_parse(text);
    free(text);
    if (!man) {
        line(r->fd, "error", "open manifest.json: no such file or directory (only docker-archive tars are supported)");
        goto out;
    }
    for (int i = 0; i < json_len(man); i++) {
        struct json *e = json_at(man, i);
        const char *cfgname = json_str(e, "Config");
        if (!cfgname || strstr(cfgname, "..")) continue;
        char cp[1200], id[65];
        snprintf(cp, sizeof cp, "%s/%s", dir, cfgname);
        if (store_layers(dir, json_get(e, "Layers"), cp, id, err, sizeof err) != 0) {
            line(r->fd, "error", err);
            break;
        }
        struct json *tags = json_get(e, "RepoTags");
        if (!json_len(tags)) {
            char msg[128];
            snprintf(msg, sizeof msg, "Loaded image ID: sha256:%s\n", id);
            line(r->fd, "stream", msg);
        }
        for (int k = 0; k < json_len(tags); k++) {
            struct image_ref ref;
            if (!json_at(tags, k)->str || parse_ref(json_at(tags, k)->str, &ref) != 0) continue;
            image_tag(ref.display, id);
            {  // printed even when quiet, as Docker's (quiet drops only progress)
                char msg[800];
                snprintf(msg, sizeof msg, "Loaded image: %s\n", ref.display);
                line(r->fd, "stream", msg);
            }
        }
        char root[400];
        snprintf(root, sizeof root, "%s/.root", dir);
        remove_tree(root);
    }
    json_free(man);
out:
    http_stream_end(r->fd);
    unlink(tarp);
    remove_tree(dir);
}

// POST /images/create?fromSrc=-: the body is a root's tar.
void image_import(struct req *r) {
    char rnd[17], dir[300], tarp[400], err[1024] = "";
    random_hex(rnd, 16);
    snprintf(dir, sizeof dir, DATA "/tmp/import-%s", rnd);
    mkdirs(dir);
    snprintf(tarp, sizeof tarp, "%s/root.tar", dir);
    http_stream_begin(r->fd, "application/json");
    if (write_all_file(tarp, r->body ? r->body : "", r->body_len) != 0) {
        line(r->fd, "error", "cannot store the archive");
        goto out;
    }
    char now[64];
    iso_time(time(NULL), now, sizeof now);
    struct buf c = {0};
    buf_printf(&c, "{\"architecture\":\"%s\",\"os\":\"linux\",\"created\":\"%s\",\"config\":{},\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[\"sha256:%s\"]},"
                   "\"history\":[{\"created\":\"%s\",\"comment\":\"Imported from -\"}]}", platform_arch(), now, rnd, now);
    // Changes (CMD, ENV, ...) as for commit.
    char *changes[64];
    int nc = 0;
    char chg[2048];
    while (nc < 64 && query_nth(r, "changes", nc, chg, sizeof chg)) changes[nc++] = strdup(chg);
    struct json *base = json_parse(c.p);
    buf_free(&c);
    if (nc) {
        struct json *newcfg = apply_changes(base, changes, nc, err, sizeof err);
        if (newcfg) {
            struct buf w = {0};
            buf_printf(&w, "{\"architecture\":\"%s\",\"os\":\"linux\",\"created\":\"%s\",\"config\":", platform_arch(), now);
            json_write(&w, newcfg);
            buf_printf(&w, ",\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[\"sha256:%s\"]},\"history\":[{\"created\":\"%s\",\"comment\":\"Imported from -\"}]}", rnd, now);
            json_free(base);
            base = json_parse(w.p);
            buf_free(&w);
            json_free(newcfg);
        }
    }
    for (int i = 0; i < nc; i++) free(changes[i]);
    char cfgp[400];
    snprintf(cfgp, sizeof cfgp, "%s/config.json", dir);
    struct buf cw = {0};
    json_write(&cw, base);
    write_all_file(cfgp, cw.p, cw.len);
    buf_free(&cw);
    json_free(base);
    struct json *layers = json_parse("[\"root.tar\"]");
    char id[65];
    if (store_layers(dir, layers, cfgp, id, err, sizeof err) != 0) {
        line(r->fd, "error", err);
    } else {
        char repo[700] = "", tag[200] = "";
        query_get(r, "repo", repo, sizeof repo);
        query_get(r, "tag", tag, sizeof tag);
        if (repo[0]) {
            char name[1000];
            struct image_ref ref;
            if (tag[0]) snprintf(name, sizeof name, "%s:%s", repo, tag);
            else snprintf(name, sizeof name, "%s", repo);  // "name:tag" given whole, or latest
            if (parse_ref(name, &ref) == 0) image_tag(ref.display, id);
        }
        char msg[100];
        snprintf(msg, sizeof msg, "sha256:%s", id);
        line(r->fd, "status", msg);
    }
    json_free(layers);
out:
    http_stream_end(r->fd);
    remove_tree(dir);
}
