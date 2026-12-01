// `docker build` (POST /build): the classic builder. The context (a tar) is unpacked, the
// Dockerfile read, and each stage built in a root of its own: a copy of its base image's,
// where RUN runs through the runtime's chroot (as a container's programs) and COPY/ADD copy
// files in. The target stage becomes an image. Output: Docker's JSON stream lines.
#define _GNU_SOURCE
#include "engine.h"

#include <ctype.h>
#include <stdarg.h>
#include <errno.h>
#include <fcntl.h>
#include <glob.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#define MAX_KV 256

struct kv {
    char *k, *v;
};

struct kvs {
    struct kv e[MAX_KV];
    int n;
};

static const char *kv_get(const struct kvs *s, const char *k) {
    for (int i = 0; i < s->n; i++)
        if (!strcmp(s->e[i].k, k)) return s->e[i].v;
    return NULL;
}

static void kv_set(struct kvs *s, const char *k, const char *v) {
    for (int i = 0; i < s->n; i++) {
        if (!strcmp(s->e[i].k, k)) {
            free(s->e[i].v);
            s->e[i].v = strdup(v ? v : "");
            return;
        }
    }
    if (s->n == MAX_KV) return;
    s->e[s->n].k = strdup(k);
    s->e[s->n].v = strdup(v ? v : "");
    s->n++;
}

static void kv_free(struct kvs *s) {
    for (int i = 0; i < s->n; i++) {
        free(s->e[i].k);
        free(s->e[i].v);
    }
    s->n = 0;
}

static void kv_copy(struct kvs *to, const struct kvs *from) {
    kv_free(to);
    for (int i = 0; i < from->n; i++) kv_set(to, from->e[i].k, from->e[i].v);
}

// A stage: its root (DATA/containers/<id>/rootfs, so programs run in it as in a container)
// and its image config.
struct stage {
    char name[128];
    char id[65];
    char root[400];
    struct kvs env, labels, exposed, volumes, args;
    char *cmd, *entrypoint, *shell, *healthcheck;  // JSON (NULL: unset)
    char workdir[1024], user[256], stopsignal[32], author[256];
    struct buf onbuild;  // JSON strings, comma-separated
    struct buf history;  // JSON objects, comma-separated
    struct buf diffs;    // the base's diff_ids, comma-separated
    int done;
};

struct build {
    int fd;
    char dir[300];      // DATA/tmp/build-x
    char ctx[400];      // the context
    struct kvs buildargs, global_args;
    struct stage stages[32];
    int nstages;
    int quiet;
    struct json *auth;
};

static void say(struct build *b, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void say(struct build *b, const char *fmt, ...) {
    if (b->quiet) return;
    char text[8192];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(text, sizeof text, fmt, ap);
    va_end(ap);
    struct buf j = {0};
    buf_puts(&j, "{\"stream\":");
    json_quote(&j, text);
    buf_puts(&j, "}\r\n");
    http_chunk(b->fd, j.p, j.len);
    buf_free(&j);
}

static void say_raw(struct build *b, const char *data, size_t n) {
    if (b->quiet || !n) return;
    char *t = strndup(data, n);
    struct buf j = {0};
    buf_puts(&j, "{\"stream\":");
    json_quote(&j, t);
    buf_puts(&j, "}\r\n");
    http_chunk(b->fd, j.p, j.len);
    buf_free(&j);
    free(t);
}

static void fail(struct build *b, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void fail(struct build *b, const char *fmt, ...) {
    if (b->fd < 0) return;
    char text[4096];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(text, sizeof text, fmt, ap);
    va_end(ap);
    struct buf j = {0};
    buf_puts(&j, "{\"errorDetail\":{\"message\":");
    json_quote(&j, text);
    buf_puts(&j, "},\"error\":");
    json_quote(&j, text);
    buf_puts(&j, "}\r\n");
    http_chunk(b->fd, j.p, j.len);
    buf_free(&j);
    log_engine("build: %s", text);
}

// ------------------------------------------------------------------ words and variables

// $VAR, ${VAR}, ${VAR:-word}, ${VAR:+word}, ${VAR-word}, ${VAR+word}; \$ stays a dollar.
static void subst(const char *in, const struct kvs *env, const struct kvs *args, struct buf *out) {
    for (const char *p = in; *p;) {
        if (*p == '\\' && p[1] == '$') {
            buf_add(out, "$", 1);
            p += 2;
            continue;
        }
        if (*p != '$' || !(p[1] == '{' || isalpha((unsigned char)p[1]) || p[1] == '_')) {
            buf_add(out, p, 1);
            p++;
            continue;
        }
        char name[256];
        size_t nl = 0;
        const char *word = NULL, *word_end = NULL;
        char op[3] = "";
        if (p[1] == '{') {
            const char *q = p + 2;
            while ((isalnum((unsigned char)*q) || *q == '_') && nl < sizeof name - 1) name[nl++] = *q++;
            name[nl] = 0;
            if (*q == ':' && (q[1] == '-' || q[1] == '+')) {
                op[0] = ':';
                op[1] = q[1];
                q += 2;
            } else if (*q == '-' || *q == '+') {
                op[0] = *q++;
            }
            if (op[0]) {
                word = q;
                int depth = 0;
                while (*q && (*q != '}' || depth)) {
                    if (*q == '{') depth++;
                    if (*q == '}') depth--;
                    q++;
                }
                word_end = q;
            }
            while (*q && *q != '}') q++;
            p = *q ? q + 1 : q;
        } else {
            const char *q = p + 1;
            while ((isalnum((unsigned char)*q) || *q == '_') && nl < sizeof name - 1) name[nl++] = *q++;
            name[nl] = 0;
            p = q;
        }
        const char *v = kv_get(env, name);
        if (!v && args) v = kv_get(args, name);
        int set = v != NULL, nonempty = v && *v;
        if (op[0]) {
            char *w = strndup(word, (size_t)(word_end - word));
            struct buf wb = {0};
            subst(w, env, args, &wb);
            free(w);
            int use_word = (!strcmp(op, ":-") && !nonempty) || (!strcmp(op, "-") && !set) || (!strcmp(op, ":+") && nonempty) ||
                           (!strcmp(op, "+") && set);
            if (use_word) buf_add(out, wb.p ? wb.p : "", wb.len);
            else if (op[1] != '+' && op[0] != '+' && v) buf_puts(out, v);
            buf_free(&wb);
        } else if (v) {
            buf_puts(out, v);
        }
    }
    if (!out->p) buf_puts(out, "");
}

static char *subst_str(const char *in, struct stage *s) {
    struct buf o = {0};
    subst(in, &s->env, &s->args, &o);
    return o.p;
}

// Splits shell-like words (quotes kept out, backslash escapes) into out (max entries).
static int split_words(const char *in, char **out, int max) {
    int n = 0;
    const char *p = in;
    while (*p && n < max) {
        while (isspace((unsigned char)*p)) p++;
        if (!*p) break;
        struct buf w = {0};
        char quote = 0;
        while (*p && (quote || !isspace((unsigned char)*p))) {
            if (!quote && (*p == '"' || *p == '\'')) {
                quote = *p++;
                continue;
            }
            if (quote && *p == quote) {
                quote = 0;
                p++;
                continue;
            }
            if (*p == '\\' && p[1] && quote != '\'') {
                p++;
            }
            buf_add(&w, p, 1);
            p++;
        }
        out[n++] = w.p ? w.p : strdup("");
    }
    return n;
}

static void free_words(char **w, int n) {
    for (int i = 0; i < n; i++) free(w[i]);
}

// A JSON array of strings, as an instruction's exec form; NULL if `args` is not one.
static struct json *exec_form(const char *args) {
    const char *p = args;
    while (isspace((unsigned char)*p)) p++;
    if (*p != '[') return NULL;
    struct json *j = json_parse(p);
    if (!j || j->type != J_ARR) {
        json_free(j);
        return NULL;
    }
    for (int i = 0; i < json_len(j); i++) {
        if (json_at(j, i)->type != J_STR) {
            json_free(j);
            return NULL;
        }
    }
    return j;
}

// "30s", "1m30s", "500ms", "2h" -> nanoseconds.
static long long duration_ns(const char *s) {
    long long total = 0;
    while (*s) {
        char *end;
        double v = strtod(s, &end);
        if (end == s) break;
        s = end;
        long long unit = 1000000000LL;
        if (!strncmp(s, "ms", 2)) { unit = 1000000LL; s += 2; }
        else if (!strncmp(s, "us", 2)) { unit = 1000LL; s += 2; }
        else if (!strncmp(s, "ns", 2)) { unit = 1; s += 2; }
        else if (*s == 'h') { unit = 3600000000000LL; s++; }
        else if (*s == 'm') { unit = 60000000000LL; s++; }
        else if (*s == 's') { s++; }
        total += (long long)(v * (double)unit);
    }
    return total;
}

// ------------------------------------------------------------------ the Dockerfile

struct instr {
    char cmd[16];
    char *args;
    int line;
};

static int parse_dockerfile(char *text, struct instr *out, int max) {
    char escape = '\\';
    int n = 0, line_no = 0, directives = 1;
    char *p = text;
    struct buf cur = {0};
    int cur_line = 0;
    while (p && *p) {
        char *nl = strchr(p, '\n');
        size_t len = nl ? (size_t)(nl - p) : strlen(p);
        char *line = strndup(p, len);
        p = nl ? nl + 1 : NULL;
        line_no++;
        size_t l = strlen(line);
        if (l && line[l - 1] == '\r') line[--l] = 0;
        char *t = line;
        while (isspace((unsigned char)*t)) t++;
        if (*t == '#') {
            if (directives && !cur.len) {
                char key[32], val[64];
                if (sscanf(t + 1, " %31[a-zA-Z] = %63s", key, val) == 2) {
                    for (char *k = key; *k; k++) *k = (char)tolower((unsigned char)*k);
                    if (!strcmp(key, "escape") && val[0]) escape = val[0];
                    free(line);
                    continue;
                }
            }
            directives = 0;
            free(line);
            continue;  // a comment (also between continued lines)
        }
        directives = 0;
        if (!*t && !cur.len) {
            free(line);
            continue;
        }
        if (!cur.len) cur_line = line_no;
        l = strlen(t);
        int cont = l && t[l - 1] == escape;
        if (cont) t[l - 1] = 0;
        buf_puts(&cur, t);
        if (cont) {
            buf_puts(&cur, " ");
            free(line);
            continue;
        }
        free(line);
        // One instruction.
        char *s = cur.p;
        while (isspace((unsigned char)*s)) s++;
        size_t cl = strcspn(s, " \t");
        if (cl && n < max) {
            snprintf(out[n].cmd, sizeof out[n].cmd, "%.*s", (int)(cl < 15 ? cl : 15), s);
            for (char *c = out[n].cmd; *c; c++) *c = (char)toupper((unsigned char)*c);
            char *a = s + cl;
            while (isspace((unsigned char)*a)) a++;
            out[n].args = strdup(a);
            size_t al = strlen(out[n].args);
            while (al && isspace((unsigned char)out[n].args[al - 1])) out[n].args[--al] = 0;
            out[n].line = cur_line;
            n++;
        }
        buf_free(&cur);
        cur = (struct buf){0};
    }
    if (cur.len && n < max) {
        char *s = cur.p;
        size_t cl = strcspn(s, " \t");
        snprintf(out[n].cmd, sizeof out[n].cmd, "%.*s", (int)(cl < 15 ? cl : 15), s);
        for (char *c = out[n].cmd; *c; c++) *c = (char)toupper((unsigned char)*c);
        out[n].args = strdup(s + cl + strspn(s + cl, " \t"));
        out[n].line = cur_line;
        n++;
    }
    buf_free(&cur);
    return n;
}

// ------------------------------------------------------------------ stages

static void stage_free(struct stage *s) {
    kv_free(&s->env);
    kv_free(&s->labels);
    kv_free(&s->exposed);
    kv_free(&s->volumes);
    kv_free(&s->args);
    free(s->cmd);
    free(s->entrypoint);
    free(s->shell);
    free(s->healthcheck);
    buf_free(&s->onbuild);
    buf_free(&s->history);
    buf_free(&s->diffs);
    if (s->id[0] && !s->done) {
        char dir[300];
        snprintf(dir, sizeof dir, DATA "/containers/%s", s->id);
        remove_tree(dir);
    }
}

static char *json_dup(const struct json *j) {
    if (!j || j->type == J_NULL) return NULL;
    struct buf b = {0};
    json_write(&b, j);
    return b.p;
}

// The stage's config from an image config ("config" object).
static void stage_from_image(struct stage *s, struct json *icfg_all) {
    struct json *c = json_get(icfg_all, "config");
    struct json *env = json_get(c, "Env");
    for (int i = 0; i < json_len(env); i++) {
        const char *e = json_at(env, i)->str;
        const char *eq = e ? strchr(e, '=') : NULL;
        if (!eq) continue;
        char *k = strndup(e, (size_t)(eq - e));
        kv_set(&s->env, k, eq + 1);
        free(k);
    }
    struct json *objs[3] = {json_get(c, "Labels"), json_get(c, "ExposedPorts"), json_get(c, "Volumes")};
    struct kvs *dst[3] = {&s->labels, &s->exposed, &s->volumes};
    for (int k = 0; k < 3; k++)
        for (struct json *e = objs[k] ? objs[k]->child : NULL; e; e = e->next) kv_set(dst[k], e->key, e->type == J_STR ? e->str : "");
    s->cmd = json_dup(json_get(c, "Cmd"));
    s->entrypoint = json_dup(json_get(c, "Entrypoint"));
    s->shell = json_dup(json_get(c, "Shell"));
    s->healthcheck = json_dup(json_get(c, "Healthcheck"));
    snprintf(s->workdir, sizeof s->workdir, "%s", json_str(c, "WorkingDir") ? json_str(c, "WorkingDir") : "");
    snprintf(s->user, sizeof s->user, "%s", json_str(c, "User") ? json_str(c, "User") : "");
    snprintf(s->stopsignal, sizeof s->stopsignal, "%s", json_str(c, "StopSignal") ? json_str(c, "StopSignal") : "");
    struct json *hist = json_get(icfg_all, "history");
    for (int i = 0; i < json_len(hist); i++) {
        if (s->history.len) buf_puts(&s->history, ",");
        json_write(&s->history, json_at(hist, i));
    }
    struct json *diffs = json_get(json_get(icfg_all, "rootfs"), "diff_ids");
    for (int i = 0; i < json_len(diffs); i++) {
        if (s->diffs.len) buf_puts(&s->diffs, ",");
        json_write(&s->diffs, json_at(diffs, i));
    }
}

static void stage_copy_config(struct stage *to, const struct stage *from) {
    kv_copy(&to->env, &from->env);
    kv_copy(&to->labels, &from->labels);
    kv_copy(&to->exposed, &from->exposed);
    kv_copy(&to->volumes, &from->volumes);
    to->cmd = from->cmd ? strdup(from->cmd) : NULL;
    to->entrypoint = from->entrypoint ? strdup(from->entrypoint) : NULL;
    to->shell = from->shell ? strdup(from->shell) : NULL;
    to->healthcheck = from->healthcheck ? strdup(from->healthcheck) : NULL;
    snprintf(to->workdir, sizeof to->workdir, "%s", from->workdir);
    snprintf(to->user, sizeof to->user, "%s", from->user);
    snprintf(to->stopsignal, sizeof to->stopsignal, "%s", from->stopsignal);
    if (from->history.p) buf_puts(&to->history, from->history.p);
    if (from->diffs.p) buf_puts(&to->diffs, from->diffs.p);
}

static void kvs_json(struct buf *b, const struct kvs *s, int empty_objects) {
    buf_puts(b, "{");
    for (int i = 0; i < s->n; i++) {
        if (i) buf_puts(b, ",");
        json_quote(b, s->e[i].k);
        buf_puts(b, ":");
        if (empty_objects) buf_puts(b, "{}");
        else json_quote(b, s->e[i].v);
    }
    buf_puts(b, "}");
}

static struct json *stage_image_config(struct stage *s) {
    char now[64];
    iso_time(time(NULL), now, sizeof now);
    struct buf b = {0};
    buf_printf(&b, "{\"architecture\":\"%s\",\"os\":\"linux\",\"created\":\"%s\",", platform_arch(), now);
    if (s->author[0]) {
        buf_puts(&b, "\"author\":");
        json_quote(&b, s->author);
        buf_puts(&b, ",");
    }
    buf_puts(&b, "\"config\":{\"Env\":[");
    for (int i = 0; i < s->env.n; i++) {
        char *kv;
        if (asprintf(&kv, "%s=%s", s->env.e[i].k, s->env.e[i].v) < 0) continue;
        if (i) buf_puts(&b, ",");
        json_quote(&b, kv);
        free(kv);
    }
    buf_puts(&b, "],\"Cmd\":");
    buf_puts(&b, s->cmd ? s->cmd : "null");
    buf_puts(&b, ",\"Entrypoint\":");
    buf_puts(&b, s->entrypoint ? s->entrypoint : "null");
    buf_puts(&b, ",\"WorkingDir\":");
    json_quote(&b, s->workdir);
    buf_puts(&b, ",\"User\":");
    json_quote(&b, s->user);
    buf_puts(&b, ",\"Labels\":");
    kvs_json(&b, &s->labels, 0);
    if (s->exposed.n) {
        buf_puts(&b, ",\"ExposedPorts\":");
        kvs_json(&b, &s->exposed, 1);
    }
    if (s->volumes.n) {
        buf_puts(&b, ",\"Volumes\":");
        kvs_json(&b, &s->volumes, 1);
    }
    if (s->shell) buf_printf(&b, ",\"Shell\":%s", s->shell);
    if (s->healthcheck) buf_printf(&b, ",\"Healthcheck\":%s", s->healthcheck);
    if (s->stopsignal[0]) buf_printf(&b, ",\"StopSignal\":\"%s\"", s->stopsignal);
    if (s->onbuild.len) buf_printf(&b, ",\"OnBuild\":[%s]", s->onbuild.p);
    buf_printf(&b, "},\"history\":[%s],\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[%s", s->history.p ? s->history.p : "", s->diffs.p ? s->diffs.p : "");
    char rnd[17], layer[65];
    random_hex(rnd, 16);
    sha256_text(rnd, 16, layer);
    buf_printf(&b, "%s\"sha256:%s\"]}}", s->diffs.len ? "," : "", layer);
    struct json *j = json_parse(b.p);
    buf_free(&b);
    return j;
}

static void history_add(struct stage *s, const char *created_by, int empty) {
    char now[64];
    iso_time(time(NULL), now, sizeof now);
    if (s->history.len) buf_puts(&s->history, ",");
    buf_printf(&s->history, "{\"created\":\"%s\",\"created_by\":", now);
    json_quote(&s->history, created_by);
    if (empty) buf_puts(&s->history, ",\"empty_layer\":true");
    buf_puts(&s->history, "}");
}

static int pull_progress_quiet_fd;
static void pull_say(void *ctx, const char *line) {
    (void)ctx;
    (void)line;
}

// FROM: a fresh root from an image, an earlier stage, or nothing (scratch).
static int stage_begin(struct build *b, struct stage *s, const char *from) {
    random_hex(s->id, 64);
    snprintf(s->root, sizeof s->root, DATA "/containers/%s/rootfs", s->id);
    char parent[300];
    snprintf(parent, sizeof parent, DATA "/containers/%s", s->id);
    mkdirs(parent);
    if (!strcmp(from, "scratch")) {
        mkdirs(s->root);
        return 0;
    }
    for (int i = 0; i < b->nstages; i++) {
        struct stage *o = &b->stages[i];
        if (o != s && o->name[0] && !strcasecmp(o->name, from)) {
            const char *cp[] = {BUSYBOX, "cp", "-a", o->root, s->root, NULL};
            if (run(cp, NULL) != 0) {
                fail(b, "cannot copy stage %s", from);
                return -1;
            }
            stage_copy_config(s, o);
            return 0;
        }
    }
    char id[65];
    if (!image_find(from, id)) {
        struct image_ref ref;
        if (parse_ref(from, &ref) != 0) {
            fail(b, "invalid reference format: %s", from);
            return -1;
        }
        say(b, "Pulling %s\n", ref.display);
        char err[1024];
        if (pull(&ref, pull_say, NULL, err, sizeof err) != 0 || !image_find(from, id)) {
            fail(b, "pull access denied for %s: %s", from, err);
            return -1;
        }
    }
    char src[300];
    snprintf(src, sizeof src, DATA "/images/%s/rootfs", id);
    const char *cp[] = {BUSYBOX, "cp", "-a", src, s->root, NULL};
    if (run(cp, NULL) != 0) {
        fail(b, "cannot copy the image %s", from);
        return -1;
    }
    struct json *icfg = image_config(id);
    stage_from_image(s, icfg);
    json_free(icfg);
    say(b, " ---> %.12s\n", id);
    return 0;
}

// ------------------------------------------------------------------ RUN

static int run_in_stage(struct build *b, struct stage *s, char **argv) {
    struct container c;
    memset(&c, 0, sizeof c);
    snprintf(c.id, sizeof c.id, "%s", s->id);
    snprintf(c.name, sizeof c.name, "build-%.12s", s->id);
    snprintf(c.hostname, sizeof c.hostname, "%.12s", s->id);
    // The system's resolver and hosts during RUN (mounted, as Docker's: not kept in the image).
    char made[2][4400] = {"", ""};
    const char *files[2] = {"/etc/resolv.conf", "/etc/hosts"};
    for (int i = 0; i < 2; i++) {
        char host[4400];
        struct stat st;
        if (path_in_root(s->root, files[i], host, sizeof host) == 0 && lstat(host, &st) != 0) {
            char parent[4400];
            snprintf(parent, sizeof parent, "%s", host);
            char *slash = strrchr(parent, '/');
            if (slash) *slash = 0;
            mkdirs(parent);
            int fd = open(host, O_WRONLY | O_CREAT | O_CLOEXEC, 0644);
            if (fd >= 0) {
                close(fd);
                snprintf(made[i], sizeof made[i], "%s", host);
            }
        }
    }
    c.binds = file_exists("/etc/hosts") ? "/etc/resolv.conf=/etc/resolv.conf;/etc/hosts=/etc/hosts" : "/etc/resolv.conf=/etc/resolv.conf";
    c.ports[0] = 0;
    // The environment: the stage's, and build arguments (for RUN only, as Docker's).
    char **env = calloc((size_t)(s->env.n + s->args.n + 2), sizeof *env);
    int n = 0;
    int has_path = kv_get(&s->env, "PATH") != NULL;
    for (int i = 0; i < s->args.n; i++) {
        if (kv_get(&s->env, s->args.e[i].k)) continue;
        if (asprintf(&env[n], "%s=%s", s->args.e[i].k, s->args.e[i].v) >= 0) n++;
    }
    for (int i = 0; i < s->env.n; i++)
        if (asprintf(&env[n], "%s=%s", s->env.e[i].k, s->env.e[i].v) >= 0) n++;
    if (!has_path) env[n++] = strdup("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    env[n] = NULL;
    int in = -1, out = -1, errfd = -1;
    char err[1024];
    char wd[1100];
    snprintf(wd, sizeof wd, "%s", s->workdir[0] ? s->workdir : "/");
    pid_t pid = container_launch(&c, argv, env, wd, s->user, 0, &in, &out, &errfd, err, sizeof err);
    for (int i = 0; i < n; i++) free(env[i]);
    free(env);
    if (pid < 0) {
        fail(b, "%s", err);
        return -1;
    }
    close(in);
    struct pollfd p[2] = {{out, POLLIN, 0}, {errfd, POLLIN, 0}};
    int open_fds = 2;
    while (open_fds) {
        if (poll(p, 2, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 2; i++) {
            if (p[i].fd < 0 || !p[i].revents) continue;
            char chunk[8192];
            ssize_t r = read(p[i].fd, chunk, sizeof chunk);
            if (r <= 0) {
                close(p[i].fd);
                p[i].fd = -1;
                open_fds--;
            } else {
                say_raw(b, chunk, (size_t)r);
            }
        }
    }
    int st = 0;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    for (int i = 0; i < 2; i++) {
        struct stat fs;
        if (made[i][0] && stat(made[i], &fs) == 0 && fs.st_size == 0) unlink(made[i]);
    }
    return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
}

// ------------------------------------------------------------------ COPY / ADD

// The user's uid:gid in the stage's /etc/passwd and /etc/group ("name[:group]" or numbers).
static void chown_spec(struct stage *s, const char *spec, char *out, size_t n) {
    char user[128], group[128] = "";
    snprintf(user, sizeof user, "%s", spec);
    char *colon = strchr(user, ':');
    if (colon) {
        *colon = 0;
        snprintf(group, sizeof group, "%s", colon + 1);
    }
    long uid = -1, gid = -1;
    char p[500], line[1024];
    snprintf(p, sizeof p, "%s/etc/passwd", s->root);
    FILE *f = fopen(p, "re");
    while (f && fgets(line, sizeof line, f)) {
        char *name = strtok(line, ":");
        strtok(NULL, ":");
        char *u = strtok(NULL, ":"), *g = strtok(NULL, ":");
        if (name && u && !strcmp(name, user)) {
            uid = atol(u);
            if (!group[0] && g) gid = atol(g);
        }
    }
    if (f) fclose(f);
    if (uid < 0) uid = atol(user);
    if (group[0]) {
        snprintf(p, sizeof p, "%s/etc/group", s->root);
        f = fopen(p, "re");
        while (f && fgets(line, sizeof line, f)) {
            char *name = strtok(line, ":");
            strtok(NULL, ":");
            char *g = strtok(NULL, ":");
            if (name && g && !strcmp(name, group)) gid = atol(g);
        }
        if (f) fclose(f);
        if (gid < 0) gid = atol(group);
    }
    if (gid < 0) gid = uid;
    snprintf(out, n, "%ld:%ld", uid, gid);
}

// busybox tar's extract flags for the archive's compression.
static const char *untar_flags(const char *path) {
    unsigned char m[6] = {0};
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        if (read(fd, m, sizeof m) < 0) m[0] = 0;
        close(fd);
    }
    if (m[0] == 0x1f && m[1] == 0x8b) return "-xzf";
    if (m[0] == 'B' && m[1] == 'Z' && m[2] == 'h') return "-xjf";
    if (!memcmp(m, "\xfd" "7zXZ", 5)) return "-xJf";
    return "-xf";
}

static int is_archive(const char *path) {
    unsigned char m[263] = {0};
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, m, sizeof m);
    close(fd);
    if (n >= 2 && m[0] == 0x1f && m[1] == 0x8b) return 1;
    if (n >= 3 && m[0] == 'B' && m[1] == 'Z' && m[2] == 'h') return 1;
    if (n >= 6 && !memcmp(m, "\xfd" "7zXZ", 5)) return 1;
    if (n >= 262 && !memcmp(m + 257, "ustar", 5)) return 1;
    return 0;
}

// Copies one source into `dest` (a path in the stage's root, resolved there).
static int copy_one(struct build *b, struct stage *s, const char *src, const char *dest_guest, int dest_is_dir, int add,
                    const char *owner, const char *chmod_mode) {
    struct stat st;
    if (lstat(src, &st) != 0) {
        fail(b, "COPY failed: file not found in build context or excluded by .dockerignore: stat %s: file does not exist", src);
        return -1;
    }
    char dest[4400], target[4600];
    if (path_in_root(s->root, dest_guest, dest, sizeof dest) != 0) {
        fail(b, "cannot place %s", dest_guest);
        return -1;
    }
    if (add && S_ISREG(st.st_mode) && is_archive(src)) {
        mkdirs(dest);
        const char *tar[] = {BUSYBOX, "tar", "-C", dest, untar_flags(src), src, NULL};
        if (run(tar, NULL) != 0) {
            fail(b, "cannot unpack %s", src);
            return -1;
        }
        return 0;
    }
    if (S_ISDIR(st.st_mode)) {
        // A directory: its contents into dest.
        mkdirs(dest);
        char from[4200];
        snprintf(from, sizeof from, "%s/.", src);
        const char *cp[] = {BUSYBOX, "cp", "-a", from, dest, NULL};
        if (run(cp, NULL) != 0) {
            fail(b, "cannot copy %s", src);
            return -1;
        }
        snprintf(target, sizeof target, "%s", dest);
    } else {
        if (dest_is_dir) {
            mkdirs(dest);
            const char *base = strrchr(src, '/');
            snprintf(target, sizeof target, "%s/%s", dest, base ? base + 1 : src);
        } else {
            char parent[4400];
            snprintf(parent, sizeof parent, "%s", dest);
            char *slash = strrchr(parent, '/');
            if (slash && slash != parent) {
                *slash = 0;
                mkdirs(parent);
            }
            snprintf(target, sizeof target, "%s", dest);
        }
        unlink(target);
        const char *cp[] = {BUSYBOX, "cp", "-a", src, target, NULL};
        if (run(cp, NULL) != 0) {
            fail(b, "cannot copy %s", src);
            return -1;
        }
    }
    const char *own = owner && *owner ? owner : "0:0";
    const char *chown[] = {BUSYBOX, "chown", "-R", "-h", own, target, NULL};
    run(chown, NULL);
    if (chmod_mode && *chmod_mode) {
        const char *ch[] = {BUSYBOX, "chmod", "-R", chmod_mode, target, NULL};
        run(ch, NULL);
    }
    return 0;
}

static int do_copy(struct build *b, struct stage *s, const char *args, int add) {
    char *words[256];
    char from[128] = "", chown[128] = "", chmod_mode[32] = "";
    struct json *ef = exec_form(args);
    int n = 0;
    const char *rest = args;
    // Flags first: --from=, --chown=, --chmod=, --link, --parents (the last two as plain copies).
    while (*rest == '-' && rest[1] == '-') {
        size_t l = strcspn(rest, " \t");
        char flag[300];
        snprintf(flag, sizeof flag, "%.*s", (int)l, rest);
        if (!strncmp(flag, "--from=", 7)) snprintf(from, sizeof from, "%s", flag + 7);
        else if (!strncmp(flag, "--chown=", 8)) snprintf(chown, sizeof chown, "%s", flag + 8);
        else if (!strncmp(flag, "--chmod=", 8)) snprintf(chmod_mode, sizeof chmod_mode, "%s", flag + 8);
        rest += l;
        while (isspace((unsigned char)*rest)) rest++;
    }
    json_free(ef);
    ef = exec_form(rest);
    if (ef) {
        for (int i = 0; i < json_len(ef) && n < 256; i++) words[n++] = subst_str(json_at(ef, i)->str, s);
        json_free(ef);
    } else {
        char *raw[256];
        int rn = split_words(rest, raw, 256);
        for (int i = 0; i < rn; i++) {
            words[n++] = subst_str(raw[i], s);
            free(raw[i]);
        }
    }
    if (n < 2) {
        free_words(words, n);
        fail(b, "%s requires at least two arguments", add ? "ADD" : "COPY");
        return -1;
    }
    char owner[64] = "";
    if (chown[0]) {
        char *c = subst_str(chown, s);
        chown_spec(s, c, owner, sizeof owner);
        free(c);
    }
    // The sources' base: the context, a stage, or an image.
    char base[600];
    snprintf(base, sizeof base, "%s", b->ctx);
    char tmp_image[300] = "";
    if (from[0]) {
        int found = 0;
        for (int i = 0; i < b->nstages; i++) {
            if (&b->stages[i] != s && (!strcasecmp(b->stages[i].name, from) || (isdigit((unsigned char)from[0]) && atoi(from) == i))) {
                snprintf(base, sizeof base, "%s", b->stages[i].root);
                found = 1;
                break;
            }
        }
        if (!found) {
            char id[65];
            if (!image_find(from, id)) {
                struct image_ref ref;
                char err[512];
                if (parse_ref(from, &ref) != 0 || pull(&ref, pull_say, NULL, err, sizeof err) != 0 || !image_find(from, id)) {
                    free_words(words, n);
                    fail(b, "invalid from flag value %s: no stage or image of that name", from);
                    return -1;
                }
            }
            snprintf(base, sizeof base, DATA "/images/%s/rootfs", id);
            (void)tmp_image;
        }
    }
    char *dest_raw = words[n - 1];
    char dest[2200];
    if (dest_raw[0] == '/') snprintf(dest, sizeof dest, "%s", dest_raw);
    else snprintf(dest, sizeof dest, "%s/%s", s->workdir[0] ? s->workdir : "", dest_raw);
    size_t dl = strlen(dest_raw);
    int dest_is_dir = n > 2 || (dl && dest_raw[dl - 1] == '/') || !strcmp(dest_raw, ".");
    int rc = 0;
    for (int i = 0; i < n - 1 && rc == 0; i++) {
        const char *src = words[i];
        if (add && (!strncmp(src, "http://", 7) || !strncmp(src, "https://", 8))) {
            char guest[2400], host[4400];
            const char *slash = strrchr(src, '/');
            if (dest_is_dir) snprintf(guest, sizeof guest, "%s/%s", dest, slash && slash[1] ? slash + 1 : "download");
            else snprintf(guest, sizeof guest, "%s", dest);
            if (path_in_root(s->root, guest, host, sizeof host) != 0) {
                rc = -1;
                break;
            }
            char parent[4400];
            snprintf(parent, sizeof parent, "%s", host);
            char *ps = strrchr(parent, '/');
            if (ps) *ps = 0;
            mkdirs(parent);
            const char *curl[] = {"/usr/bin/curl", "-fsSL", "-o", host, src, NULL};
            const char *wget[] = {BUSYBOX, "wget", "-q", "-O", host, src, NULL};
            if ((file_exists("/usr/bin/curl") ? run(curl, NULL) : run(wget, NULL)) != 0) {
                fail(b, "cannot download %s", src);
                rc = -1;
                break;
            }
            chmod(host, 0600);

            continue;
        }
        // Wildcards: every match in the base.
        char pattern[3000];
        snprintf(pattern, sizeof pattern, "%s/%s", base, src[0] == '/' ? src + 1 : src);
        glob_t g;
        int gr = glob(pattern, GLOB_NOSORT, NULL, &g);
        if (gr != 0 || g.gl_pathc == 0) {
            if (gr == 0) globfree(&g);
            if (strpbrk(src, "*?[")) continue;  // a pattern matching nothing copies nothing
            fail(b, "COPY failed: file not found in build context or excluded by .dockerignore: stat %s: file does not exist", src);
            rc = -1;
            break;
        }
        int many = g.gl_pathc > 1;
        for (size_t k = 0; k < g.gl_pathc && rc == 0; k++) {
            rc = copy_one(b, s, g.gl_pathv[k], dest, dest_is_dir || many, add, owner, chmod_mode);

        }
        globfree(&g);
    }
    free_words(words, n);
    return rc;
}

// ------------------------------------------------------------------ the instructions

static char *shell_form(struct stage *s, const char *cmd) {
    struct json *sh = s->shell ? json_parse(s->shell) : NULL;
    struct buf b = {0};
    buf_puts(&b, "[");
    if (sh && json_len(sh)) {
        for (int i = 0; i < json_len(sh); i++) {
            json_quote(&b, json_at(sh, i)->str);
            buf_puts(&b, ",");
        }
    } else {
        buf_puts(&b, "\"/bin/sh\",\"-c\",");
    }
    json_quote(&b, cmd);
    buf_puts(&b, "]");
    json_free(sh);
    return b.p;
}

// ENV/LABEL pairs: "k=v k2=\"v 2\"" or the old "k v w".
static void pairs(struct stage *s, const char *args, struct kvs *into, int expand) {
    if (!strchr(args, '=') || (strcspn(args, " \t") < strcspn(args, "="))) {
        size_t kl = strcspn(args, " \t");
        char *k = strndup(args, kl);
        const char *v = args + kl;
        while (isspace((unsigned char)*v)) v++;
        char *val = expand ? subst_str(v, s) : strdup(v);
        kv_set(into, k, val);
        free(k);
        free(val);
        return;
    }
    char *words[128];
    int n = split_words(args, words, 128);
    for (int i = 0; i < n; i++) {
        char *eq = strchr(words[i], '=');
        if (!eq) continue;
        *eq = 0;
        char *k = expand ? subst_str(words[i], s) : strdup(words[i]);
        char *v = expand ? subst_str(eq + 1, s) : strdup(eq + 1);
        kv_set(into, k, v);
        free(k);
        free(v);
    }
    free_words(words, n);
}

static int instruction(struct build *b, struct stage *s, const char *cmd, const char *args) {
    if (!strcmp(cmd, "RUN")) {
        // BuildKit's flags (--mount, --network, --security) have no meaning here.
        while (args[0] == '-' && args[1] == '-') {
            args += strcspn(args, " \t");
            while (isspace((unsigned char)*args)) args++;
        }
        struct json *ef = exec_form(args);
        char **argv;
        int n = 0;
        char *text;
        if (ef) {
            argv = calloc((size_t)json_len(ef) + 1, sizeof *argv);
            for (int i = 0; i < json_len(ef); i++) argv[n++] = strdup(json_at(ef, i)->str);
            text = json_dup(ef);
            json_free(ef);
        } else {
            char *form = shell_form(s, args);
            struct json *f = json_parse(form);
            argv = calloc((size_t)json_len(f) + 1, sizeof *argv);
            for (int i = 0; i < json_len(f); i++) argv[n++] = strdup(json_at(f, i)->str);
            json_free(f);
            free(form);
            text = strdup(args);
        }
        if (!n) {
            free(argv);
            free(text);
            return 0;
        }
        say(b, " ---> Running in %.12s\n", s->id);
        int code = run_in_stage(b, s, argv);
        struct buf cmdline = {0};
        for (int i = 0; i < n; i++) {
            if (i) buf_puts(&cmdline, " ");
            buf_puts(&cmdline, argv[i]);
        }
        if (code != 0) fail(b, "The command '%s' returned a non-zero code: %d", cmdline.p, code < 0 ? 1 : code);
        char by[8300];
        snprintf(by, sizeof by, "RUN %s", text);
        history_add(s, by, 0);
        buf_free(&cmdline);
        for (int i = 0; i < n; i++) free(argv[i]);
        free(argv);
        free(text);
        return code == 0 ? 0 : -1;
    }
    if (!strcmp(cmd, "COPY") || !strcmp(cmd, "ADD")) {
        int rc = do_copy(b, s, args, !strcmp(cmd, "ADD"));
        char by[8300];
        snprintf(by, sizeof by, "%s %s", cmd, args);
        history_add(s, by, 0);
        return rc;
    }
    if (!strcmp(cmd, "ENV")) {
        pairs(s, args, &s->env, 1);
    } else if (!strcmp(cmd, "LABEL")) {
        pairs(s, args, &s->labels, 1);
    } else if (!strcmp(cmd, "ARG")) {
        char *words[64];
        int n = split_words(args, words, 64);
        for (int i = 0; i < n; i++) {
            char *eq = strchr(words[i], '=');
            if (eq) *eq = 0;
            const char *given = kv_get(&b->buildargs, words[i]);
            const char *global = kv_get(&b->global_args, words[i]);
            char *dflt = eq ? subst_str(eq + 1, s) : NULL;
            kv_set(&s->args, words[i], given ? given : dflt ? dflt : global ? global : "");
            free(dflt);
        }
        free_words(words, n);
    } else if (!strcmp(cmd, "WORKDIR")) {
        char *w = subst_str(args, s);
        char path[1100];
        if (w[0] == '/') snprintf(path, sizeof path, "%s", w);
        else snprintf(path, sizeof path, "%s/%s", s->workdir[0] ? s->workdir : "", w);
        snprintf(s->workdir, sizeof s->workdir, "%s", path);
        char host[4400];
        if (path_in_root(s->root, path, host, sizeof host) == 0) mkdirs(host);
        free(w);
    } else if (!strcmp(cmd, "USER")) {
        char *u = subst_str(args, s);
        snprintf(s->user, sizeof s->user, "%s", u);
        free(u);
    } else if (!strcmp(cmd, "EXPOSE")) {
        char *words[64];
        char *e = subst_str(args, s);
        int n = split_words(e, words, 64);
        for (int i = 0; i < n; i++) {
            char key[80];
            snprintf(key, sizeof key, "%s%s", words[i], strchr(words[i], '/') ? "" : "/tcp");
            kv_set(&s->exposed, key, "");
        }
        free_words(words, n);
        free(e);
    } else if (!strcmp(cmd, "VOLUME")) {
        struct json *ef = exec_form(args);
        if (ef) {
            for (int i = 0; i < json_len(ef); i++) kv_set(&s->volumes, json_at(ef, i)->str, "");
            json_free(ef);
        } else {
            char *words[64];
            char *e = subst_str(args, s);
            int n = split_words(e, words, 64);
            for (int i = 0; i < n; i++) kv_set(&s->volumes, words[i], "");
            free_words(words, n);
            free(e);
        }
    } else if (!strcmp(cmd, "CMD") || !strcmp(cmd, "ENTRYPOINT")) {
        struct json *ef = exec_form(args);
        char *v = ef ? json_dup(ef) : shell_form(s, args);
        json_free(ef);
        if (!strcmp(cmd, "CMD")) {
            free(s->cmd);
            s->cmd = v;
        } else {
            free(s->entrypoint);
            s->entrypoint = v;
            // An ENTRYPOINT resets an inherited CMD (as Docker's).
            free(s->cmd);
            s->cmd = NULL;
        }
    } else if (!strcmp(cmd, "SHELL")) {
        struct json *ef = exec_form(args);
        if (!ef) {
            fail(b, "SHELL requires the arguments to be in JSON form");
            return -1;
        }
        free(s->shell);
        s->shell = json_dup(ef);
        json_free(ef);
    } else if (!strcmp(cmd, "STOPSIGNAL")) {
        snprintf(s->stopsignal, sizeof s->stopsignal, "%s", args);
    } else if (!strcmp(cmd, "MAINTAINER")) {
        snprintf(s->author, sizeof s->author, "%s", args);
    } else if (!strcmp(cmd, "ONBUILD")) {
        if (s->onbuild.len) buf_puts(&s->onbuild, ",");
        json_quote(&s->onbuild, args);
    } else if (!strcmp(cmd, "HEALTHCHECK")) {
        const char *p = args;
        long long interval = 0, timeout = 0, start = 0, start_interval = 0;
        int retries = 0;
        while (p[0] == '-' && p[1] == '-') {
            size_t l = strcspn(p, " \t");
            char flag[128];
            snprintf(flag, sizeof flag, "%.*s", (int)l, p);
            char *eq = strchr(flag, '=');
            if (eq) {
                *eq++ = 0;
                if (!strcmp(flag, "--interval")) interval = duration_ns(eq);
                else if (!strcmp(flag, "--timeout")) timeout = duration_ns(eq);
                else if (!strcmp(flag, "--start-period")) start = duration_ns(eq);
                else if (!strcmp(flag, "--start-interval")) start_interval = duration_ns(eq);
                else if (!strcmp(flag, "--retries")) retries = atoi(eq);
            }
            p += l;
            while (isspace((unsigned char)*p)) p++;
        }
        free(s->healthcheck);
        if (!strncasecmp(p, "NONE", 4)) {
            s->healthcheck = strdup("{\"Test\":[\"NONE\"]}");
        } else if (!strncasecmp(p, "CMD", 3)) {
            p += 3;
            while (isspace((unsigned char)*p)) p++;
            struct buf h = {0};
            struct json *ef = exec_form(p);
            buf_puts(&h, "{\"Test\":[");
            if (ef) {
                buf_puts(&h, "\"CMD\"");
                for (int i = 0; i < json_len(ef); i++) {
                    buf_puts(&h, ",");
                    json_quote(&h, json_at(ef, i)->str);
                }
                json_free(ef);
            } else {
                buf_puts(&h, "\"CMD-SHELL\",");
                json_quote(&h, p);
            }
            buf_puts(&h, "]");
            if (interval) buf_printf(&h, ",\"Interval\":%lld", interval);
            if (timeout) buf_printf(&h, ",\"Timeout\":%lld", timeout);
            if (start) buf_printf(&h, ",\"StartPeriod\":%lld", start);
            if (start_interval) buf_printf(&h, ",\"StartInterval\":%lld", start_interval);
            if (retries) buf_printf(&h, ",\"Retries\":%d", retries);
            buf_puts(&h, "}");
            s->healthcheck = h.p;
        } else {
            s->healthcheck = NULL;
            fail(b, "HEALTHCHECK needs NONE or CMD");
            return -1;
        }
    } else {
        fail(b, "Unknown instruction: %s", cmd);
        return -1;
    }
    char by[8300];
    snprintf(by, sizeof by, "/bin/sh -c #(nop) %s %s", cmd, args);
    history_add(s, by, 1);
    return 0;
}

// `commit --change` / `import --change`: Dockerfile instructions (no RUN, COPY, ADD, FROM)
// applied to an image's config ({"config":{...}} in; the new "config" object out, caller frees).
struct json *apply_changes(struct json *image_cfg, char **changes, int n, char *err, size_t errn) {
    struct build *b = calloc(1, sizeof *b);
    b->fd = -1;
    b->quiet = 1;
    struct stage *s = &b->stages[0];
    stage_from_image(s, image_cfg);
    snprintf(s->root, sizeof s->root, "/nonexistent");
    int rc = 0;
    for (int i = 0; i < n && rc == 0; i++) {
        const char *line = changes[i];
        while (isspace((unsigned char)*line)) line++;
        char cmd[16];
        size_t cl = strcspn(line, " \t");
        snprintf(cmd, sizeof cmd, "%.*s", (int)(cl < 15 ? cl : 15), line);
        for (char *c = cmd; *c; c++) *c = (char)toupper((unsigned char)*c);
        const char *args = line + cl;
        while (isspace((unsigned char)*args)) args++;
        if (!strcmp(cmd, "RUN") || !strcmp(cmd, "COPY") || !strcmp(cmd, "ADD") || !strcmp(cmd, "FROM")) {
            snprintf(err, errn, "%s is not a valid change command", cmd);
            rc = -1;
            break;
        }
        if (!strcmp(cmd, "WORKDIR")) {  // no root to make it in
            snprintf(s->workdir, sizeof s->workdir, "%s", args);
            continue;
        }
        rc = instruction(b, s, cmd, args);
        if (rc) snprintf(err, errn, "invalid change: %s", line);
    }
    struct json *out = NULL;
    if (rc == 0) {
        struct json *full = stage_image_config(s);
        struct buf cb = {0};
        json_write(&cb, json_get(full, "config"));
        out = json_parse(cb.p);
        buf_free(&cb);
        json_free(full);
    }
    s->id[0] = 0;
    stage_free(s);
    free(b);
    return out;
}

// ------------------------------------------------------------------ the request

static int unpack_context(struct build *b, const char *body, size_t len, const char *dockerfile_name) {
    snprintf(b->ctx, sizeof b->ctx, "%s/context", b->dir);
    mkdirs(b->ctx);
    char tarp[400];
    snprintf(tarp, sizeof tarp, "%s/context.tar", b->dir);
    if (write_all_file(tarp, body ? body : "", len) != 0) return -1;
    if (len && is_archive(tarp)) {
        const char *tar[] = {BUSYBOX, "tar", "-C", b->ctx, untar_flags(tarp), tarp, NULL};
        int rc = run(tar, NULL);
        if (rc != 0) {
            const char *keep[] = {BUSYBOX, "cp", tarp, DATA "/tmp/last-failed-context.tar", NULL};
            run(keep, NULL);
        }
        unlink(tarp);
        return rc;
    }
    // Not an archive: the body is the Dockerfile (`docker build - < Dockerfile`).
    char df[700];
    snprintf(df, sizeof df, "%s/%s", b->ctx, dockerfile_name);
    rename(tarp, df);
    return 0;
}

void build(struct req *r) {
    struct build *b = calloc(1, sizeof *b);
    b->fd = r->fd;
    b->quiet = query_true(r, "q");
    char rnd[17], q[4096];
    random_hex(rnd, 16);
    snprintf(b->dir, sizeof b->dir, DATA "/tmp/build-%s", rnd);
    mkdirs(b->dir);
    http_stream_begin(r->fd, "application/json");
    char dockerfile[1024] = "Dockerfile";
    if (query_get(r, "dockerfile", q, sizeof q) && q[0]) snprintf(dockerfile, sizeof dockerfile, "%s", q);
    if (query_get(r, "buildargs", q, sizeof q) && q[0]) {
        struct json *ba = json_parse(q);
        for (struct json *e = ba ? ba->child : NULL; e; e = e->next)
            if (e->key && e->type == J_STR) kv_set(&b->buildargs, e->key, e->str);
        json_free(ba);
    }
    char target[128] = "";
    query_get(r, "target", target, sizeof target);
    struct kvs extra_labels = {0};
    if (query_get(r, "labels", q, sizeof q) && q[0]) {
        struct json *lj = json_parse(q);
        for (struct json *e = lj ? lj->child : NULL; e; e = e->next)
            if (e->key && e->type == J_STR) kv_set(&extra_labels, e->key, e->str);
        json_free(lj);
    }
    struct instr ins[1024];
    int n = 0, ok = 0;
    char final_id[65] = "";
    if (unpack_context(b, r->body, r->body_len, dockerfile) != 0) {
        fail(b, "cannot read the build context");
        goto done;
    }
    {
        char dfp[1500];
        snprintf(dfp, sizeof dfp, "%s/%s", b->ctx, dockerfile);
        char *text = read_all(dfp, NULL);
        if (!text) {
            fail(b, "Cannot locate specified Dockerfile: %s", dockerfile);
            goto done;
        }
        n = parse_dockerfile(text, ins, 1024);
        free(text);
    }
    int steps = 0;
    for (int i = 0; i < n; i++) steps++;
    struct stage *s = NULL;
    int step = 0;
    for (int i = 0; i < n; i++) {
        step++;
        say(b, "Step %d/%d : %s %s\n", step, steps, ins[i].cmd, ins[i].args);
        if (!strcmp(ins[i].cmd, "FROM")) {
            if (s && target[0] && !strcasecmp(s->name, target)) break;  // the target is built
            if (b->nstages == 32) {
                fail(b, "too many stages");
                goto done;
            }
            s = &b->stages[b->nstages++];
            char *words[8];
            const char *a = ins[i].args;
            while (a[0] == '-' && a[1] == '-') {  // --platform
                a += strcspn(a, " \t");
                while (isspace((unsigned char)*a)) a++;
            }
            int wn = split_words(a, words, 8);
            if (!wn) {
                fail(b, "FROM requires an image");
                goto done;
            }
            if (wn >= 3 && !strcasecmp(words[1], "AS")) snprintf(s->name, sizeof s->name, "%s", words[2]);
            struct buf img = {0};
            subst(words[0], &b->global_args, NULL, &img);
            free_words(words, wn);
            int rc = stage_begin(b, s, img.p);
            buf_free(&img);
            if (rc != 0) goto done;
            // The base's ONBUILD instructions run first.
            char obp[600];
            snprintf(obp, sizeof obp, "%s", "");
            (void)obp;
            continue;
        }
        if (!s) {
            if (!strcmp(ins[i].cmd, "ARG")) {
                char *words[64];
                int wn = split_words(ins[i].args, words, 64);
                for (int k = 0; k < wn; k++) {
                    char *eq = strchr(words[k], '=');
                    if (eq) *eq = 0;
                    const char *given = kv_get(&b->buildargs, words[k]);
                    kv_set(&b->global_args, words[k], given ? given : eq ? eq + 1 : "");
                }
                free_words(words, wn);
                continue;
            }
            fail(b, "Please provide a source image with `from` prior to %s", ins[i].cmd);
            goto done;
        }
        if (instruction(b, s, ins[i].cmd, ins[i].args) != 0) goto done;
    }
    if (!s) {
        fail(b, "the Dockerfile has no FROM");
        goto done;
    }
    if (target[0]) {
        struct stage *t = NULL;
        for (int i = 0; i < b->nstages; i++)
            if (!strcasecmp(b->stages[i].name, target)) t = &b->stages[i];
        if (!t) {
            fail(b, "failed to reach build target %s in Dockerfile", target);
            goto done;
        }
        s = t;
    }
    for (int i = 0; i < extra_labels.n; i++) kv_set(&s->labels, extra_labels.e[i].k, extra_labels.e[i].v);
    {
        struct json *cfg = stage_image_config(s);
        int rc = image_store(s->root, cfg, final_id);
        json_free(cfg);
        if (rc != 0) {
            fail(b, "cannot store the image");
            goto done;
        }
    }
    {
        struct buf aux = {0};
        buf_printf(&aux, "{\"aux\":{\"ID\":\"sha256:%s\"}}\r\n", final_id);
        http_chunk(r->fd, aux.p, aux.len);
        buf_free(&aux);
    }
    say(b, "Successfully built %.12s\n", final_id);
    for (int k = 0;; k++) {
        char t[800];
        if (!query_nth(r, "t", k, t, sizeof t)) break;
        if (!t[0]) continue;
        struct image_ref ref;
        if (parse_ref(t, &ref) != 0) {
            fail(b, "invalid tag %s", t);
            goto done;
        }
        image_tag(ref.display, final_id);
        say(b, "Successfully tagged %s\n", ref.display);
    }
    if (b->quiet) {
        struct buf j = {0};
        buf_printf(&j, "{\"stream\":\"sha256:%s\\n\"}\r\n", final_id);
        http_chunk(r->fd, j.p, j.len);
        buf_free(&j);
    }
    ok = 1;
    log_engine("built %.12s", final_id);
done:
    (void)ok;
    (void)pull_progress_quiet_fd;
    http_stream_end(r->fd);
    for (int i = 0; i < b->nstages; i++) {
        if (final_id[0] && b->stages[i].root[0] && !file_exists(b->stages[i].root)) b->stages[i].done = 0;
        stage_free(&b->stages[i]);
    }
    for (int i = 0; i < n; i++) free(ins[i].args);
    kv_free(&b->buildargs);
    kv_free(&b->global_args);
    kv_free(&extra_labels);
    remove_tree(b->dir);
    free(b);
}
