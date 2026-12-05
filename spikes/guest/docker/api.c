// Docker's HTTP API, as the docker CLI and compose use it.
#define _GNU_SOURCE
#include "engine.h"

#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/sysinfo.h>
#include <sys/utsname.h>
#include <unistd.h>

static int match(const char *path, const char *pattern, char *arg, size_t an) {
    // pattern "/containers/*/start": * matches one path component; the first is copied into arg.
    const char *p = path, *q = pattern;
    int first = 1;
    while (*q) {
        if (*q == '*') {
            size_t len = strcspn(p, "/");
            if (!len) return 0;
            if (first) snprintf(arg, an, "%.*s", (int)len, p);
            first = 0;
            p += len;
            q++;
            continue;
        }
        if (*p != *q) return 0;
        p++;
        q++;
    }
    return *p == 0;
}

// /images/{name}/json: names hold slashes (ghcr.io/x/y), so the id is everything between.
static int match_image(const char *path, const char *suffix, char *arg, size_t an) {
    if (strncmp(path, "/images/", 8)) return 0;
    size_t l = strlen(path), sl = strlen(suffix);
    if (l < 8 + sl || strcmp(path + l - sl, suffix)) return 0;
    snprintf(arg, an, "%.*s", (int)(l - 8 - sl), path + 8);
    return arg[0] != 0;
}

// The request's filters (a JSON object in the query), or NULL.
static struct json *parse_filters(const struct req *r) {
    char text[4096];
    if (!query_get(r, "filters", text, sizeof text) || !text[0]) return NULL;
    return json_parse(text);
}

struct pull_ctx {
    int fd;
};

static void pull_progress(void *ctx, const char *line) {
    http_chunk(((struct pull_ctx *)ctx)->fd, line, strlen(line));
}

static void version(int fd) {
    struct utsname u;
    uname(&u);
    struct buf b = {0};
    buf_printf(&b, "{\"Platform\":{\"Name\":\"Lampara Docker Engine\"},\"Components\":[{\"Name\":\"Engine\",\"Version\":\"" ENGINE_VERSION "\","
                   "\"Details\":{\"ApiVersion\":\"" API_VERSION "\",\"Arch\":\"%s\",\"Os\":\"linux\",\"KernelVersion\":\"%s\"}}],"
                   "\"Version\":\"" ENGINE_VERSION "\",\"ApiVersion\":\"" API_VERSION "\",\"MinAPIVersion\":\"" API_MIN "\","
                   "\"GitCommit\":\"lampara\",\"GoVersion\":\"none\",\"Os\":\"linux\",\"Arch\":\"%s\",\"KernelVersion\":\"%s\",\"BuildTime\":\"\"}",
               platform_arch(), u.release, platform_arch(), u.release);
    http_json(fd, 200, &b);
    buf_free(&b);
}

static void info(int fd) {
    struct utsname u;
    uname(&u);
    struct sysinfo si;
    sysinfo(&si);
    long cpus = sysconf(_SC_NPROCESSORS_ONLN);
    int images = 0;
    struct buf il = {0};
    image_list(NULL, &il);
    for (char *p = il.p; p && (p = strstr(p, "\"Id\"")); p++) images++;
    buf_free(&il);
    struct buf b = {0};
    buf_printf(&b, "{\"ID\":\"lampara\",\"Containers\":%d,\"ContainersRunning\":%d,\"ContainersPaused\":0,\"ContainersStopped\":%d,"
                   "\"Images\":%d,\"Driver\":\"lampara-copy\",\"DriverStatus\":[],\"DockerRootDir\":\"" DATA "\",\"OperatingSystem\":\"Lampara (Android)\","
                   "\"OSType\":\"linux\",\"Architecture\":\"%s\",\"KernelVersion\":\"%s\",\"NCPU\":%ld,\"MemTotal\":%lu,"
                   "\"Name\":\"lampara\",\"ServerVersion\":\"" ENGINE_VERSION "\",\"Plugins\":{\"Volume\":[],\"Network\":[\"host\"],\"Log\":[\"json-file\"]},"
                   "\"MemoryLimit\":true,\"SwapLimit\":false,\"CgroupDriver\":\"cgroupfs\",\"CgroupVersion\":\"2\",\"LoggingDriver\":\"json-file\","
                   "\"SecurityOptions\":[],\"Warnings\":[\"Containers share the phone's network and processes; resource limits are not enforced.\"]}",
               containers_count(0), containers_count(1), containers_count(0) - containers_count(1), images, platform_arch(), u.release,
               cpus, (unsigned long)si.totalram * si.mem_unit);
    http_json(fd, 200, &b);
    buf_free(&b);
}

int sig_number(const char *s) {
    if (!s || !*s) return SIGKILL;
    if (!strncmp(s, "SIG", 3)) s += 3;
    struct { const char *n; int v; } t[] = {{"KILL", SIGKILL}, {"TERM", SIGTERM}, {"INT", SIGINT}, {"HUP", SIGHUP}, {"QUIT", SIGQUIT},
                                            {"USR1", SIGUSR1}, {"USR2", SIGUSR2}, {"STOP", SIGSTOP}, {"CONT", SIGCONT}};
    for (size_t i = 0; i < sizeof t / sizeof t[0]; i++) {
        if (!strcmp(s, t[i].n)) return t[i].v;
    }
    return atoi(s) > 0 ? atoi(s) : SIGKILL;
}

// Returns 0 when the connection was handed over (hijacked or streamed to its end).
static int route(struct req *r) {
    int fd = r->fd;
    char a[1024], q[1024], err[2048];
    struct buf b = {0};
    const char *m = r->method;
    if (!strcmp(r->path, "/_ping")) {
        if (!strcmp(m, "HEAD")) http_reply(fd, 200, "text/plain", "", 0);
        else http_reply(fd, 200, "text/plain", "OK", 2);
        return 1;
    }
    if (!strcmp(r->path, "/version")) { version(fd); return 1; }
    if (!strcmp(m, "GET") && !strcmp(r->path, "/events")) {
        char since[64] = "", until[64] = "";
        query_get(r, "since", since, sizeof since);
        query_get(r, "until", until, sizeof until);
        struct json *f = parse_filters(r);
        events_stream(fd, since, until, f);
        json_free(f);
        return 0;
    }
    if (!strcmp(r->path, "/info")) { info(fd); return 1; }

    // ---------------------------------------------------------------- images
    if (!strcmp(m, "GET") && !strcmp(r->path, "/images/search")) {
        char term[512] = "";
        query_get(r, "term", term, sizeof term);
        int limit = query_get(r, "limit", q, sizeof q) ? atoi(q) : 25;
        int code = registry_search(term, limit, &b, err, sizeof err);
        if (code != 200) http_error(fd, code, "%s", err);
        else http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && !strcmp(r->path, "/plugins")) {
        http_reply(fd, 200, "application/json", "[]", 2);
        return 1;
    }
    // Swarm mode (services, stacks, nodes, secrets, configs): none, as a node outside a swarm.
    if (!strncmp(r->path, "/swarm", 6) || !strncmp(r->path, "/services", 9) || !strncmp(r->path, "/nodes", 6) ||
        !strncmp(r->path, "/tasks", 6) || !strncmp(r->path, "/secrets", 8) || !strncmp(r->path, "/configs", 8)) {
        http_error(fd, 503, "This node is not a swarm manager. Lampara's engine runs containers and compose projects, not swarm mode.");
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/images/load")) {
        images_load(r);
        return 0;
    }
    if (!strcmp(m, "GET") && (!strcmp(r->path, "/images/get") || match_image(r->path, "/get", a, sizeof a))) {
        static char names[64][800];
        int n = 0;
        if (strcmp(r->path, "/images/get")) snprintf(names[n++], 800, "%s", a);
        else
            while (n < 64 && query_nth(r, "names", n, names[n], 800)) n++;
        images_save(r, names, n);
        return 0;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/images/create") && query_get(r, "fromSrc", q, sizeof q)) {
        image_import(r);
        return 0;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/images/create")) {
        char from[800] = "", tag[200] = "";
        query_get(r, "fromImage", from, sizeof from);
        query_get(r, "tag", tag, sizeof tag);
        if (tag[0]) {
            size_t l = strlen(from);
            snprintf(from + l, sizeof from - l, "%s%s", strncmp(tag, "sha256:", 7) ? ":" : "@", tag);
        }
        struct image_ref ref;
        if (parse_ref(from, &ref) != 0) {
            http_error(fd, 400, "invalid reference format");
            return 1;
        }
        registry_use_auth(r->registry_auth);
        http_stream_begin(fd, "application/json");
        struct pull_ctx ctx = {fd};
        if (pull(&ref, pull_progress, &ctx, err, sizeof err) != 0) {
            buf_puts(&b, "{\"errorDetail\":{\"message\":");
            json_quote(&b, err);
            buf_puts(&b, "},\"error\":");
            json_quote(&b, err);
            buf_puts(&b, "}\r\n");
            http_chunk(fd, b.p, b.len);
            log_engine("pull %s: %s", ref.display, err);
        } else {
            log_engine("pulled %s", ref.display);
            struct buf at = {0};
            buf_puts(&at, "\"name\":");
            json_quote(&at, ref.display);
            event_emit("image", "pull", ref.display, NULL, at.p);
            buf_free(&at);
        }
        http_stream_end(fd);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/images/prune")) {
        struct json *f = parse_filters(r);
        const char *v[4];
        int all = filter_values(f, "dangling", v, 4) && !strcmp(v[0], "false");
        image_prune(all, &b);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && !strcmp(r->path, "/images/json")) {
        struct json *f = parse_filters(r);
        image_list(f, &b);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && match_image(r->path, "/json", a, sizeof a)) {
        char id[65];
        if (!image_find(a, id)) http_error(fd, 404, "No such image: %s", a);
        else {
            image_inspect(id, &b);
            http_json(fd, 200, &b);
        }
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "DELETE") && !strncmp(r->path, "/images/", 8)) {
        int code = image_remove(r->path + 8, &b, err, sizeof err);
        if (code != 200) http_error(fd, code, "%s", err);
        else http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && match_image(r->path, "/tag", a, sizeof a)) {
        char id[65], repo[700] = "", tag[200] = "", name[1000];
        query_get(r, "repo", repo, sizeof repo);
        query_get(r, "tag", tag, sizeof tag);
        struct image_ref ref;
        snprintf(name, sizeof name, "%s:%s", repo, tag[0] ? tag : "latest");
        if (!image_find(a, id)) http_error(fd, 404, "No such image: %s", a);
        else if (parse_ref(name, &ref) != 0) http_error(fd, 400, "invalid reference format");
        else {
            image_tag(ref.display, id);
            http_reply(fd, 201, "application/json", "", 0);
        }
        return 1;
    }

    if (!strcmp(m, "POST") && !strcmp(r->path, "/auth")) {
        struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
        int code = registry_login(json_str(body, "username"), json_str(body, "password"), json_str(body, "serveraddress"), err, sizeof err);
        json_free(body);
        if (code != 200) http_error(fd, code, "%s", err);
        else {
            buf_puts(&b, "{\"Status\":\"Login Succeeded\",\"IdentityToken\":\"\"}");
            http_json(fd, 200, &b);
            buf_free(&b);
        }
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/build")) {
        build(r);
        return 0;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/build/prune")) {
        buf_puts(&b, "{\"CachesDeleted\":[],\"SpaceReclaimed\":0}");
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/commit")) {
        char cname[200] = "", repo[700] = "", tag[200] = "", comment[1000] = "", author[300] = "";
        query_get(r, "container", cname, sizeof cname);
        query_get(r, "repo", repo, sizeof repo);
        query_get(r, "tag", tag, sizeof tag);
        query_get(r, "comment", comment, sizeof comment);
        query_get(r, "author", author, sizeof author);
        struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
        pthread_mutex_lock(&big_lock);
        struct container *c = container_find(cname);
        pthread_mutex_unlock(&big_lock);
        if (!c) http_error(fd, 404, "No such container: %s", cname);
        else {
            char *changes[64];
            int nchanges = 0;
            char chg[2048];
            while (nchanges < 64 && query_nth(r, "changes", nchanges, chg, sizeof chg)) changes[nchanges++] = strdup(chg);
            int code = container_commit(c, body, repo, tag, comment, author, changes, nchanges, &b, err, sizeof err);
            for (int i = 0; i < nchanges; i++) free(changes[i]);
            if (code != 201) http_error(fd, code, "%s", err);
            else http_json(fd, 201, &b);
        }
        json_free(body);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && match_image(r->path, "/history", a, sizeof a)) {
        char id[65];
        if (!image_find(a, id)) http_error(fd, 404, "No such image: %s", a);
        else {
            struct json *cfg = image_config(id), *hist = json_get(cfg, "history");
            buf_puts(&b, "[");
            int n = json_len(hist);
            for (int i = n - 1; i >= 0; i--) {
                struct json *h = json_at(hist, i);
                buf_printf(&b, "%s{\"Id\":\"%s\",\"Created\":%ld,\"CreatedBy\":", i < n - 1 ? "," : "", i == n - 1 ? id : "<missing>",
                           iso_to_epoch(json_str(h, "created")));
                json_quote(&b, json_str(h, "created_by") ? json_str(h, "created_by") : "");
                buf_puts(&b, ",\"Tags\":null,\"Size\":0,\"Comment\":");
                json_quote(&b, json_str(h, "comment") ? json_str(h, "comment") : "");
                buf_puts(&b, "}");
            }
            buf_puts(&b, "]");
            json_free(cfg);
            http_json(fd, 200, &b);
        }
        buf_free(&b);
        return 1;
    }

    // ---------------------------------------------------------------- containers
    if (!strcmp(m, "POST") && !strcmp(r->path, "/containers/create")) {
        char name[200] = "";
        query_get(r, "name", name, sizeof name);
        struct json *body = json_parse(r->body);
        if (!body) {
            http_error(fd, 400, "the request body is not JSON");
            return 1;
        }
        int code = container_create(name, body, &b, err, sizeof err);
        if (code != 201) http_error(fd, code, "%s", err);
        else http_json(fd, 201, &b);
        json_free(body);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/containers/prune")) {
        container_prune(&b);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && !strcmp(r->path, "/containers/json")) {
        struct json *f = parse_filters(r);
        container_list(query_true(r, "all"), f, &b);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strncmp(r->path, "/containers/", 12)) {
        char what[64] = "";
        if (!match(r->path, "/containers/*", a, sizeof a) && !match(r->path, "/containers/*/*", a, sizeof a)) {
            http_error(fd, 404, "page not found");
            return 1;
        }
        const char *slash = strchr(r->path + 12, '/');
        if (slash) snprintf(what, sizeof what, "%s", slash + 1);
        pthread_mutex_lock(&big_lock);
        struct container *c = container_find(a);
        if (!c) {
            pthread_mutex_unlock(&big_lock);
            http_error(fd, 404, "No such container: %s", a);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "start")) {
            int code = container_start(c, err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code == 400 || code == 500) http_error(fd, code, "%s", err);
            else if (code == 304) http_reply(fd, 304, NULL, "", 0);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "POST") && (!strcmp(what, "stop") || !strcmp(what, "restart"))) {
            int t = query_get(r, "t", q, sizeof q) ? atoi(q) : (int)json_num(c->config, "StopTimeout", 10);
            int code = container_stop(c, t);
            if (!strcmp(what, "restart")) {
                code = container_start(c, err, sizeof err);
                pthread_mutex_unlock(&big_lock);
                if (code == 400 || code == 500) http_error(fd, code, "%s", err);
                else http_no_content(fd);
                return 1;
            }
            pthread_mutex_unlock(&big_lock);
            if (code == 304) http_reply(fd, 304, NULL, "", 0);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "kill")) {
            query_get(r, "signal", q, sizeof q);
            int code = container_kill(c, sig_number(q));
            pthread_mutex_unlock(&big_lock);
            if (code == 409) http_error(fd, 409, "Container %s is not running", a);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "wait")) {
            char cond[32] = "not-running";
            query_get(r, "condition", cond, sizeof cond);
            http_stream_begin(fd, "application/json");
            int code = container_wait(c, cond);
            pthread_mutex_unlock(&big_lock);
            buf_printf(&b, "{\"StatusCode\":%d,\"Error\":null}\n", code < 0 ? 0 : code);
            http_chunk(fd, b.p, b.len);
            http_stream_end(fd);
            buf_free(&b);
            return 1;
        }
        if (!strcmp(m, "DELETE") && !what[0]) {
            int code = container_remove(c, query_true(r, "force"), query_true(r, "v"), err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code == 409) http_error(fd, 409, "%s", err);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "json")) {
            container_inspect(c, &b);
            pthread_mutex_unlock(&big_lock);
            http_json(fd, 200, &b);
            buf_free(&b);
            return 1;
        }
        if (!strcmp(m, "POST") && (!strcmp(what, "pause") || !strcmp(what, "unpause"))) {
            int code = container_pause(c, !strcmp(what, "pause"), err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code != 204) http_error(fd, code, "%s", err);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "rename")) {
            query_get(r, "name", q, sizeof q);
            int code = container_rename(c, q, err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code != 204) http_error(fd, code, "%s", err);
            else http_no_content(fd);
            return 1;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "top")) {
            if (!c->running) {
                pthread_mutex_unlock(&big_lock);
                http_error(fd, 409, "Container %s is not running", a);
                return 1;
            }
            container_top(c, &b);
            pthread_mutex_unlock(&big_lock);
            http_json(fd, 200, &b);
            buf_free(&b);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "update")) {
            // Resource limits and restart policy: the policy is kept; limits are not enforced.
            struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
            const char *rp = json_str(json_get(body, "RestartPolicy"), "Name");
            if (rp && *rp) snprintf(c->restart, sizeof c->restart, "%s", rp);
            container_save(c);
            pthread_mutex_unlock(&big_lock);
            json_free(body);
            buf_puts(&b, "{\"Warnings\":[]}");
            http_json(fd, 200, &b);
            buf_free(&b);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "resize")) {
            int h = query_get(r, "h", q, sizeof q) ? atoi(q) : 0;
            int w = query_get(r, "w", q, sizeof q) ? atoi(q) : 0;
            container_resize(c, h, w);
            pthread_mutex_unlock(&big_lock);
            http_reply(fd, 200, "text/plain", "", 0);
            return 1;
        }
        if (!strcmp(m, "POST") && !strcmp(what, "exec")) {
            struct json *body = json_parse(r->body);
            int code = exec_create(c, body, &b, err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code != 201) http_error(fd, code, "%s", err);
            else http_json(fd, 201, &b);
            json_free(body);
            buf_free(&b);
            return 1;
        }
        pthread_mutex_unlock(&big_lock);
        if (!strcmp(m, "POST") && !strcmp(what, "attach")) {
            int logs = query_true(r, "logs"), stream = query_true(r, "stream");
            container_attach(c, fd, query_true(r, "stdin"), query_true(r, "stdout"), query_true(r, "stderr"), logs, stream);
            return 0;
        }
        if (!strcmp(what, "archive")) {
            char path[4096] = "";
            query_get(r, "path", path, sizeof path);
            if (!strcmp(m, "PUT")) archive_put(c, path, r->body, r->body_len, fd);
            else archive_head(c, path, fd, !strcmp(m, "HEAD"));
            return 1;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "changes")) {
            container_changes(c, &b);
            http_json(fd, 200, &b);
            buf_free(&b);
            return 1;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "export")) {
            container_export(c, fd);
            return 0;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "stats")) {
            int stream = !query_get(r, "stream", q, sizeof q) || query_true(r, "stream");
            container_stats(c, fd, stream, query_true(r, "one-shot"));
            return 0;
        }
        if (!strcmp(m, "GET") && !strcmp(what, "logs")) {
            int tail = -1;
            if (query_get(r, "tail", q, sizeof q) && strcmp(q, "all")) tail = atoi(q);
            container_logs(c, fd, query_true(r, "stdout"), query_true(r, "stderr"), query_true(r, "follow"), tail, query_true(r, "timestamps"));
            return 0;
        }
        http_error(fd, 501, "%s %s is not supported by Lampara's engine yet", m, r->path);
        return 1;
    }

    // ---------------------------------------------------------------- exec
    if (!strcmp(m, "POST") && match(r->path, "/exec/*/start", a, sizeof a)) {
        struct json *body = json_parse(r->body);
        exec_start(a, fd, body);
        json_free(body);
        return 0;
    }
    if (!strcmp(m, "GET") && match(r->path, "/exec/*/json", a, sizeof a)) {
        int found = 0;
        exec_inspect(a, &b, &found);
        if (!found) http_error(fd, 404, "No such exec instance: %s", a);
        else http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && match(r->path, "/exec/*/resize", a, sizeof a)) {
        int h = query_get(r, "h", q, sizeof q) ? atoi(q) : 0;
        int w = query_get(r, "w", q, sizeof q) ? atoi(q) : 0;
        exec_resize(a, h, w);
        http_reply(fd, 200, "text/plain", "", 0);
        return 1;
    }

    // ---------------------------------------------------------------- disk use, volumes
    if (!strcmp(m, "GET") && !strcmp(r->path, "/system/df")) {
        struct buf il = {0}, cl = {0}, vl = {0};
        image_list(NULL, &il);
        container_list(1, NULL, &cl);
        volume_usage(&vl);
        double layers = 0;
        for (char *p = il.p; p && (p = strstr(p, "\"Size\":")); p += 7) layers += atof(p + 7);
        buf_printf(&b, "{\"LayersSize\":%.0f,\"Images\":%s,\"Containers\":%s,\"Volumes\":%s,\"BuildCache\":[]}", layers,
                   il.p ? il.p : "[]", cl.p ? cl.p : "[]", vl.p ? vl.p : "[]");
        buf_free(&vl);
        buf_free(&il);
        buf_free(&cl);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "GET") && !strcmp(r->path, "/volumes")) {
        struct json *f = parse_filters(r);
        volume_list(f, &b);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/volumes/create")) {
        struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
        char name[256] = "";
        const char *given = json_str(body, "Name");
        const char *driver = json_str(body, "Driver");
        if (given && *given) snprintf(name, sizeof name, "%s", given);
        else random_hex(name, 64);
        if (driver && *driver && strcmp(driver, "local")) {
            http_error(fd, 400, "volume driver \"%s\" is not supported by Lampara's engine (only \"local\")", driver);
        } else if (!volume_name_ok(name)) {
            http_error(fd, 400, "create %s: \"%s\" includes invalid characters for a local volume name, only \"[a-zA-Z0-9][a-zA-Z0-9_.-]\" are allowed. If you intended to pass a host directory, use absolute path", name, name);
        } else if (volume_ensure(name, json_get(body, "Labels"), json_get(body, "DriverOpts"), !(given && *given)) < 0) {
            http_error(fd, 500, "cannot create the volume %s", name);
        } else {
            volume_json(name, 0, &b);
            http_json(fd, 201, &b);
        }
        json_free(body);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/volumes/prune")) {
        struct json *f = parse_filters(r);
        volume_prune(f, &b);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (match(r->path, "/volumes/*", a, sizeof a)) {
        if (!strcmp(m, "GET")) {
            if (!volume_exists(a)) http_error(fd, 404, "get %s: no such volume", a);
            else {
                volume_json(a, 0, &b);
                http_json(fd, 200, &b);
            }
        } else if (!strcmp(m, "DELETE")) {
            int code = volume_remove(a, query_true(r, "force"), err, sizeof err);
            if (code != 204) http_error(fd, code, "%s", err);
            else http_no_content(fd);
        } else {
            http_error(fd, 405, "method not allowed");
        }
        buf_free(&b);
        return 1;
    }

    // ---------------------------------------------------------------- networks
    if (!strcmp(m, "GET") && !strcmp(r->path, "/networks")) {
        struct json *f = parse_filters(r);
        pthread_mutex_lock(&big_lock);
        network_list(f, &b);
        pthread_mutex_unlock(&big_lock);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/networks/create")) {
        struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
        int code = network_create(body, &b, err, sizeof err);
        if (code != 201) http_error(fd, code, "%s", err);
        else http_json(fd, 201, &b);
        json_free(body);
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && !strcmp(r->path, "/networks/prune")) {
        struct json *f = parse_filters(r);
        pthread_mutex_lock(&big_lock);
        network_prune(f, &b);
        pthread_mutex_unlock(&big_lock);
        json_free(f);
        http_json(fd, 200, &b);
        buf_free(&b);
        return 1;
    }
    if (match(r->path, "/networks/*", a, sizeof a)) {
        pthread_mutex_lock(&big_lock);
        if (!strcmp(m, "GET")) {
            int found = network_inspect(a, &b);
            pthread_mutex_unlock(&big_lock);
            if (!found) http_error(fd, 404, "network %s not found", a);
            else http_json(fd, 200, &b);
        } else if (!strcmp(m, "DELETE")) {
            int code = network_remove(a, err, sizeof err);
            pthread_mutex_unlock(&big_lock);
            if (code != 204) http_error(fd, code, "%s", err);
            else http_no_content(fd);
        } else {
            pthread_mutex_unlock(&big_lock);
            http_error(fd, 405, "method not allowed");
        }
        buf_free(&b);
        return 1;
    }
    if (!strcmp(m, "POST") && (match(r->path, "/networks/*/connect", a, sizeof a) || match(r->path, "/networks/*/disconnect", a, sizeof a))) {
        int connect = strstr(r->path, "/connect") != NULL;
        struct json *body = json_parse(r->body && r->body_len ? r->body : "{}");
        const char *cname = json_str(body, "Container");
        pthread_mutex_lock(&big_lock);
        struct container *c = cname ? container_find(cname) : NULL;
        int code;
        if (!c) {
            code = 404;
            snprintf(err, sizeof err, "No such container: %s", cname ? cname : "");
        } else {
            code = connect ? network_connect(c, a, json_get(body, "EndpointConfig"), err, sizeof err) : network_disconnect(c, a, err, sizeof err);
            if (code == 200) {
                container_save(c);
                hosts_refresh();
            }
        }
        pthread_mutex_unlock(&big_lock);
        if (code != 200) http_error(fd, code, "%s", err);
        else http_reply(fd, 200, "text/plain", "", 0);
        json_free(body);
        return 1;
    }
    http_error(fd, 501, "%s %s is not supported by Lampara's engine yet", m, r->path);
    return 1;
}

void serve_connection(int fd) {
    struct req r;
    while (http_read(fd, &r)) {
        int again = route(&r);
        free(r.body);
        if (!again || !r.keep_alive) break;
    }
    close(fd);
}
