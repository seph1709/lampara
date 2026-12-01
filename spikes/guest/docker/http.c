#define _GNU_SOURCE
#include "engine.h"

#include <ctype.h>
#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <unistd.h>

int write_full(int fd, const void *data, size_t len) {
    const char *p = data;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

// Reads one request. Keeps unread bytes of the connection in a small per-thread buffer, so a
// client that pipelines (or a body that arrives with the headers) loses nothing.
static __thread char pend[65536];
static __thread size_t npend;

static ssize_t fill(int fd) {
    if (npend == sizeof pend) return -1;
    ssize_t n;
    do n = read(fd, pend + npend, sizeof pend - npend);
    while (n < 0 && errno == EINTR);
    if (n > 0) npend += (size_t)n;
    return n;
}

static void take(char *out, size_t n) {
    if (out) memcpy(out, pend, n);
    memmove(pend, pend + n, npend - n);
    npend -= n;
}

static void url_decode(char *s) {
    char *o = s;
    for (char *p = s; *p; p++) {
        if (*p == '%' && isxdigit((unsigned char)p[1]) && isxdigit((unsigned char)p[2])) {
            char h[3] = {p[1], p[2], 0};
            *o++ = (char)strtol(h, NULL, 16);
            p += 2;
        } else if (*p == '+') {
            *o++ = ' ';
        } else {
            *o++ = *p;
        }
    }
    *o = 0;
}

int http_read(int fd, struct req *r) {
    memset(r, 0, sizeof *r);
    r->fd = fd;
    char *end;
    while (!(end = memmem(pend, npend, "\r\n\r\n", 4))) {
        if (fill(fd) <= 0) return 0;
    }
    size_t head_len = (size_t)(end - pend) + 4;
    static __thread char head[65537];
    take(head, head_len);
    head[head_len] = 0;
    char target[6144] = "";
    if (sscanf(head, "%15s %6143s", r->method, target) != 2) return 0;
    size_t content_length = 0;
    int chunked = 0;
    r->keep_alive = 1;
    for (char *line = strstr(head, "\r\n"); line && line[2]; line = strstr(line + 2, "\r\n")) {
        char *h = line + 2;
        if (!strncasecmp(h, "Content-Length:", 15)) content_length = strtoul(h + 15, NULL, 10);
        else if (!strncasecmp(h, "X-Registry-Auth:", 16)) {
            const char *v = h + 16;
            while (*v == ' ') v++;
            size_t l = strcspn(v, "\r\n");
            snprintf(r->registry_auth, sizeof r->registry_auth, "%.*s", (int)l, v);
        }
        else if (!strncasecmp(h, "Transfer-Encoding:", 18) && strcasestr(h, "chunked") && strcasestr(h, "chunked") < strstr(h, "\r\n")) chunked = 1;
        else if (!strncasecmp(h, "Connection:", 11) && !strncasecmp(h + 11 + strspn(h + 11, " "), "close", 5)) r->keep_alive = 0;
    }
    // Target: [/v1.45]/path[?query]
    char *q = strchr(target, '?');
    if (q) {
        *q = 0;
        snprintf(r->query, sizeof r->query, "%s", q + 1);
    }
    char *path = target;
    if (path[0] == '/' && path[1] == 'v' && isdigit((unsigned char)path[2])) {
        char *slash = strchr(path + 1, '/');
        path = slash ? slash : "/";
    }
    snprintf(r->path, sizeof r->path, "%s", path);
    url_decode(r->path);
    struct buf body = {0};
    if (chunked) {
        for (;;) {
            char *eol;
            while (!(eol = memmem(pend, npend, "\r\n", 2))) {
                if (fill(fd) <= 0) goto done;
            }
            size_t size = strtoul(pend, NULL, 16);
            take(NULL, (size_t)(eol - pend) + 2);
            if (size == 0) {
                while (npend < 2) {
                    if (fill(fd) <= 0) goto done;
                }
                take(NULL, 2);
                break;
            }
            while (npend < size + 2) {
                if (npend == sizeof pend) {
                    size_t chunk = npend > size ? size : npend;
                    buf_add(&body, pend, chunk);
                    take(NULL, chunk);
                    size -= chunk;
                    continue;
                }
                if (fill(fd) <= 0) goto done;
            }
            buf_add(&body, pend, size);
            take(NULL, size + 2);
        }
    } else {
        while (content_length) {
            if (!npend && fill(fd) <= 0) break;
            size_t n = npend < content_length ? npend : content_length;
            buf_add(&body, pend, n);
            take(NULL, n);
            content_length -= n;
        }
    }
done:
    r->body = body.p;
    r->body_len = body.len;
    return 1;
}

static const char *reason(int code) {
    switch (code) {
    case 200: return "OK";
    case 201: return "Created";
    case 204: return "No Content";
    case 304: return "Not Modified";
    case 400: return "Bad Request";
    case 403: return "Forbidden";
    case 404: return "Not Found";
    case 405: return "Method Not Allowed";
    case 409: return "Conflict";
    case 500: return "Internal Server Error";
    case 501: return "Not Implemented";
    case 503: return "Service Unavailable";
    default: return "OK";
    }
}

static void headers(struct buf *h, int code, const char *type) {
    buf_printf(h, "HTTP/1.1 %d %s\r\nApi-Version: " API_VERSION "\r\nDocker-Experimental: false\r\nOstype: linux\r\n"
                  "Server: Docker/" ENGINE_VERSION " (linux)\r\nBuilder-Version: 1\r\n", code, reason(code));
    if (type) buf_printf(h, "Content-Type: %s\r\n", type);
}

void http_reply(int fd, int code, const char *type, const char *body, size_t len) {
    http_reply_with(fd, code, type, NULL, body, len);
}

void http_reply_with(int fd, int code, const char *type, const char *extra, const char *body, size_t len) {
    struct buf h = {0};
    headers(&h, code, type);
    if (extra) buf_puts(&h, extra);
    buf_printf(&h, "Content-Length: %zu\r\n\r\n", len);
    write_full(fd, h.p, h.len);
    if (len) write_full(fd, body, len);
    buf_free(&h);
}

void http_json(int fd, int code, struct buf *b) {
    http_reply(fd, code, "application/json", b->p ? b->p : "", b->len);
}

void http_error(int fd, int code, const char *fmt, ...) {
    char msg[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    struct buf b = {0};
    buf_puts(&b, "{\"message\":");
    json_quote(&b, msg);
    buf_puts(&b, "}\n");
    http_json(fd, code, &b);
    buf_free(&b);
}

void http_no_content(int fd) {
    struct buf h = {0};
    headers(&h, 204, NULL);
    buf_puts(&h, "\r\n");
    write_full(fd, h.p, h.len);
    buf_free(&h);
}

void http_stream_begin(int fd, const char *type) {
    http_stream_begin_with(fd, type, NULL);
}

// With extra header lines ("Name: value\r\n...").
void http_stream_begin_with(int fd, const char *type, const char *extra) {
    struct buf h = {0};
    headers(&h, 200, type);
    if (extra) buf_puts(&h, extra);
    buf_puts(&h, "Transfer-Encoding: chunked\r\n\r\n");
    write_full(fd, h.p, h.len);
    buf_free(&h);
}

void http_chunk(int fd, const char *data, size_t len) {
    if (!len) return;
    char size[32];
    int n = snprintf(size, sizeof size, "%zx\r\n", len);
    write_full(fd, size, (size_t)n);
    write_full(fd, data, len);
    write_full(fd, "\r\n", 2);
}

void http_stream_end(int fd) {
    write_full(fd, "0\r\n\r\n", 5);
}

void http_hijack(int fd, int multiplexed) {
    struct buf h = {0};
    buf_printf(&h, "HTTP/1.1 101 UPGRADED\r\nContent-Type: application/vnd.docker.%s-stream\r\n"
                   "Connection: Upgrade\r\nUpgrade: tcp\r\nApi-Version: " API_VERSION "\r\n\r\n",
               multiplexed ? "multiplexed" : "raw");
    write_full(fd, h.p, h.len);
    buf_free(&h);
}

int query_nth(const struct req *r, const char *key, int nth, char *out, size_t n) {
    size_t kl = strlen(key);
    const char *p = r->query;
    while (*p) {
        const char *amp = strchr(p, '&');
        size_t len = amp ? (size_t)(amp - p) : strlen(p);
        if (len > kl && !strncmp(p, key, kl) && p[kl] == '=' && nth-- == 0) {
            size_t vl = len - kl - 1 < n - 1 ? len - kl - 1 : n - 1;
            memcpy(out, p + kl + 1, vl);
            out[vl] = 0;
            url_decode(out);
            return 1;
        }
        p += len + (amp ? 1 : 0);
        if (!amp) break;
    }
    return 0;
}

int query_get(const struct req *r, const char *key, char *out, size_t n) {
    size_t kl = strlen(key);
    const char *p = r->query;
    while (*p) {
        const char *amp = strchr(p, '&');
        size_t len = amp ? (size_t)(amp - p) : strlen(p);
        if (len > kl && !strncmp(p, key, kl) && p[kl] == '=') {
            size_t vl = len - kl - 1 < n - 1 ? len - kl - 1 : n - 1;
            memcpy(out, p + kl + 1, vl);
            out[vl] = 0;
            url_decode(out);
            return 1;
        }
        if (len == kl && !strncmp(p, key, kl)) {
            out[0] = 0;
            return 1;
        }
        p += len + (amp ? 1 : 0);
    }
    return 0;
}

int query_true(const struct req *r, const char *key) {
    char v[16];
    return query_get(r, key, v, sizeof v) && (!strcmp(v, "1") || !strcasecmp(v, "true") || !v[0]);
}
