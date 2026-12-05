// Pulling images from registries: names, tokens, manifests (lists and single), layers checked
// against their digests and unpacked with OCI whiteouts. HTTPS goes through the system's curl,
// which verifies certificates; a system without it gets it from its own package manager
// (ensure_curl). Never busybox wget: its TLS checks no certificate ("TLS certificate validation
// not implemented"), and against some of Docker Hub's servers it failed ("bad MAC"), which a
// pull reported as "pull access denied".
#define _GNU_SOURCE
#include "engine.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define MANIFEST_TYPES "application/vnd.oci.image.index.v1+json,application/vnd.docker.distribution.manifest.list.v2+json," \
                       "application/vnd.docker.distribution.manifest.v2+json,application/vnd.oci.image.manifest.v1+json"

int parse_ref(const char *text, struct image_ref *ref) {
    memset(ref, 0, sizeof *ref);
    char s[1200];
    snprintf(s, sizeof s, "%s", text);
    char *at = strchr(s, '@');
    if (at) {
        *at = 0;
        snprintf(ref->digest, sizeof ref->digest, "%s", at + 1);
    }
    // A registry is a first component with a dot or a port, or "localhost".
    char *slash = strchr(s, '/');
    char *rest = s;
    if (slash && (memchr(s, '.', (size_t)(slash - s)) || memchr(s, ':', (size_t)(slash - s)) || !strncmp(s, "localhost/", 10))) {
        *slash = 0;
        snprintf(ref->registry, sizeof ref->registry, "%s", s);
        rest = slash + 1;
    } else {
        snprintf(ref->registry, sizeof ref->registry, "registry-1.docker.io");
    }
    if (!strcmp(ref->registry, "docker.io") || !strcmp(ref->registry, "index.docker.io")) snprintf(ref->registry, sizeof ref->registry, "registry-1.docker.io");
    char *colon = strrchr(rest, ':');
    if (colon && !strchr(colon, '/')) {
        *colon = 0;
        snprintf(ref->tag, sizeof ref->tag, "%s", colon + 1);
    } else if (!ref->digest[0]) {
        snprintf(ref->tag, sizeof ref->tag, "latest");
    }
    if (!*rest) return -1;
    int hub = !strcmp(ref->registry, "registry-1.docker.io");
    if (hub && !strchr(rest, '/')) snprintf(ref->repo, sizeof ref->repo, "library/%s", rest);
    else snprintf(ref->repo, sizeof ref->repo, "%s", rest);
    const char *shown = hub && !strncmp(ref->repo, "library/", 8) ? ref->repo + 8 : ref->repo;
    if (hub) snprintf(ref->display, sizeof ref->display, "%s", shown);
    else snprintf(ref->display, sizeof ref->display, "%s/%s", ref->registry, ref->repo);
    size_t l = strlen(ref->display);
    if (ref->tag[0]) snprintf(ref->display + l, sizeof ref->display - l, ":%s", ref->tag);
    else snprintf(ref->display + l, sizeof ref->display - l, "@%s", ref->digest);
    return 0;
}

static int have_curl(void) {
    return access("/usr/bin/curl", X_OK) == 0 || access("/bin/curl", X_OK) == 0;
}

/// curl, installed with the system's own package manager when missing (the engine is root):
/// minimal images (Ubuntu Base, Alpine, Kali's, Void's, Chimera's) have none, and Docker's own
/// packages need none, since dockerd downloads by itself. Once, even when compose pulls several
/// images at once.
static int ensure_curl(void (*progress)(void *, const char *), void *ctx) {
    static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
    if (have_curl()) return 1;
    pthread_mutex_lock(&lock);
    if (!have_curl()) {
        if (progress) progress(ctx, "{\"status\":\"Installing curl, which Lampara's engine downloads with\"}\r\n");
        log_engine("installing curl with the system's package manager");
        const char *sh =
            "if command -v apt-get >/dev/null; then export DEBIAN_FRONTEND=noninteractive;"
            "  apt-get install -y -q --no-install-recommends curl ca-certificates ||"
            "  { apt-get update -q && apt-get install -y -q --no-install-recommends curl ca-certificates; };"
            "elif command -v apk >/dev/null; then apk add curl ca-certificates </dev/null;"
            "elif command -v dnf >/dev/null; then dnf install -y -q curl;"
            "elif command -v pacman >/dev/null; then pacman -S --noconfirm --needed curl;"
            "elif command -v zypper >/dev/null; then zypper -n -q in curl;"
            "elif command -v xbps-install >/dev/null; then xbps-install -Sy curl;"
            "fi";
        const char *argv[] = {"/bin/sh", "-c", sh, NULL};
        run(argv, NULL);
        log_engine(have_curl() ? "curl installed" : "curl could not be installed");
    }
    pthread_mutex_unlock(&lock);
    return have_curl();
}

#define NEEDS_CURL "downloading images needs curl, and it could not be installed (is the phone online?): install it with the system's package manager (sudo apt install curl, sudo apk add curl, ...)"

// A temporary file of this call's own: compose pulls several images at once, and fixed names
// (token.json, manifest.json, a shared layer's blob) were overwritten and removed under each
// other ("manifest ... not found (HTTP 0)").
static void tmp_file(char *out, size_t n, const char *what) {
    char rnd[17];
    random_hex(rnd, 16);
    snprintf(out, n, DATA "/tmp/%s-%s", what, rnd);
}

static pthread_mutex_t pulls_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t pulls_done = PTHREAD_COND_INITIALIZER;
static char pulling[64][65];

static void pull_begin(const char *id) {
    pthread_mutex_lock(&pulls_lock);
    for (;;) {
        int busy = 0, free_slot = -1;
        for (int i = 0; i < 64; i++) {
            if (!strcmp(pulling[i], id)) busy = 1;
            if (!pulling[i][0] && free_slot < 0) free_slot = i;
        }
        if (!busy && free_slot >= 0) {
            snprintf(pulling[free_slot], 65, "%s", id);
            break;
        }
        pthread_cond_wait(&pulls_done, &pulls_lock);
    }
    pthread_mutex_unlock(&pulls_lock);
}

static void pull_end(const char *id) {
    pthread_mutex_lock(&pulls_lock);
    for (int i = 0; i < 64; i++)
        if (!strcmp(pulling[i], id)) pulling[i][0] = 0;
    pthread_cond_broadcast(&pulls_done);
    pthread_mutex_unlock(&pulls_lock);
}

// ------------------------------------------------------------------ credentials

// The credentials of the request being served (X-Registry-Auth), per thread.
static __thread char cred_user[256], cred_pass[1024];

static int b64_value(int c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+' || c == '-') return 62;
    if (c == '/' || c == '_') return 63;
    return -1;
}

static size_t b64_decode(const char *in, char *out, size_t n) {
    size_t o = 0;
    unsigned acc = 0;
    int bits = 0;
    for (const char *p = in; *p && o + 1 < n; p++) {
        int v = b64_value((unsigned char)*p);
        if (v < 0) continue;
        acc = acc << 6 | (unsigned)v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out[o++] = (char)(acc >> bits & 0xff);
        }
    }
    out[o] = 0;
    return o;
}

static void b64_encode(const char *in, size_t n, char *out, size_t on) {
    static const char T[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t o = 0;
    for (size_t i = 0; i < n && o + 5 < on; i += 3) {
        unsigned v = (unsigned char)in[i] << 16 | (i + 1 < n ? (unsigned char)in[i + 1] << 8 : 0) | (i + 2 < n ? (unsigned char)in[i + 2] : 0);
        out[o++] = T[v >> 18 & 63];
        out[o++] = T[v >> 12 & 63];
        out[o++] = i + 1 < n ? T[v >> 6 & 63] : '=';
        out[o++] = i + 2 < n ? T[v & 63] : '=';
    }
    out[o] = 0;
}

// X-Registry-Auth: base64 of {"username","password","serveraddress"} (or NULL/"" for none).
void registry_use_auth(const char *header) {
    cred_user[0] = cred_pass[0] = 0;
    if (!header || !*header) return;
    char text[4096];
    b64_decode(header, text, sizeof text);
    struct json *j = json_parse(text);
    const char *u = json_str(j, "username"), *p = json_str(j, "password");
    if (u && p) {
        snprintf(cred_user, sizeof cred_user, "%s", u);
        snprintf(cred_pass, sizeof cred_pass, "%s", p);
    }
    json_free(j);
}

// A curl config file holding the credentials (never on a command line, where /proc shows
// them), or "" without credentials. The caller removes it.
static void creds_file(char *path, size_t n) {
    path[0] = 0;
    if (!cred_user[0]) return;
    char rnd[17];
    random_hex(rnd, 16);
    snprintf(path, n, DATA "/tmp/cred-%s", rnd);
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) {
        path[0] = 0;
        return;
    }
    struct buf b = {0};
    buf_puts(&b, "user = \"");
    for (const char *p = cred_user; *p; p++) {
        if (*p == '"' || *p == '\\') buf_puts(&b, "\\");
        buf_add(&b, p, 1);
    }
    buf_puts(&b, ":");
    for (const char *p = cred_pass; *p; p++) {
        if (*p == '"' || *p == '\\') buf_puts(&b, "\\");
        buf_add(&b, p, 1);
    }
    buf_puts(&b, "\"\n");
    if (write_full(fd, b.p, b.len) != 0) path[0] = 0;
    close(fd);
    buf_free(&b);
}

// GET url into `out` (a file). Returns the HTTP status (0 on a transport failure). With
// `auth_header`, the response's WWW-Authenticate value (curl only).
static int fetch_as(const char *url, const char *token, const char *accept, const char *out, char *auth_header, size_t an, const char *config);

static int fetch(const char *url, const char *token, const char *accept, const char *out, char *auth_header, size_t an) {
    return fetch_as(url, token, accept, out, auth_header, an, NULL);
}

// With `config`: a curl config file (credentials).
static int fetch_as(const char *url, const char *token, const char *accept, const char *out, char *auth_header, size_t an, const char *config) {
    char auth[8300] = "", acc[1024] = "", hdrs[600], code_path[600];
    if (token && !strncmp(token, "Basic ", 6)) snprintf(auth, sizeof auth, "Authorization: %s", token);
    else if (token && *token) snprintf(auth, sizeof auth, "Authorization: Bearer %s", token);
    if (accept) snprintf(acc, sizeof acc, "Accept: %s", accept);
    snprintf(hdrs, sizeof hdrs, "%s.headers", out);
    snprintf(code_path, sizeof code_path, "%s.code", out);
    if (have_curl()) {
        const char *argv[24];
        int n = 0;
        argv[n++] = "curl";
        argv[n++] = "-sSL";
        argv[n++] = "--retry";
        argv[n++] = "3";
        argv[n++] = "-o";
        argv[n++] = out;
        argv[n++] = "-D";
        argv[n++] = hdrs;
        argv[n++] = "-w";
        argv[n++] = "%{http_code}";
        if (auth[0]) { argv[n++] = "-H"; argv[n++] = auth; }
        if (acc[0]) { argv[n++] = "-H"; argv[n++] = acc; }
        if (config && *config) { argv[n++] = "-K"; argv[n++] = config; }
        argv[n++] = url;
        argv[n] = NULL;
        run(argv, code_path);
        char *c = read_all(code_path, NULL);
        int code = c ? atoi(c) : 0;
        free(c);
        unlink(code_path);
        if (auth_header && an) {
            auth_header[0] = 0;
            char *h = read_all(hdrs, NULL);
            char *w = h ? strcasestr(h, "\nwww-authenticate:") : NULL;
            if (w) {
                w += 18;
                while (*w == ' ') w++;
                size_t len = strcspn(w, "\r\n");
                snprintf(auth_header, an, "%.*s", (int)len, w);
            }
            free(h);
        }
        unlink(hdrs);
        return code;
    }
    return -2;  // no curl: nothing downloads without checking certificates
}

static void attr(const char *header, const char *name, char *out, size_t n) {
    out[0] = 0;
    char key[64];
    snprintf(key, sizeof key, "%s=\"", name);
    const char *p = strcasestr(header, key);
    if (!p) return;
    p += strlen(key);
    size_t len = strcspn(p, "\"");
    snprintf(out, n, "%.*s", (int)len, p);
}

// An anonymous pull token for the repository, or "" when the registry needs none.
static void get_token(const struct image_ref *ref, const char *challenge, char *token, size_t n) {
    token[0] = 0;
    char realm[512] = "", service[256] = "", url[2048], tmp[300];
    tmp_file(tmp, sizeof tmp, "token");
    if (!strcmp(ref->registry, "registry-1.docker.io")) {
        snprintf(realm, sizeof realm, "https://auth.docker.io/token");
        snprintf(service, sizeof service, "registry.docker.io");
    } else if (challenge && *challenge) {
        attr(challenge, "realm", realm, sizeof realm);
        attr(challenge, "service", service, sizeof service);
    } else if (!strcmp(ref->registry, "ghcr.io")) {
        snprintf(realm, sizeof realm, "https://ghcr.io/token");
        snprintf(service, sizeof service, "ghcr.io");
    }
    if (challenge && !strncasecmp(challenge, "Basic", 5) && cred_user[0]) {
        // A registry with plain Basic auth: the credentials themselves on every request.
        char pair[1300];
        int l = snprintf(pair, sizeof pair, "%s:%s", cred_user, cred_pass);
        snprintf(token, n, "Basic ");
        b64_encode(pair, (size_t)l, token + 6, n - 6);
        return;
    }
    if (!realm[0]) return;
    snprintf(url, sizeof url, "%s?service=%s&scope=repository:%s:pull", realm, service, ref->repo);
    char cfg[300];
    creds_file(cfg, sizeof cfg);
    int code = fetch_as(url, NULL, NULL, tmp, NULL, 0, cfg);
    if (cfg[0]) unlink(cfg);
    if (code != 200) return;
    char *text = read_all(tmp, NULL);
    unlink(tmp);
    struct json *j = json_parse(text);
    const char *t = json_str(j, "token");
    if (!t) t = json_str(j, "access_token");
    if (t) snprintf(token, n, "%s", t);
    json_free(j);
    free(text);
}

static void say(void (*progress)(void *, const char *), void *ctx, const char *id, const char *status) {
    struct buf b = {0};
    buf_puts(&b, "{\"status\":");
    json_quote(&b, status);
    if (id) {
        buf_puts(&b, ",\"id\":");
        json_quote(&b, id);
    }
    buf_puts(&b, "}\r\n");
    progress(ctx, b.p);
    buf_free(&b);
}

// Downloads a blob to `path` and checks its digest.
static int get_blob(const struct image_ref *ref, const char *token, const char *digest, const char *path, char *err, size_t errn) {
    char url[2048];
    snprintf(url, sizeof url, "https://%s/v2/%s/blobs/%s", ref->registry, ref->repo, digest);
    int code = fetch(url, token, NULL, path, NULL, 0);
    if (code != 200) {
        snprintf(err, errn, "downloading %s failed (HTTP %d)", digest, code);
        return -1;
    }
    if (strncmp(digest, "sha256:", 7) != 0) {
        snprintf(err, errn, "unsupported digest %s", digest);
        return -1;
    }
    char got[65];
    sha256_file(path, got);
    if (strcmp(got, digest + 7) != 0) {
        snprintf(err, errn, "%s does not match its digest (got sha256:%s): not the published image", digest, got);
        return -1;
    }
    return 0;
}

// Unpacks one layer into `root`, applying whiteouts: ".wh.NAME" deletes NAME from the layers
// below; ".wh..wh..opq" empties its directory of them (untar.c).
int unpack_layer(const char *blob, const char *root, const char *media, char *err, size_t errn) {
    if (strstr(media, "zstd")) {
        // Decompressed first, then unpacked as a plain tar.
        char plain[700];
        snprintf(plain, sizeof plain, "%s.tar", blob);
        if (unzstd_file(blob, plain, err, errn) != 0) {
            unlink(plain);
            return -1;
        }
        int rc = unpack_layer(plain, root, "tar", err, errn);
        unlink(plain);
        return rc;
    }
    if (!strstr(media, "gzip")) {
        int fd = open(blob, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            snprintf(err, errn, "cannot read a layer");
            return -1;
        }
        int rc = untar_fd(fd, root, err, errn);
        close(fd);
        return rc;
    }
    // gzip: busybox's decoder, its output read as it comes.
    int p[2];
    if (pipe2(p, O_CLOEXEC) != 0) {
        snprintf(err, errn, "cannot unpack a layer: %s", strerror(errno));
        return -1;
    }
    pid_t pid = fork();
    if (pid == 0) {
        dup2(p[1], 1);
        const char *argv[] = {BUSYBOX, "gzip", "-dc", blob, NULL};
        execv(argv[0], (char *const *)argv);
        _exit(127);
    }
    close(p[1]);
    if (pid < 0) {
        close(p[0]);
        snprintf(err, errn, "cannot unpack a layer: %s", strerror(errno));
        return -1;
    }
    int rc = untar_fd(p[0], root, err, errn);
    close(p[0]);  // a decoder still writing (padding after the archive's end) stops here
    int st = 0;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {
    }
    if (rc == 0 && WIFEXITED(st) && WEXITSTATUS(st) != 0) {
        snprintf(err, errn, "a layer is not a valid gzip archive");
        return -1;
    }
    return rc;
}

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

int pull(const struct image_ref *ref, void (*progress)(void *, const char *), void *ctx, char *err, size_t errn) {
    mkdirs(DATA "/tmp");
    char token[8192], challenge[1024] = "", url[2048], mpath[300];
    tmp_file(mpath, sizeof mpath, "manifest");
    const char *what = ref->tag[0] ? ref->tag : ref->digest;
    char msg[800];
    snprintf(msg, sizeof msg, "Pulling from %s", ref->repo);
    say(progress, ctx, what, msg);
    if (!ensure_curl(progress, ctx)) {
        snprintf(err, errn, NEEDS_CURL);
        return -1;
    }
    get_token(ref, NULL, token, sizeof token);
    snprintf(url, sizeof url, "https://%s/v2/%s/manifests/%s", ref->registry, ref->repo, ref->digest[0] ? ref->digest : ref->tag);
    int code = fetch(url, token, MANIFEST_TYPES, mpath, challenge, sizeof challenge);
    if (code == 401 && !token[0]) {
        get_token(ref, challenge, token, sizeof token);
        code = fetch(url, token, MANIFEST_TYPES, mpath, NULL, 0);
    }
    if (code != 200) {
        unlink(mpath);
        if (code == 0) snprintf(err, errn, "cannot reach the registry for %s (no answer: check the network)", ref->display);
        else snprintf(err, errn, code == 404 || code == 401 ? "pull access denied for %s, repository does not exist or may require 'docker login'"
                                                             : "manifest for %s not found (HTTP %d)", ref->display, code);
        return -1;
    }
    char *text = read_all(mpath, NULL);
    unlink(mpath);
    struct json *m = json_parse(text);
    free(text);
    if (!m) {
        snprintf(err, errn, "the registry sent an unreadable manifest");
        return -1;
    }
    // A list: the manifest for this device's platform.
    struct json *list = json_get(m, "manifests");
    if (list) {
        const char *want = platform_arch(), *pick = NULL;
        for (int i = 0; i < json_len(list); i++) {
            struct json *e = json_at(list, i), *p = json_get(e, "platform");
            const char *os = json_str(p, "os"), *arch = json_str(p, "architecture");
            if (os && arch && !strcmp(os, "linux") && !strcmp(arch, want)) {
                pick = json_str(e, "digest");
                break;
            }
        }
        if (!pick) {
            json_free(m);
            snprintf(err, errn, "no matching manifest for linux/%s in the manifest list entries", want);
            return -1;
        }
        char digest[100];
        snprintf(digest, sizeof digest, "%s", pick);
        json_free(m);
        snprintf(url, sizeof url, "https://%s/v2/%s/manifests/%s", ref->registry, ref->repo, digest);
        if (fetch(url, token, MANIFEST_TYPES, mpath, NULL, 0) != 200) {
            unlink(mpath);
            snprintf(err, errn, "manifest %s could not be fetched", digest);
            return -1;
        }
        text = read_all(mpath, NULL);
        unlink(mpath);
        m = json_parse(text);
        free(text);
    }
    struct json *cfg = json_get(m, "config"), *layers = json_get(m, "layers");
    const char *cfg_digest = json_str(cfg, "digest");
    if (!cfg_digest || !layers) {
        json_free(m);
        snprintf(err, errn, "the manifest names no config or layers (schema 1 images are not supported)");
        return -1;
    }
    char id[65];
    snprintf(id, sizeof id, "%s", cfg_digest + 7);
    char dir[300], root[400], cpath[400];
    snprintf(dir, sizeof dir, DATA "/images/%s", id);
    snprintf(root, sizeof root, "%s/rootfs", dir);
    snprintf(cpath, sizeof cpath, "%s/config.json", dir);
    if (file_exists(cpath)) {
        json_free(m);
        image_tag(ref->display, id);
        snprintf(msg, sizeof msg, "Digest: sha256:%s", id);
        say(progress, ctx, NULL, msg);
        snprintf(msg, sizeof msg, "Status: Image is up to date for %s", ref->display);
        say(progress, ctx, NULL, msg);
        return 0;
    }
    // One pull of an image at a time: compose pulls services that share an image together,
    // and a pull a client left keeps going when it asks again. Both used the same staging
    // directory and removed each other's files (curl: "write error", "cannot store").
    pull_begin(id);
    if (file_exists(cpath)) {  // the other pull stored it meanwhile
        pull_end(id);
        json_free(m);
        image_tag(ref->display, id);
        snprintf(msg, sizeof msg, "Status: Downloaded newer image for %s", ref->display);
        say(progress, ctx, NULL, msg);
        return 0;
    }
    char work[400];
    snprintf(work, sizeof work, "%s.partial", dir);
    remove_tree(work);
    mkdirs(work);
    char wroot[500], wcfg[500];
    snprintf(wroot, sizeof wroot, "%s/rootfs", work);
    snprintf(wcfg, sizeof wcfg, "%s/config.json", work);
    mkdirs(wroot);
    if (get_blob(ref, token, cfg_digest, wcfg, err, errn) != 0) {
        json_free(m);
        remove_tree(work);
        pull_end(id);
        return -1;
    }
    double total = 0;
    for (int i = 0; i < json_len(layers); i++) {
        struct json *l = json_at(layers, i);
        const char *d = json_str(l, "digest"), *media = json_str(l, "mediaType");
        if (!d) continue;
        total += json_num(l, "size", 0);
        char shortid[13];
        snprintf(shortid, sizeof shortid, "%.12s", d + 7);
        say(progress, ctx, shortid, "Pulling fs layer");
        char blob[600];
        char rnd[17];
        random_hex(rnd, 16);
        snprintf(blob, sizeof blob, DATA "/tmp/%s-%s", d + 7, rnd);
        say(progress, ctx, shortid, "Downloading");
        long long t0 = now_ms();
        if (get_blob(ref, token, d, blob, err, errn) != 0) {
            unlink(blob);
            json_free(m);
            remove_tree(work);
            pull_end(id);
            return -1;
        }
        say(progress, ctx, shortid, "Verifying Checksum");
        say(progress, ctx, shortid, "Download complete");
        say(progress, ctx, shortid, "Extracting");
        long long t1 = now_ms();
        int rc = unpack_layer(blob, wroot, media ? media : "gzip", err, errn);
        unlink(blob);
        log_engine("pull %s layer %s: %.1f MB, downloaded in %.1f s, unpacked in %.1f s", ref->display, shortid,
                   json_num(l, "size", 0) / 1048576.0, (t1 - t0) / 1000.0, (now_ms() - t1) / 1000.0);
        if (rc != 0) {
            json_free(m);
            remove_tree(work);
            pull_end(id);
            return -1;
        }
        say(progress, ctx, shortid, "Pull complete");
    }
    char info[256];
    int n = snprintf(info, sizeof info, "{\"Size\":%.0f,\"Pulled\":%ld}\n", total, (long)time(NULL));
    char ipath[500];
    snprintf(ipath, sizeof ipath, "%s/info.json", work);
    write_all_file(ipath, info, (size_t)n);
    json_free(m);
    remove_tree(dir);
    if (rename(work, dir) != 0) {
        snprintf(err, errn, "cannot store the image");
        remove_tree(work);
        pull_end(id);
        return -1;
    }
    image_tag(ref->display, id);
    snprintf(msg, sizeof msg, "Digest: sha256:%s", id);
    say(progress, ctx, NULL, msg);
    snprintf(msg, sizeof msg, "Status: Downloaded newer image for %s", ref->display);
    say(progress, ctx, NULL, msg);
    pull_end(id);
    return 0;
}

// POST /auth: checks the credentials against the registry (its token service, or Basic auth).
int registry_login(const char *user, const char *pass, const char *server, char *err, size_t errn) {
    snprintf(cred_user, sizeof cred_user, "%s", user ? user : "");
    snprintf(cred_pass, sizeof cred_pass, "%s", pass ? pass : "");
    if (!have_curl()) {
        snprintf(err, errn, "logging in to a registry needs curl in this system (apt install curl, or your system's package)");
        return 500;
    }
    char host[512] = "registry-1.docker.io";
    if (server && *server && !strstr(server, "index.docker.io") && !strstr(server, "docker.io")) {
        const char *s = strstr(server, "://") ? strstr(server, "://") + 3 : server;
        snprintf(host, sizeof host, "%.*s", (int)strcspn(s, "/"), s);
    }
    char url[1024], challenge[1024] = "", tmp[300];
    tmp_file(tmp, sizeof tmp, "login");
    mkdirs(DATA "/tmp");
    int code;
    if (!strcmp(host, "registry-1.docker.io")) {
        snprintf(url, sizeof url, "https://auth.docker.io/token?service=registry.docker.io&account=%s", cred_user);
        char cfg[300];
        creds_file(cfg, sizeof cfg);
        code = fetch_as(url, NULL, NULL, tmp, NULL, 0, cfg);
        if (cfg[0]) unlink(cfg);
    } else {
        snprintf(url, sizeof url, "https://%s/v2/", host);
        code = fetch(url, NULL, NULL, tmp, challenge, sizeof challenge);
        if (code == 401) {
            struct image_ref ref = {0};
            snprintf(ref.registry, sizeof ref.registry, "%s", host);
            char token[8192];
            get_token(&ref, challenge, token, sizeof token);
            code = token[0] ? fetch(url, token, NULL, tmp, NULL, 0) : 401;
        }
    }
    unlink(tmp);
    cred_user[0] = cred_pass[0] = 0;
    if (code == 200) return 200;
    if (code == 401 || code == 403) snprintf(err, errn, "Get \"https://%s/v2/\": unauthorized: incorrect username or password", host);
    else snprintf(err, errn, "cannot reach the registry %s (status %d)", host, code);
    return 401;
}

// GET /images/search: Docker Hub's search, as Docker's results.
int registry_search(const char *term, int limit, struct buf *out, char *err, size_t errn) {
    char url[1200], enc[600], tmp[300];
    tmp_file(tmp, sizeof tmp, "search");
    size_t k = 0;
    for (const char *p = term; *p && k + 4 < sizeof enc; p++) {
        if (isalnum((unsigned char)*p) || strchr("-_.~", *p)) enc[k++] = *p;
        else k += (size_t)snprintf(enc + k, sizeof enc - k, "%%%02X", (unsigned char)*p);
    }
    enc[k] = 0;
    snprintf(url, sizeof url, "https://index.docker.io/v1/search?q=%s&n=%d", enc, limit > 0 ? limit : 25);
    mkdirs(DATA "/tmp");
    if (!ensure_curl(NULL, NULL)) {
        snprintf(err, errn, NEEDS_CURL);
        return 500;
    }
    if (fetch(url, NULL, NULL, tmp, NULL, 0) != 200) {
        unlink(tmp);
        snprintf(err, errn, "cannot reach Docker Hub's search");
        return 500;
    }
    char *text = read_all(tmp, NULL);
    unlink(tmp);
    struct json *j = json_parse(text);
    free(text);
    struct json *res = json_get(j, "results");
    buf_puts(out, "[");
    for (int i = 0; i < json_len(res) && (limit <= 0 || i < limit); i++) {
        struct json *e = json_at(res, i);
        if (i) buf_puts(out, ",");
        buf_puts(out, "{\"name\":");
        json_quote(out, json_str(e, "name") ? json_str(e, "name") : "");
        buf_puts(out, ",\"description\":");
        json_quote(out, json_str(e, "description") ? json_str(e, "description") : "");
        buf_printf(out, ",\"star_count\":%.0f,\"is_official\":%s,\"is_automated\":%s}", json_num(e, "star_count", 0),
                   json_bool(e, "is_official", 0) ? "true" : "false", json_bool(e, "is_automated", 0) ? "true" : "false");
    }
    buf_puts(out, "]");
    json_free(j);
    return 200;
}
