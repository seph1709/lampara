#include "json.h"

#include <ctype.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static struct json *node(enum jtype t) {
    struct json *j = calloc(1, sizeof *j);
    if (!j) abort();
    j->type = t;
    return j;
}

static void skip(const char **p) {
    while (isspace((unsigned char)**p)) (*p)++;
}

static char *parse_string(const char **p) {
    if (**p != '"') return NULL;
    (*p)++;
    struct buf b = {0};
    while (**p && **p != '"') {
        char c = *(*p)++;
        if (c != '\\') {
            buf_add(&b, &c, 1);
            continue;
        }
        char e = *(*p)++;
        switch (e) {
        case 'n': buf_add(&b, "\n", 1); break;
        case 't': buf_add(&b, "\t", 1); break;
        case 'r': buf_add(&b, "\r", 1); break;
        case 'b': buf_add(&b, "\b", 1); break;
        case 'f': buf_add(&b, "\f", 1); break;
        case 'u': {
            unsigned cp = 0;
            for (int i = 0; i < 4 && isxdigit((unsigned char)**p); i++) {
                char h = *(*p)++;
                cp = cp * 16 + (unsigned)(isdigit((unsigned char)h) ? h - '0' : (tolower((unsigned char)h) - 'a' + 10));
            }
            if (cp >= 0xd800 && cp < 0xdc00 && (*p)[0] == '\\' && (*p)[1] == 'u') {
                unsigned lo = 0;
                *p += 2;
                for (int i = 0; i < 4 && isxdigit((unsigned char)**p); i++) {
                    char h = *(*p)++;
                    lo = lo * 16 + (unsigned)(isdigit((unsigned char)h) ? h - '0' : (tolower((unsigned char)h) - 'a' + 10));
                }
                cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
            }
            char u[4];
            int n;
            if (cp < 0x80) { u[0] = (char)cp; n = 1; }
            else if (cp < 0x800) { u[0] = (char)(0xc0 | cp >> 6); u[1] = (char)(0x80 | (cp & 0x3f)); n = 2; }
            else if (cp < 0x10000) { u[0] = (char)(0xe0 | cp >> 12); u[1] = (char)(0x80 | ((cp >> 6) & 0x3f)); u[2] = (char)(0x80 | (cp & 0x3f)); n = 3; }
            else { u[0] = (char)(0xf0 | cp >> 18); u[1] = (char)(0x80 | ((cp >> 12) & 0x3f)); u[2] = (char)(0x80 | ((cp >> 6) & 0x3f)); u[3] = (char)(0x80 | (cp & 0x3f)); n = 4; }
            buf_add(&b, u, (size_t)n);
            break;
        }
        default: buf_add(&b, &e, 1); break;
        }
    }
    if (**p != '"') {
        buf_free(&b);
        return NULL;
    }
    (*p)++;
    buf_add(&b, "", 1);
    return b.p;
}

static struct json *parse_value(const char **p, int depth);

static struct json *parse_value(const char **p, int depth) {
    if (depth > 64) return NULL;
    skip(p);
    struct json *j;
    if (**p == '{' || **p == '[') {
        int obj = **p == '{';
        j = node(obj ? J_OBJ : J_ARR);
        (*p)++;
        struct json **tail = &j->child;
        skip(p);
        if (**p == (obj ? '}' : ']')) {
            (*p)++;
            return j;
        }
        for (;;) {
            char *key = NULL;
            if (obj) {
                skip(p);
                key = parse_string(p);
                skip(p);
                if (!key || **p != ':') {
                    free(key);
                    json_free(j);
                    return NULL;
                }
                (*p)++;
            }
            struct json *v = parse_value(p, depth + 1);
            if (!v) {
                free(key);
                json_free(j);
                return NULL;
            }
            v->key = key;
            *tail = v;
            tail = &v->next;
            skip(p);
            if (**p == ',') {
                (*p)++;
                continue;
            }
            if (**p == (obj ? '}' : ']')) {
                (*p)++;
                return j;
            }
            json_free(j);
            return NULL;
        }
    }
    if (**p == '"') {
        char *s = parse_string(p);
        if (!s) return NULL;
        j = node(J_STR);
        j->str = s;
        return j;
    }
    if (!strncmp(*p, "true", 4) || !strncmp(*p, "false", 5)) {
        j = node(J_BOOL);
        j->boolean = **p == 't';
        *p += j->boolean ? 4 : 5;
        return j;
    }
    if (!strncmp(*p, "null", 4)) {
        *p += 4;
        return node(J_NULL);
    }
    char *end;
    double d = strtod(*p, &end);
    if (end == *p) return NULL;
    *p = end;
    j = node(J_NUM);
    j->num = d;
    return j;
}

struct json *json_parse(const char *text) {
    if (!text) return NULL;
    const char *p = text;
    return parse_value(&p, 0);
}

void json_free(struct json *j) {
    while (j) {
        struct json *n = j->next;
        json_free(j->child);
        free(j->str);
        free(j->key);
        free(j);
        j = n;
    }
}

struct json *json_get(const struct json *obj, const char *key) {
    if (!obj || obj->type != J_OBJ) return NULL;
    for (struct json *c = obj->child; c; c = c->next) {
        if (c->key && !strcmp(c->key, key)) return c;
    }
    return NULL;
}

const char *json_str(const struct json *obj, const char *key) {
    struct json *v = json_get(obj, key);
    return v && v->type == J_STR ? v->str : NULL;
}

double json_num(const struct json *obj, const char *key, double dflt) {
    struct json *v = json_get(obj, key);
    return v && v->type == J_NUM ? v->num : dflt;
}

int json_bool(const struct json *obj, const char *key, int dflt) {
    struct json *v = json_get(obj, key);
    return v && v->type == J_BOOL ? v->boolean : dflt;
}

int json_len(const struct json *arr) {
    int n = 0;
    if (arr && (arr->type == J_ARR || arr->type == J_OBJ)) {
        for (struct json *c = arr->child; c; c = c->next) n++;
    }
    return n;
}

struct json *json_at(const struct json *arr, int i) {
    if (!arr) return NULL;
    for (struct json *c = arr->child; c; c = c->next) {
        if (i-- == 0) return c;
    }
    return NULL;
}

void buf_add(struct buf *b, const char *s, size_t n) {
    if (b->len + n + 1 > b->cap) {
        size_t cap = b->cap ? b->cap : 256;
        while (cap < b->len + n + 1) cap *= 2;
        char *p = realloc(b->p, cap);
        if (!p) abort();
        b->p = p;
        b->cap = cap;
    }
    memcpy(b->p + b->len, s, n);
    b->len += n;
    b->p[b->len] = 0;
}

void buf_puts(struct buf *b, const char *s) {
    buf_add(b, s, strlen(s));
}

void buf_printf(struct buf *b, const char *fmt, ...) {
    char tmp[4096];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(tmp, sizeof tmp, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if ((size_t)n < sizeof tmp) {
        buf_add(b, tmp, (size_t)n);
        return;
    }
    char *big = malloc((size_t)n + 1);
    if (!big) abort();
    va_start(ap, fmt);
    vsnprintf(big, (size_t)n + 1, fmt, ap);
    va_end(ap);
    buf_add(b, big, (size_t)n);
    free(big);
}

void buf_free(struct buf *b) {
    free(b->p);
    b->p = NULL;
    b->len = b->cap = 0;
}

void json_quote(struct buf *b, const char *s) {
    buf_add(b, "\"", 1);
    for (const unsigned char *p = (const unsigned char *)(s ? s : ""); *p; p++) {
        switch (*p) {
        case '"': buf_add(b, "\\\"", 2); break;
        case '\\': buf_add(b, "\\\\", 2); break;
        case '\n': buf_add(b, "\\n", 2); break;
        case '\r': buf_add(b, "\\r", 2); break;
        case '\t': buf_add(b, "\\t", 2); break;
        default:
            if (*p < 0x20) buf_printf(b, "\\u%04x", *p);
            else buf_add(b, (const char *)p, 1);
        }
    }
    buf_add(b, "\"", 1);
}

void json_write(struct buf *b, const struct json *j) {
    if (!j) {
        buf_puts(b, "null");
        return;
    }
    switch (j->type) {
    case J_NULL: buf_puts(b, "null"); break;
    case J_BOOL: buf_puts(b, j->boolean ? "true" : "false"); break;
    case J_NUM:
        if (j->num == (double)(long long)j->num) buf_printf(b, "%lld", (long long)j->num);
        else buf_printf(b, "%.17g", j->num);
        break;
    case J_STR: json_quote(b, j->str); break;
    case J_ARR:
    case J_OBJ:
        buf_puts(b, j->type == J_ARR ? "[" : "{");
        for (struct json *c = j->child; c; c = c->next) {
            if (c != j->child) buf_puts(b, ",");
            if (j->type == J_OBJ) {
                json_quote(b, c->key);
                buf_puts(b, ":");
            }
            json_write(b, c);
        }
        buf_puts(b, j->type == J_ARR ? "]" : "}");
        break;
    }
}
