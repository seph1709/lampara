// A small JSON reader and writer for lampara-docker: API request bodies, registry manifests and
// image configs in; API responses and the engine's own records out.
#pragma once
#include <stddef.h>

enum jtype { J_NULL, J_BOOL, J_NUM, J_STR, J_ARR, J_OBJ };

struct json {
    enum jtype type;
    double num;
    int boolean;
    char *str;            // J_STR
    char *key;            // when a member of an object
    struct json *child;   // J_ARR, J_OBJ: first element
    struct json *next;    // next sibling
};

struct json *json_parse(const char *text);  // NULL on a syntax error
void json_free(struct json *j);
struct json *json_get(const struct json *obj, const char *key);  // NULL if absent
const char *json_str(const struct json *obj, const char *key);   // NULL unless a string
double json_num(const struct json *obj, const char *key, double dflt);
int json_bool(const struct json *obj, const char *key, int dflt);
int json_len(const struct json *arr);
struct json *json_at(const struct json *arr, int i);

// A growing text buffer, with JSON output helpers.
struct buf {
    char *p;
    size_t len, cap;
};
void buf_add(struct buf *b, const char *s, size_t n);
void buf_puts(struct buf *b, const char *s);
void buf_printf(struct buf *b, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
void buf_free(struct buf *b);
void json_quote(struct buf *b, const char *s);  // "s", escaped
// Writes a parsed value back out (copying parts of requests and configs into records).
void json_write(struct buf *b, const struct json *j);
