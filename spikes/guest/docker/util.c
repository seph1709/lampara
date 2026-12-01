#define _GNU_SOURCE
#include "engine.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <regex.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <fnmatch.h>
#include <unistd.h>

int run(const char *const argv[], const char *out_path) {
    pid_t pid = fork();
    if (pid < 0) return 127;
    if (pid == 0) {
        int fd = open(out_path ? out_path : "/dev/null", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            dup2(fd, 1);
            if (!out_path) dup2(fd, 2);
        }
        execvp(argv[0], (char *const *)argv);
        _exit(127);
    }
    int st = 0;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
}

int run_capture(const char *const argv[], struct buf *out) {
    int p[2];
    if (pipe(p) != 0) return 127;
    pid_t pid = fork();
    if (pid < 0) return 127;
    if (pid == 0) {
        dup2(p[1], 1);
        int null = open("/dev/null", O_WRONLY);
        if (null >= 0) dup2(null, 2);
        close(p[0]);
        execvp(argv[0], (char *const *)argv);
        _exit(127);
    }
    close(p[1]);
    char tmp[8192];
    ssize_t n;
    while ((n = read(p[0], tmp, sizeof tmp)) > 0) buf_add(out, tmp, (size_t)n);
    close(p[0]);
    int st = 0;
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    if (!out->p) buf_add(out, "", 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
}

char *read_all(const char *path, size_t *len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    struct buf b = {0};
    char tmp[65536];
    ssize_t n;
    while ((n = read(fd, tmp, sizeof tmp)) > 0) buf_add(&b, tmp, (size_t)n);
    close(fd);
    if (!b.p) buf_add(&b, "", 0);
    if (len) *len = b.len;
    return b.p;
}

int write_all_file(const char *path, const char *data, size_t len) {
    char tmp[1100];
    snprintf(tmp, sizeof tmp, "%s.new", path);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    int ok = write_full(fd, data, len) == 0;
    close(fd);
    return ok && rename(tmp, path) == 0 ? 0 : -1;
}

void mkdirs(const char *path) {
    char b[1024];
    snprintf(b, sizeof b, "%s", path);
    for (char *p = b + 1; *p; p++) {
        if (*p == '/') {
            *p = 0;
            mkdir(b, 0755);
            *p = '/';
        }
    }
    mkdir(b, 0755);
}

void remove_tree(const char *path) {
    const char *argv[] = {BUSYBOX, "rm", "-rf", path, NULL};
    run(argv, NULL);
}

int file_exists(const char *path) {
    struct stat st;
    return lstat(path, &st) == 0;
}

void random_hex(char *out, int n) {
    unsigned char raw[64];
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    ssize_t got = fd >= 0 ? read(fd, raw, (size_t)(n + 1) / 2) : -1;
    if (fd >= 0) close(fd);
    for (int i = 0; i < (n + 1) / 2; i++) {
        unsigned v = got > i ? raw[i] : (unsigned)(rand() & 0xff);
        snprintf(out + 2 * i, 3, "%02x", v);
    }
    out[n] = 0;
}

// ------------------------------------------------------------------ SHA-256 (FIPS 180-4)

static const uint32_t K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};

struct sha {
    uint32_t h[8];
    uint64_t total;
    unsigned char block[64];
    size_t used;
};

#define ROR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

static void sha_block(struct sha *s, const unsigned char *p) {
    uint32_t w[64];
    for (int i = 0; i < 16; i++) w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | p[4 * i + 3];
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = ROR(w[i - 15], 7) ^ ROR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROR(w[i - 2], 17) ^ ROR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = s->h[0], b = s->h[1], c = s->h[2], d = s->h[3], e = s->h[4], f = s->h[5], g = s->h[6], h = s->h[7];
    for (int i = 0; i < 64; i++) {
        uint32_t t1 = h + (ROR(e, 6) ^ ROR(e, 11) ^ ROR(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i];
        uint32_t t2 = (ROR(a, 2) ^ ROR(a, 13) ^ ROR(a, 22)) + ((a & b) ^ (a & c) ^ (b & c));
        h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    s->h[0] += a; s->h[1] += b; s->h[2] += c; s->h[3] += d;
    s->h[4] += e; s->h[5] += f; s->h[6] += g; s->h[7] += h;
}

static void sha_init(struct sha *s) {
    static const uint32_t init[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    memcpy(s->h, init, sizeof init);
    s->total = 0;
    s->used = 0;
}

static void sha_update(struct sha *s, const unsigned char *p, size_t n) {
    s->total += n;
    while (n) {
        size_t take = 64 - s->used < n ? 64 - s->used : n;
        memcpy(s->block + s->used, p, take);
        s->used += take;
        p += take;
        n -= take;
        if (s->used == 64) {
            sha_block(s, s->block);
            s->used = 0;
        }
    }
}

static void sha_final(struct sha *s, char out[65]) {
    uint64_t bits = s->total * 8;
    unsigned char pad = 0x80, zero = 0;
    sha_update(s, &pad, 1);
    while (s->used != 56) sha_update(s, &zero, 1);
    unsigned char len[8];
    for (int i = 0; i < 8; i++) len[i] = (unsigned char)(bits >> (56 - 8 * i));
    sha_update(s, len, 8);
    for (int i = 0; i < 8; i++) snprintf(out + 8 * i, 9, "%08x", s->h[i]);
}

void sha256_file(const char *path, char out[65]) {
    struct sha s;
    sha_init(&s);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    unsigned char tmp[65536];
    ssize_t n;
    while (fd >= 0 && (n = read(fd, tmp, sizeof tmp)) > 0) sha_update(&s, tmp, (size_t)n);
    if (fd >= 0) close(fd);
    sha_final(&s, out);
}

void sha256_text(const char *data, size_t len, char out[65]) {
    struct sha s;
    sha_init(&s);
    sha_update(&s, (const unsigned char *)data, len);
    sha_final(&s, out);
}

// Seconds since 1970 of "YYYY-MM-DDTHH:MM:SS..." (UTC), 0 if unreadable (days_from_civil).
long iso_to_epoch(const char *iso) {
    int y, mo, d, h, mi, se;
    if (!iso || sscanf(iso, "%d-%d-%dT%d:%d:%d", &y, &mo, &d, &h, &mi, &se) != 6) return 0;
    y -= mo <= 2;
    long era = (y >= 0 ? y : y - 399) / 400, yoe = y - era * 400;
    long doy = (153 * (mo + (mo > 2 ? -3 : 9)) + 2) / 5 + d - 1, doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return (era * 146097 + doe - 719468) * 86400L + h * 3600L + mi * 60L + se;
}

const char *platform_arch(void) {
    struct utsname u;
    if (uname(&u) == 0 && (!strcmp(u.machine, "x86_64") || !strcmp(u.machine, "amd64"))) return "amd64";
    return "arm64";
}


// UTC calendar fields of `t`, computed here (H. Hinnant's civil_from_days): Android's C library
// loads time zone data even for gmtime_r, and a distribution has none to give it.
static void utc_fields(time_t t, struct tm *tm) {
    long long s = (long long)t, days = s >= 0 ? s / 86400 : -((-s + 86399) / 86400);
    long long rem = s - days * 86400;
    tm->tm_hour = (int)(rem / 3600);
    tm->tm_min = (int)(rem % 3600 / 60);
    tm->tm_sec = (int)(rem % 60);
    tm->tm_wday = (int)((days % 7 + 11) % 7); // 1970-01-01 was a Thursday
    long long z = days + 719468, era = (z >= 0 ? z : z - 146096) / 146097;
    long long doe = z - era * 146097, yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    long long doy = doe - (365 * yoe + yoe / 4 - yoe / 100), mp = (5 * doy + 2) / 153;
    tm->tm_mday = (int)(doy - (153 * mp + 2) / 5 + 1);
    tm->tm_mon = (int)(mp < 10 ? mp + 2 : mp - 10);
    tm->tm_year = (int)(yoe + era * 400 + (tm->tm_mon <= 1)) - 1900;
}

void iso_time(time_t t, char *out, size_t n) {
    struct tm tm;
    utc_fields(t, &tm);
    // Formatted here: Android's strftime looks for time zone data, which a distribution lacks.
    snprintf(out, n, "%04d-%02d-%02dT%02d:%02d:%02d.000000000Z", tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec);
}

void human_ago(time_t t, char *out, size_t n) {
    long d = (long)(time(NULL) - t);
    if (d < 0) d = 0;
    if (d < 2) snprintf(out, n, "Less than a second");
    else if (d < 60) snprintf(out, n, "%ld seconds", d);
    else if (d < 120) snprintf(out, n, "About a minute");
    else if (d < 3600) snprintf(out, n, "%ld minutes", d / 60);
    else if (d < 7200) snprintf(out, n, "About an hour");
    else if (d < 172800) snprintf(out, n, "%ld hours", d / 3600);
    else snprintf(out, n, "%ld days", d / 86400);
}

void log_engine(const char *fmt, ...) {
    char msg[2048], when[32];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    time_t t = time(NULL);
    struct tm tm;
    utc_fields(t, &tm); // UTC: Android's C library finds no time zone data inside a distribution
    snprintf(when, sizeof when, "%02d:%02d:%02d", tm.tm_hour, tm.tm_min, tm.tm_sec);
    fprintf(stderr, "%s lampara-docker: %s\n", when, msg);
    fflush(stderr);
}

int filter_values(const struct json *filters, const char *key, const char **out, int max) {
    struct json *f = json_get(filters, key);
    int n = 0;
    for (struct json *v = f ? f->child : NULL; v && n < max; v = v->next) {
        if (f->type == J_OBJ && v->key && (v->type != J_BOOL || v->boolean)) out[n++] = v->key;
        else if (f->type == J_ARR && v->type == J_STR) out[n++] = v->str;
    }
    return n;
}

// Values for one key are alternatives; `value` matches one of them (glob patterns allowed).
int filter_match(const struct json *filters, const char *key, const char *value) {
    const char *vals[32];
    int n = filter_values(filters, key, vals, 32);
    if (!n) return 1;
    for (int i = 0; i < n; i++) {
        if (value && (!strcmp(vals[i], value) || fnmatch(vals[i], value, 0) == 0)) return 1;
    }
    return 0;
}

// label=key or label=key=value: every one given must hold.
int labels_match(const struct json *filters, const struct json *labels) {
    const char *vals[32];
    int n = filter_values(filters, "label", vals, 32);
    for (int i = 0; i < n; i++) {
        char key[512];
        const char *eq = strchr(vals[i], '=');
        snprintf(key, sizeof key, "%.*s", eq ? (int)(eq - vals[i]) : (int)strlen(vals[i]), vals[i]);
        const char *have = json_str(labels, key);
        if (!have || (eq && strcmp(have, eq + 1))) return 0;
    }
    return 1;
}

// Docker's name filters: each value a regular expression (as moby's filters.Match); 1 when
// none is given. A value that is no valid expression matches as a substring.
int filter_regex(const struct json *filters, const char *key, const char *value) {
    const char *v[32];
    int n = filter_values(filters, key, v, 32);
    if (!n) return 1;
    for (int i = 0; i < n; i++) {
        regex_t re;
        if (regcomp(&re, v[i], REG_EXTENDED | REG_NOSUB) == 0) {
            int hit = !regexec(&re, value, 0, NULL, 0);
            regfree(&re);
            if (hit) return 1;
        } else if (strstr(value, v[i])) {
            return 1;
        }
    }
    return 0;
}
