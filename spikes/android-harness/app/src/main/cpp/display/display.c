// Lampara's display server: a Wayland compositor in plain C (libc only), so the same code
// runs in the Android app and in the desktop test harness (spikes/display/headless.c).
//
// The model is a kiosk, as a phone screen wants: the focused window fills the output, its
// popups (menus, tooltips) and subsurfaces are composed over it, other windows wait behind.
// A whole desktop is one window: rootful Xwayland, inside which XFCE manages its own windows.
//
// Protocol: the wire format is decoded from the signatures in protocol.h, which gen.py makes
// from the official XML. Implemented: wl_compositor, wl_subcompositor, wl_shm, wl_output,
// wl_seat (pointer, keyboard), wl_data_device_manager (accepted, no clipboard yet),
// xdg_wm_base, wp_viewporter, zxdg_output_manager_v1.
//
// Threads: one thread owns every structure below. Other threads (the platform's input and
// surface callbacks) only queue commands (`cmd_push`) and wake it through an eventfd; the
// target is swapped under `target_lock`, which rendering also holds.
#define _GNU_SOURCE
#include "display.h"
#include "protocol.h"

#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define MAX_FDS 28            // per message batch, as libwayland
#define IN_CAP (1 << 16)
#define OUT_MAX (8 << 20)     // a client that stops reading is dropped past this
#define MAX_ID (1u << 22)     // ids a client may use (objects are indexed by id)

// ------------------------------------------------------------------ structures

struct client;

struct object {
    struct client *c;
    uint32_t id;
    enum iface iface;
    uint32_t version;
    void *data;
};

union arg {
    int32_t i;
    uint32_t u;
    const char *s;
    struct { uint32_t len; const void *data; } a;
    int h;
};

struct pool {
    int refs;
    int fd;
    uint8_t *data;
    size_t size;
};

struct buffer {
    struct object *obj; // NULL once the client destroyed it
    struct pool *pool;  // NULL for a hardware buffer
    void *hw;           // the platform's hardware buffer (lampara_hardware_buffer_v1)
    bool on_display;    // presented, until the display gives it back
    int32_t offset, width, height, stride;
    uint32_t format;
    int holders; // surfaces holding it as pending or current
};

struct cb {
    struct object *o;
    struct cb *next;
};

enum role { ROLE_NONE, ROLE_XDG, ROLE_SUB, ROLE_CURSOR };

struct viewport {
    struct object *obj;
    struct surface *s;
    double sx, sy, sw, sh; // source, -1 when unset
    int32_t dw, dh;        // destination, -1 when unset
    bool changed;
};

// A wl_region: rectangles added and subtracted, in order. A point is inside if the last
// rectangle covering it was added.
struct region {
    struct rect { int32_t x, y, w, h; bool add; } *r;
    int n, cap;
};

struct subsurface;
struct xdg;

struct surface {
    struct object *obj;
    // pending (double-buffered) state
    struct buffer *pend_buf;
    bool pend_attached;
    int pend_fence;           // lampara_hardware_buffer_v1.set_acquire_fence, -1: none
    int fence;                // for the current buffer, until presented
    bool hw_new;              // a hardware buffer committed, not presented yet
    bool overlay;             // lampara_hardware_buffer_v1.set_overlay: a layer over the shown window
    int32_t ox, oy, ow, oh;   // where, in that window's buffer pixels
    int32_t pend_scale;
    struct region *pend_input;
    bool pend_input_set;
    struct cb *pend_frames;
    // current state
    struct buffer *buf;
    int32_t scale;
    struct region *input;     // where it takes the pointer; NULL: everywhere
    struct cb *frames;
    struct viewport *vp;
    double vsx, vsy, vsw, vsh;
    int32_t vdw, vdh;
    enum role role;
    struct xdg *xdg;
    struct subsurface *sub;   // when this surface is a subsurface
    struct subsurface *kids;  // its own subsurfaces, bottom to top
    int x, y;                 // on the output, from the last layout
    bool on_screen;
    struct surface *next_frame; // in the list of surfaces with frame callbacks
    bool in_frame_list;
};

struct subsurface {
    struct object *obj;
    struct surface *s, *parent;
    int32_t x, y, px, py;
    bool pend_pos;
    struct subsurface *next;
};

enum xdg_kind { XDG_NONE, XDG_TOPLEVEL, XDG_POPUP };

struct positioner {
    int32_t w, h, ax, ay, aw, ah, ox, oy;
    uint32_t anchor, gravity;
};

struct xdg {
    struct object *obj;   // xdg_surface
    struct object *role;  // xdg_toplevel or xdg_popup
    struct surface *s;
    enum xdg_kind kind;
    bool initial_sent, acked, mapped;
    uint32_t serial;
    int32_t gx, gy, gw, gh, pgx, pgy, pgw, pgh;
    bool has_geom, pend_geom;
    // toplevel: the platform's name for it (ld_windows), never reused; hidden (minimized, it
    // runs on); restored (not maximized: its own smaller size, centred); its title
    uint32_t id;
    bool minimized, restored;
    char title[128];
    // popup
    struct xdg *parent;
    struct positioner pos;
    int32_t px, py;  // relative to the parent's window geometry
    bool grab;
    // where its window geometry starts on the output, from the last layout
    int gsx, gsy;
    struct xdg *next; // in the toplevel or popup list
};

struct client {
    int fd;
    uint8_t in[IN_CAP];
    size_t in_len;
    int fds_in[MAX_FDS * 4];
    int nfds_in;
    uint8_t *out;
    size_t out_len, out_cap;
    int fds_out[MAX_FDS];
    int nfds_out;
    struct object **objs;
    uint32_t nobjs;
    struct object *pointers[8], *keyboards[8], *outputs[8], *xdg_outputs[8];
    struct object *hwbs[8];          // lampara_hardware_buffer_v1 objects, told the native size
    struct object *relptrs[8];       // zwp_relative_pointer_v1: told the pointer's raw motion
    struct object *pinches[8];       // zwp_pointer_gesture_pinch_v1
    int npointers, nkeyboards, noutputs, nxdg_outputs, nhwbs, nrelptrs, npinches;
    bool dead, want_out;
    bool hw_client;     // has hardware buffers: its requests count in the server's frame cost
    struct client *next;
};

// ------------------------------------------------------------------ state

static int W = 1280, H = 720;
static int epfd = -1, listen_fd = -1, wake_fd = -1, keymap_fd = -1;
static size_t keymap_size;
static char sock_path[108];
static pthread_t thread;
static volatile bool running;
static struct client *clients;
static uint32_t serial_counter = 1;
static bool dirty;

static struct xdg *toplevels; // bottom to top; the last mapped one is shown
static struct xdg *popups;    // bottom to top
static struct surface *frame_list;

static pthread_mutex_t target_lock = PTHREAD_MUTEX_INITIALIZER;
static struct ld_target target;
static bool have_target;
static struct ld_platform platform;
static bool hw_shown;            // the display shows a hardware buffer now
static int native_w, native_h;   // the screen's own pixels (ld_set_native), 0 unknown
// The server's own time on hardware frames (reading the GPU clients' requests, choosing what
// to show), less the platform's present_hw: ld_take_server_cost.
static double server_cost_sum, present_hw_time;
// ld_set_log: where the server notes what it decides about hardware frames (overlays' places).
static char log_path[512];
static void note(const char *fmt, ...) {
    if (!log_path[0]) return;
    FILE *f = fopen(log_path, "a");
    if (!f) return;
    va_list ap;
    va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fputc('\n', f);
    fclose(f);
}
static long server_cost_frames;
static double mono(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}
static bool hw_frames_pending;   // frame callbacks wait for ld_hw_presented
// A mailbox: at most one frame on its way to the display (presented, not yet latched). A newer
// commit waits for the latch and is presented then; one replaced before that goes straight back
// to its client (it never reached the display), so a game that does not wait for frame
// callbacks draws as fast as the GPU can and the screen shows its newest frame at each refresh.
static bool hw_in_flight;
static struct surface *overlay_s; // the overlay surface (one at a time; the last set)
static bool hw_dirty;            // only the overlay changed: no CPU frame needed

// pointer and keyboard
static double ptr_x, ptr_y;
static struct surface *ptr_focus, *ptr_grab;
static int buttons_down;
static uint32_t pressed_at;       // when a button last went down (now_ms)
static bool pinching;
static struct surface *kb_focus;
static uint32_t keys_down[64];
static int nkeys_down;
// A pointer lock (zwp_locked_pointer_v1, a game's mouse look): while it holds, motion goes only
// to the relative pointers and the pointer stays where it was.
static struct object *lock_o;
static struct surface *lock_s;
static volatile int locked_now;   // read by the app's thread (ld_pointer_locked)
static uint32_t mods_depressed, mods_locked;
static int window_count;
static long frame_count;
// The windows as the platform reads them (ld_windows): written on the server's thread.
static pthread_mutex_t windows_lock = PTHREAD_MUTEX_INITIALIZER;
static char windows_text[8192];
static uint32_t next_window_id = 1; // not reset by ld_start: the platform remembers ids it saw

static uint32_t next_serial(void) { return serial_counter++; }

static uint32_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint32_t)(t.tv_sec * 1000 + t.tv_nsec / 1000000);
}

static int32_t to_fixed(double d) { return (int32_t)lround(d * 256.0); }
static double from_fixed(int32_t f) { return f / 256.0; }

// ------------------------------------------------------------------ sending

static bool out_reserve(struct client *c, size_t n) {
    if (c->out_len + n <= c->out_cap) return true;
    size_t cap = c->out_cap ? c->out_cap : 4096;
    while (cap < c->out_len + n) cap *= 2;
    if (cap > OUT_MAX) {
        c->dead = true;
        return false;
    }
    uint8_t *p = realloc(c->out, cap);
    if (!p) {
        c->dead = true;
        return false;
    }
    c->out = p;
    c->out_cap = cap;
    return true;
}

// An event: sig letters as in protocol.h; 'a' takes (uint32_t len, const void *data), 'h' an fd
// (duplicated, so the caller keeps its own).
static void sendv(struct client *c, uint32_t id, uint32_t opcode, const char *sig, va_list ap) {
    if (c->dead) return;
    uint8_t msg[4096];
    size_t n = 8;
    for (const char *p = sig; *p; p++) {
        switch (*p) {
        case '?':
            break;
        case 'i': case 'u': case 'f': case 'o': case 'n': {
            uint32_t v = va_arg(ap, uint32_t);
            memcpy(msg + n, &v, 4);
            n += 4;
            break;
        }
        case 's': {
            const char *s = va_arg(ap, const char *);
            uint32_t len = s ? (uint32_t)strlen(s) + 1 : 0;
            uint32_t padded = (len + 3) & ~3u;
            if (n + 4 + padded > sizeof msg) return;
            memcpy(msg + n, &len, 4);
            n += 4;
            memset(msg + n, 0, padded);
            if (s) memcpy(msg + n, s, len);
            n += padded;
            break;
        }
        case 'a': {
            uint32_t len = va_arg(ap, uint32_t);
            const void *d = va_arg(ap, const void *);
            uint32_t padded = (len + 3) & ~3u;
            if (n + 4 + padded > sizeof msg) return;
            memcpy(msg + n, &len, 4);
            n += 4;
            memset(msg + n, 0, padded);
            if (len) memcpy(msg + n, d, len);
            n += padded;
            break;
        }
        case 'h': {
            int fd = va_arg(ap, int);
            if (c->nfds_out < MAX_FDS) {
                int d = fcntl(fd, F_DUPFD_CLOEXEC, 0);
                if (d >= 0) c->fds_out[c->nfds_out++] = d;
            }
            break;
        }
        }
    }
    uint32_t h1 = id, h2 = ((uint32_t)n << 16) | opcode;
    memcpy(msg, &h1, 4);
    memcpy(msg + 4, &h2, 4);
    if (!out_reserve(c, n)) return;
    memcpy(c->out + c->out_len, msg, n);
    c->out_len += n;
}

static void send_event(struct client *c, uint32_t id, uint32_t opcode, const char *sig, ...) {
    va_list ap;
    va_start(ap, sig);
    sendv(c, id, opcode, sig, ap);
    va_end(ap);
}

static void ev(struct object *o, uint32_t opcode, const char *sig, ...) {
    if (!o) return;
    va_list ap;
    va_start(ap, sig);
    sendv(o->c, o->id, opcode, sig, ap);
    va_end(ap);
}

static void post_error(struct client *c, uint32_t obj, uint32_t code, const char *msg) {
    send_event(c, 1, WL_DISPLAY_EVT_ERROR, "ous", obj, code, msg);
    c->dead = true;
}

static void flush(struct client *c) {
    while (c->out_len > 0) {
        struct iovec iov = {c->out, c->out_len};
        struct msghdr m = {0};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        char cbuf[CMSG_SPACE(sizeof(int) * MAX_FDS)];
        if (c->nfds_out) {
            m.msg_control = cbuf;
            m.msg_controllen = CMSG_SPACE(sizeof(int) * c->nfds_out);
            struct cmsghdr *h = CMSG_FIRSTHDR(&m);
            h->cmsg_level = SOL_SOCKET;
            h->cmsg_type = SCM_RIGHTS;
            h->cmsg_len = CMSG_LEN(sizeof(int) * c->nfds_out);
            memcpy(CMSG_DATA(h), c->fds_out, sizeof(int) * c->nfds_out);
        }
        ssize_t w = sendmsg(c->fd, &m, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) break;
            c->dead = true;
            return;
        }
        for (int i = 0; i < c->nfds_out; i++) close(c->fds_out[i]);
        c->nfds_out = 0;
        memmove(c->out, c->out + w, c->out_len - (size_t)w);
        c->out_len -= (size_t)w;
    }
    bool want = c->out_len > 0;
    if (want != c->want_out) {
        struct epoll_event e = {.events = EPOLLIN | (want ? EPOLLOUT : 0), .data.ptr = c};
        epoll_ctl(epfd, EPOLL_CTL_MOD, c->fd, &e);
        c->want_out = want;
    }
}

// ------------------------------------------------------------------ objects

static struct object *get_obj(struct client *c, uint32_t id) {
    return id < c->nobjs ? c->objs[id] : NULL;
}

static struct object *new_obj(struct client *c, uint32_t id, enum iface iface, uint32_t version, void *data) {
    if (id == 0 || id >= MAX_ID) {
        post_error(c, 1, WL_DISPLAY_ERROR_INVALID_OBJECT, "invalid new id");
        return NULL;
    }
    if (id >= c->nobjs) {
        uint32_t n = c->nobjs ? c->nobjs : 64;
        while (n <= id) n *= 2;
        struct object **p = realloc(c->objs, n * sizeof *p);
        if (!p) {
            c->dead = true;
            return NULL;
        }
        memset(p + c->nobjs, 0, (n - c->nobjs) * sizeof *p);
        c->objs = p;
        c->nobjs = n;
    }
    if (c->objs[id]) {
        post_error(c, 1, WL_DISPLAY_ERROR_INVALID_OBJECT, "id already in use");
        return NULL;
    }
    struct object *o = calloc(1, sizeof *o);
    if (!o) {
        c->dead = true;
        return NULL;
    }
    o->c = c;
    o->id = id;
    o->iface = iface;
    o->version = version;
    o->data = data;
    c->objs[id] = o;
    return o;
}

static void remove_from(struct object **arr, int *n, struct object *o) {
    for (int i = 0; i < *n; i++) {
        if (arr[i] == o) {
            arr[i] = arr[--*n];
            return;
        }
    }
}

static void destroy_data(struct object *o);

// Destroys an object the client made, and tells it the id is free again.
static void destroy_obj(struct object *o) {
    struct client *c = o->c;
    destroy_data(o);
    if (o->id < c->nobjs) c->objs[o->id] = NULL;
    if (o->id < 0xff000000u) send_event(c, 1, WL_DISPLAY_EVT_DELETE_ID, "u", o->id);
    free(o);
}

// ------------------------------------------------------------------ buffers

static void pool_unref(struct pool *p) {
    if (--p->refs > 0) return;
    if (p->data) munmap(p->data, p->size);
    close(p->fd);
    free(p);
}

static void buffer_hold(struct buffer *b) {
    if (b) b->holders++;
}

static void buffer_free(struct buffer *b) {
    if (b->pool) pool_unref(b->pool);
    if (b->hw && platform.hw_free) platform.hw_free(b->hw);
    free(b);
}

static void buffer_drop(struct buffer *b) {
    if (!b) return;
    if (--b->holders == 0 && !b->obj) buffer_free(b);
}

static const uint8_t *buffer_pixels(struct buffer *b) {
    struct pool *p = b->pool;
    if (!p) return NULL; // a hardware buffer: the display shows it, the CPU never reads it
    if (!p->data || (size_t)b->offset + (size_t)b->stride * (size_t)b->height > p->size) return NULL;
    return p->data + b->offset;
}

// ------------------------------------------------------------------ surfaces and windows

static void list_remove(struct xdg **list, struct xdg *x) {
    for (struct xdg **p = list; *p; p = &(*p)->next) {
        if (*p == x) {
            *p = x->next;
            x->next = NULL;
            return;
        }
    }
}

static void list_append(struct xdg **list, struct xdg *x) {
    list_remove(list, x);
    struct xdg **p = list;
    while (*p) p = &(*p)->next;
    *p = x;
}

static struct xdg *shown_toplevel(void) {
    struct xdg *top = NULL;
    for (struct xdg *t = toplevels; t; t = t->next) {
        if (t->mapped && !t->minimized) top = t;
    }
    return top;
}

// The window count and list for the platform, after any window changed.
static void count_windows(void) {
    int n = 0;
    struct xdg *top = shown_toplevel();
    char text[sizeof windows_text];
    size_t len = 0;
    text[0] = 0;
    for (struct xdg *t = toplevels; t; t = t->next) {
        if (!t->mapped) continue;
        n++;
        int k = snprintf(text + len, sizeof text - len, "%u %c%c%c %s\n", t->id, t == top ? 's' : '-',
                         t->minimized ? 'h' : '-', t->restored ? '-' : 'm', t->title);
        if (k < 0 || (size_t)k >= sizeof text - len) break;
        len += (size_t)k;
    }
    text[len] = 0;
    pthread_mutex_lock(&windows_lock);
    memcpy(windows_text, text, len + 1);
    pthread_mutex_unlock(&windows_lock);
    __atomic_store_n(&window_count, n, __ATOMIC_RELAXED);
}

static void update_keyboard_focus(void);
static void pointer_refocus(void);

static void surface_forget(struct surface *s) {
    if (ptr_focus == s) ptr_focus = NULL;
    if (ptr_grab == s) ptr_grab = NULL;
    if (kb_focus == s) kb_focus = NULL;
    for (struct surface **p = &frame_list; *p; p = &(*p)->next_frame) {
        if (*p == s) {
            *p = s->next_frame;
            break;
        }
    }
    s->in_frame_list = false;
}

static void send_popup_done(struct xdg *p) {
    if (p->role) ev(p->role, XDG_POPUP_EVT_POPUP_DONE, "");
}

// The popups of `x` are dismissed: it went away or was hidden.
static void popups_done(struct xdg *x) {
    for (struct xdg *q = popups; q;) {
        struct xdg *n = q->next;
        if (q->parent == x) {
            send_popup_done(q);
            q->parent = NULL;
            list_remove(&popups, q);
            q->mapped = false;
        }
        q = n;
    }
}

static void xdg_unmap(struct xdg *x) {
    popups_done(x);
    list_remove(x->kind == XDG_POPUP ? &popups : &toplevels, x);
    x->mapped = false;
    dirty = true;
    count_windows();
    update_keyboard_focus();
    pointer_refocus();
}

// A maximized window fills the output; a restored one is three quarters of it, centred.
static void send_toplevel_configure(struct xdg *x) {
    uint32_t states[2] = {XDG_TOPLEVEL_STATE_ACTIVATED, XDG_TOPLEVEL_STATE_MAXIMIZED};
    uint32_t n = x->restored ? 1 : 2;
    int w = x->restored ? W * 3 / 4 : W, h = x->restored ? H * 3 / 4 : H;
    if (x->role->version >= 4) ev(x->role, XDG_TOPLEVEL_EVT_CONFIGURE_BOUNDS, "ii", W, H);
    ev(x->role, XDG_TOPLEVEL_EVT_CONFIGURE, "iia", w, h, n * (uint32_t)sizeof states[0], states);
    x->serial = next_serial();
    ev(x->obj, XDG_SURFACE_EVT_CONFIGURE, "u", x->serial);
}

// Where a popup goes, relative to its parent's window geometry (xdg_positioner), slid back
// inside the output when it would leave it.
static void place_popup(struct xdg *p) {
    struct positioner *q = &p->pos;
    int x = q->ax + q->aw / 2, y = q->ay + q->ah / 2;
    switch (q->anchor) {
    case XDG_POSITIONER_ANCHOR_TOP: y = q->ay; break;
    case XDG_POSITIONER_ANCHOR_BOTTOM: y = q->ay + q->ah; break;
    case XDG_POSITIONER_ANCHOR_LEFT: x = q->ax; break;
    case XDG_POSITIONER_ANCHOR_RIGHT: x = q->ax + q->aw; break;
    case XDG_POSITIONER_ANCHOR_TOP_LEFT: x = q->ax; y = q->ay; break;
    case XDG_POSITIONER_ANCHOR_BOTTOM_LEFT: x = q->ax; y = q->ay + q->ah; break;
    case XDG_POSITIONER_ANCHOR_TOP_RIGHT: x = q->ax + q->aw; y = q->ay; break;
    case XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT: x = q->ax + q->aw; y = q->ay + q->ah; break;
    }
    switch (q->gravity) {
    case XDG_POSITIONER_GRAVITY_NONE: x -= q->w / 2; y -= q->h / 2; break;
    case XDG_POSITIONER_GRAVITY_TOP: x -= q->w / 2; y -= q->h; break;
    case XDG_POSITIONER_GRAVITY_BOTTOM: x -= q->w / 2; break;
    case XDG_POSITIONER_GRAVITY_LEFT: x -= q->w; y -= q->h / 2; break;
    case XDG_POSITIONER_GRAVITY_RIGHT: y -= q->h / 2; break;
    case XDG_POSITIONER_GRAVITY_TOP_LEFT: x -= q->w; y -= q->h; break;
    case XDG_POSITIONER_GRAVITY_BOTTOM_LEFT: x -= q->w; break;
    case XDG_POSITIONER_GRAVITY_TOP_RIGHT: y -= q->h; break;
    case XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT: break;
    }
    x += q->ox;
    y += q->oy;
    // The parent's geometry on the output: a popup's is where it was placed, from where its
    // toplevel's is (0,0 when maximized).
    int bx = 0, by = 0;
    struct xdg *a = p->parent;
    for (; a && a->kind == XDG_POPUP; a = a->parent) {
        bx += a->px;
        by += a->py;
    }
    if (a) {
        bx += a->gsx;
        by += a->gsy;
    }
    int sx = bx + x, sy = by + y;
    if (sx + q->w > W) sx = W - q->w;
    if (sy + q->h > H) sy = H - q->h;
    if (sx < 0) sx = 0;
    if (sy < 0) sy = 0;
    p->px = sx - bx;
    p->py = sy - by;
}

static void send_popup_configure(struct xdg *p) {
    place_popup(p);
    ev(p->role, XDG_POPUP_EVT_CONFIGURE, "iiii", p->px, p->py, p->pos.w, p->pos.h);
    p->serial = next_serial();
    ev(p->obj, XDG_SURFACE_EVT_CONFIGURE, "u", p->serial);
}

static void frame_list_add(struct surface *s) {
    if (s->in_frame_list) return;
    s->next_frame = frame_list;
    frame_list = s;
    s->in_frame_list = true;
}

static void region_free(struct region *g) {
    if (!g) return;
    free(g->r);
    free(g);
}

static bool region_add(struct region *g, int32_t x, int32_t y, int32_t w, int32_t h, bool add) {
    if (g->n == g->cap) {
        int cap = g->cap ? g->cap * 2 : 4;
        struct rect *r = realloc(g->r, (size_t)cap * sizeof *r);
        if (!r) return false;
        g->r = r;
        g->cap = cap;
    }
    g->r[g->n++] = (struct rect){x, y, w, h, add};
    return true;
}

static struct region *region_copy(const struct region *g) {
    struct region *n = calloc(1, sizeof *n);
    if (!n || !g->n) return n;
    n->r = malloc((size_t)g->n * sizeof *n->r);
    if (!n->r) {
        free(n);
        return NULL;
    }
    memcpy(n->r, g->r, (size_t)g->n * sizeof *n->r);
    n->n = n->cap = g->n;
    return n;
}

static bool region_has(const struct region *g, double x, double y) {
    for (int i = g->n - 1; i >= 0; i--) {
        const struct rect *r = &g->r[i];
        if (x >= r->x && y >= r->y && x < (double)r->x + r->w && y < (double)r->y + r->h) return r->add;
    }
    return false;
}

static void surface_commit(struct surface *s) {
    if (s->pend_attached) {
        struct buffer *old = s->buf;
        s->buf = s->pend_buf; // the pending hold moves to current
        s->pend_buf = NULL;
        s->pend_attached = false;
        if (s->fence >= 0) close(s->fence); // a hardware frame never shown
        s->fence = s->pend_fence;
        s->pend_fence = -1;
        s->hw_new = s->buf && s->buf->hw;
        if (old && old != s->buf) {
            // A buffer the display shows is released when the display gives it back.
            if (old->obj && !old->on_display) ev(old->obj, WL_BUFFER_EVT_RELEASE, "");
            buffer_drop(old);
        } else if (old) {
            buffer_drop(old); // the same buffer attached again: one hold is enough
        }
    }
    s->scale = s->pend_scale > 0 ? s->pend_scale : 1;
    if (s->pend_input_set) {
        region_free(s->input);
        s->input = s->pend_input;
        s->pend_input = NULL;
        s->pend_input_set = false;
    }
    if (s->vp && s->vp->changed) {
        s->vsx = s->vp->sx;
        s->vsy = s->vp->sy;
        s->vsw = s->vp->sw;
        s->vsh = s->vp->sh;
        s->vdw = s->vp->dw;
        s->vdh = s->vp->dh;
        s->vp->changed = false;
    }
    if (s->pend_frames) {
        struct cb **end = &s->frames;
        while (*end) end = &(*end)->next;
        *end = s->pend_frames;
        s->pend_frames = NULL;
        frame_list_add(s);
    }
    for (struct subsurface *k = s->kids; k; k = k->next) {
        if (k->pend_pos) {
            k->x = k->px;
            k->y = k->py;
            k->pend_pos = false;
        }
    }
    struct xdg *x = s->xdg;
    if (x && x->role) {
        if (x->pend_geom) {
            x->gx = x->pgx;
            x->gy = x->pgy;
            x->gw = x->pgw;
            x->gh = x->pgh;
            x->has_geom = true;
            x->pend_geom = false;
        }
        if (!x->initial_sent) {
            x->initial_sent = true;
            if (x->kind == XDG_TOPLEVEL) send_toplevel_configure(x);
            else send_popup_configure(x);
        } else if (x->acked && s->buf && !x->mapped) {
            x->mapped = true;
            if (x->kind == XDG_TOPLEVEL) list_append(&toplevels, x);
            else list_append(&popups, x);
            count_windows();
            update_keyboard_focus();
            pointer_refocus();
        } else if (!s->buf && x->mapped) {
            // Unmapped: mapping again starts over with an initial commit.
            xdg_unmap(x);
            x->initial_sent = x->acked = false;
        }
    }
    // An overlay's frame is the display hardware's alone: the CPU frame below stays as it is.
    if (s->overlay) hw_dirty = true;
    else dirty = true;
}

// ------------------------------------------------------------------ drawing

static inline uint32_t to_rgba(uint32_t p) { // ARGB8888 (memory B G R A) to memory R G B A
    return (p & 0xff00ff00u) | ((p >> 16) & 0xffu) | ((p & 0xffu) << 16);
}

static inline uint32_t blend(uint32_t src, uint32_t dst) { // premultiplied over
    uint32_t a = src >> 24;
    if (a == 255) return src;
    if (a == 0) return dst;
    uint32_t inv = 255 - a;
    uint32_t rb = (dst & 0x00ff00ffu) * inv;
    uint32_t ag = ((dst >> 8) & 0x00ff00ffu) * inv;
    rb = ((rb + 0x00800080u + ((rb >> 8) & 0x00ff00ffu)) >> 8) & 0x00ff00ffu;
    ag = ((ag + 0x00800080u + ((ag >> 8) & 0x00ff00ffu)) >> 8) & 0x00ff00ffu;
    return src + (rb | (ag << 8));
}

static void surface_size(struct surface *s, int *w, int *h) {
    struct buffer *b = s->buf;
    if (!b) {
        *w = *h = 0;
        return;
    }
    if (s->vdw > 0 && s->vdh > 0) {
        *w = s->vdw;
        *h = s->vdh;
    } else if (s->vsw > 0 && s->vsh > 0) {
        *w = (int)s->vsw;
        *h = (int)s->vsh;
    } else {
        *w = b->width / s->scale;
        *h = b->height / s->scale;
    }
}

static void draw_surface(struct surface *s, uint32_t *fb, int stride) {
    struct buffer *b = s->buf;
    if (!b) return;
    const uint8_t *px = buffer_pixels(b);
    if (!px) return;
    int dw, dh;
    surface_size(s, &dw, &dh);
    if (dw <= 0 || dh <= 0) return;
    // Source rectangle in buffer pixels.
    double sx = 0, sy = 0, sw = b->width, sh = b->height;
    if (s->vsw > 0 && s->vsh > 0) {
        sx = s->vsx * s->scale;
        sy = s->vsy * s->scale;
        sw = s->vsw * s->scale;
        sh = s->vsh * s->scale;
    }
    bool opaque = b->format == WL_SHM_FORMAT_XRGB8888;
    int x0 = s->x < 0 ? 0 : s->x, y0 = s->y < 0 ? 0 : s->y;
    int x1 = s->x + dw > W ? W : s->x + dw, y1 = s->y + dh > H ? H : s->y + dh;
    if (x0 >= x1 || y0 >= y1) return;
    bool unscaled = sw == dw && sh == dh;
    for (int y = y0; y < y1; y++) {
        int by = unscaled ? (int)sy + (y - s->y) : (int)(sy + (y - s->y + 0.5) * sh / dh);
        if (by < 0 || by >= b->height) continue;
        const uint32_t *row = (const uint32_t *)(px + (size_t)by * b->stride);
        uint32_t *out = fb + (size_t)y * stride;
        if (unscaled) {
            const uint32_t *in = row + (int)sx + (x0 - s->x);
            if (opaque) {
                for (int x = x0; x < x1; x++) out[x] = to_rgba(*in++) | 0xff000000u;
            } else {
                for (int x = x0; x < x1; x++) out[x] = blend(to_rgba(*in++), out[x]);
            }
        } else {
            for (int x = x0; x < x1; x++) {
                int bx = (int)(sx + (x - s->x + 0.5) * sw / dw);
                if (bx < 0 || bx >= b->width) continue;
                uint32_t p = to_rgba(row[bx]);
                out[x] = opaque ? p | 0xff000000u : blend(p, out[x]);
            }
        }
    }
}

// Positions on the output: the shown toplevel's window geometry at 0,0 (centred when
// restored), popups where placed, subsurfaces relative to their parents.
static void layout_tree(struct surface *s, int x, int y) {
    s->x = x;
    s->y = y;
    s->on_screen = true;
    for (struct subsurface *k = s->kids; k; k = k->next) layout_tree(k->s, x + k->x, y + k->y);
}

static void clear_on_screen(void) {
    for (struct client *c = clients; c; c = c->next) {
        for (uint32_t i = 0; i < c->nobjs; i++) {
            struct object *o = c->objs[i];
            if (o && o->iface == IF_WL_SURFACE) ((struct surface *)o->data)->on_screen = false;
        }
    }
}

// `top`: the window laid out as the one on screen.
static void layout(struct xdg *top) {
    clear_on_screen();
    if (top) {
        int w = top->gw, h = top->gh;
        if (!top->has_geom) surface_size(top->s, &w, &h);
        top->gsx = top->restored && w < W ? (W - w) / 2 : 0;
        top->gsy = top->restored && h < H ? (H - h) / 2 : 0;
        layout_tree(top->s, top->gsx - (top->has_geom ? top->gx : 0), top->gsy - (top->has_geom ? top->gy : 0));
    }
    for (struct xdg *p = popups; p; p = p->next) {
        if (!p->mapped) continue;
        int bx = 0, by = 0;
        struct xdg *a = p;
        for (; a && a->kind == XDG_POPUP; a = a->parent) {
            bx += a->px;
            by += a->py;
        }
        if (a) {
            bx += a->gsx;
            by += a->gsy;
        }
        p->gsx = bx;
        p->gsy = by;
        layout_tree(p->s, bx - (p->has_geom ? p->gx : 0), by - (p->has_geom ? p->gy : 0));
    }
}

static void draw_tree(struct surface *s, uint32_t *fb, int stride) {
    draw_surface(s, fb, stride);
    for (struct subsurface *k = s->kids; k; k = k->next) draw_tree(k->s, fb, stride);
}

// The output's picture with `top` on it: the background, the window and its popups.
static void draw_window(struct xdg *top, uint32_t *fb, int stride) {
    for (int y = 0; y < H; y++) {
        uint32_t *row = fb + (size_t)y * stride;
        for (int x = 0; x < W; x++) row[x] = 0xff201c1au; // the desktop behind: near black
    }
    if (top) draw_tree(top->s, fb, stride);
    for (struct xdg *p = popups; p; p = p->next) {
        struct xdg *a = p;
        while (a && a->kind == XDG_POPUP) a = a->parent;
        if (p->mapped && a == top) draw_tree(p->s, fb, stride);
    }
}

// Frame callbacks answered. A CPU frame (hw false) leaves those of surfaces showing hardware
// buffers waiting: their frames are paced by the display hardware's own (ld_hw_presented).
static void send_frame_done(bool hw) {
    uint32_t t = now_ms();
    struct surface *keep = NULL, *next;
    for (struct surface *s = frame_list; s; s = next) {
        next = s->next_frame;
        if (!hw && (s->overlay || (s->buf && s->buf->hw))) {
            s->next_frame = keep;
            keep = s;
            continue;
        }
        s->in_frame_list = false;
        for (struct cb *f = s->frames; f;) {
            struct cb *n = f->next;
            ev(f->o, WL_CALLBACK_EVT_DONE, "u", t);
            destroy_obj(f->o);
            free(f);
            f = n;
        }
        s->frames = NULL;
    }
    frame_list = keep;
}

static uint32_t last_frame_done;

static void present(struct surface *s, struct buffer *b, const float *rect) {
    s->hw_new = false;
    hw_in_flight = true;
    buffer_hold(b); // the display's, until ld_hw_released
    b->on_display = true;
    int fence = s->fence;
    s->fence = -1;
    double p0 = mono();
    target.present_hw(target.ctx, b->hw, fence, b->width, b->height, rect, b);
    present_hw_time += mono() - p0;
    server_cost_frames++;
    hw_shown = true;
    hw_frames_pending = true;
    __atomic_add_fetch(&frame_count, 1, __ATOMIC_RELAXED);
}

// Hardware buffers go to the display hardware untouched: the shown window's own surface
// fills the screen (then the CPU frame is not drawn: returns true), or an overlay sits over
// the shown window where its client placed it (the CPU frame is drawn below as ever).
static bool render_hw(void) {
    struct xdg *top = shown_toplevel();
    struct surface *s = top ? top->s : NULL;
    struct buffer *b = s ? s->buf : NULL;
    if (b && b->hw && have_target && target.present_hw) {
        if (s->hw_new && !hw_in_flight) present(s, b, NULL);
        return true;
    }
    struct surface *o = overlay_s;
    struct buffer *ob = o ? o->buf : NULL;
    if (ob && ob->hw && have_target && target.present_hw) {
        if (o->hw_new && !hw_in_flight) {
            // The rectangle in the shown window's buffer pixels, to the screen's fractions.
            float r[4] = {(float)o->ox / W, (float)o->oy / H, (float)o->ow / W, (float)o->oh / H};
            struct buffer *tb = s ? s->buf : NULL;
            if (tb && tb->width > 0 && tb->height > 0) {
                int dw, dh;
                surface_size(s, &dw, &dh);
                double kx = (double)dw / tb->width, ky = (double)dh / tb->height;
                r[0] = (float)((s->x + o->ox * kx) / W);
                r[1] = (float)((s->y + o->oy * ky) / H);
                r[2] = (float)(o->ow * kx / W);
                r[3] = (float)(o->oh * ky / H);
            }
            static float last[4];
            if (memcmp(last, r, sizeof last)) {
                memcpy(last, r, sizeof last);
                note("overlay: asked %d,%d %dx%d; shown window at %d,%d, buffer %dx%d, viewport src %.0f,%.0f %.0fx%.0f dst %dx%d; "
                     "output %dx%d; placed at %.3f,%.3f %.3fx%.3f of the screen",
                     o->ox, o->oy, o->ow, o->oh, s ? s->x : -1, s ? s->y : -1, tb ? tb->width : 0, tb ? tb->height : 0,
                     s ? s->vsx : 0, s ? s->vsy : 0, s ? s->vsw : 0, s ? s->vsh : 0, s ? s->vdw : 0, s ? s->vdh : 0, W, H,
                     r[0], r[1], r[2], r[3]);
            }
            present(o, ob, r);
        }
        return false;
    }
    if (hw_shown && have_target && target.hide_hw) target.hide_hw(target.ctx);
    hw_shown = false;
    return false;
}

// Only the overlay changed: its frame alone, no CPU frame.
static void render_overlay(void) {
    double r0 = mono();
    hw_dirty = false;
    // Where the shown window is: from the last CPU frame's layout (the desktop's windows do not
    // move without one), not laid out again for each of the game's frames.
    pthread_mutex_lock(&target_lock);
    if (have_target) render_hw();
    server_cost_sum += mono() - r0;
    pthread_mutex_unlock(&target_lock);
}

static void render(void) {
    double r0 = mono();
    dirty = false;
    hw_dirty = false;
    layout(shown_toplevel());
    pthread_mutex_lock(&target_lock);
    if (have_target && render_hw()) {
        server_cost_sum += mono() - r0;
        pthread_mutex_unlock(&target_lock);
        return; // frame callbacks: when the display has it (ld_hw_presented)
    }
    if (have_target) {
        int stride = 0;
        uint32_t *fb = target.lock(target.ctx, W, H, &stride);
        if (fb) {
            draw_window(shown_toplevel(), fb, stride);
            target.post(target.ctx);
            __atomic_add_fetch(&frame_count, 1, __ATOMIC_RELAXED);
        }
    }
    pthread_mutex_unlock(&target_lock);
    if (have_target) {
        send_frame_done(false);
        last_frame_done = now_ms();
    }
}

// ------------------------------------------------------------------ input

static bool tree_hit(struct surface *s, double x, double y, struct surface **hit) {
    // Topmost first: subsurfaces above their parent, last above first. A surface takes the
    // pointer only in its input region: Firefox draws its page in a subsurface with an empty
    // one, and drops the clicks sent there.
    struct subsurface *k[64];
    int n = 0;
    for (struct subsurface *q = s->kids; q && n < 64; q = q->next) k[n++] = q;
    for (int i = n - 1; i >= 0; i--) {
        if (tree_hit(k[i]->s, x, y, hit)) return true;
    }
    int w, h;
    surface_size(s, &w, &h);
    if (s->buf && x >= s->x && y >= s->y && x < s->x + w && y < s->y + h &&
        (!s->input || region_has(s->input, x - s->x, y - s->y))) {
        *hit = s;
        return true;
    }
    return false;
}

static struct surface *surface_at(double x, double y) {
    layout(shown_toplevel());
    struct xdg *ps[64];
    int n = 0;
    for (struct xdg *p = popups; p && n < 64; p = p->next) {
        if (p->mapped) ps[n++] = p;
    }
    struct surface *hit = NULL;
    for (int i = n - 1; i >= 0; i--) {
        if (tree_hit(ps[i]->s, x, y, &hit)) return hit;
    }
    struct xdg *top = shown_toplevel();
    if (top && tree_hit(top->s, x, y, &hit)) return hit;
    return NULL;
}

static void pointer_send(struct client *c, uint32_t op, const char *sig, ...) {
    for (int i = 0; i < c->npointers; i++) {
        va_list ap;
        va_start(ap, sig);
        sendv(c, c->pointers[i]->id, op, sig, ap);
        va_end(ap);
    }
}

static void pointer_frame(struct client *c) {
    for (int i = 0; i < c->npointers; i++) {
        if (c->pointers[i]->version >= 5) ev(c->pointers[i], WL_POINTER_EVT_FRAME, "");
    }
}

static void pointer_enter(struct surface *s) {
    if (ptr_focus == s) return;
    if (ptr_focus) {
        struct client *c = ptr_focus->obj->c;
        pointer_send(c, WL_POINTER_EVT_LEAVE, "uo", next_serial(), ptr_focus->obj->id);
        pointer_frame(c);
    }
    ptr_focus = s;
    if (s) {
        struct client *c = s->obj->c;
        pointer_send(c, WL_POINTER_EVT_ENTER, "uoff", next_serial(), s->obj->id,
                     to_fixed(ptr_x - s->x), to_fixed(ptr_y - s->y));
        pointer_frame(c);
    }
}

static void pointer_refocus(void) {
    if (ptr_grab) return;
    pointer_enter(surface_at(ptr_x, ptr_y));
}

static void pointer_motion(double x, double y) {
    ptr_x = x;
    ptr_y = y;
    struct surface *s = ptr_grab ? ptr_grab : surface_at(x, y);
    if (ptr_grab) layout(shown_toplevel());
    pointer_enter(s);
    if (!s) return;
    struct client *c = s->obj->c;
    pointer_send(c, WL_POINTER_EVT_MOTION, "uff", now_ms(), to_fixed(x - s->x), to_fixed(y - s->y));
    pointer_frame(c);
}

static bool in_popup_chain(struct surface *s) {
    for (struct xdg *p = popups; p; p = p->next) {
        if (!p->mapped) continue;
        // s belongs to this popup's tree?
        for (struct surface *q = s; q;) {
            if (q == p->s) return true;
            q = q->sub ? q->sub->parent : NULL;
        }
    }
    return false;
}

static void dismiss_popups(void) {
    // Topmost first, as a grab chain ends.
    for (;;) {
        struct xdg *last = NULL;
        for (struct xdg *p = popups; p; p = p->next) {
            if (p->mapped && p->grab) last = p;
        }
        if (!last) break;
        send_popup_done(last);
        list_remove(&popups, last);
        last->mapped = false;
    }
    dirty = true;
    update_keyboard_focus();
}

static void pointer_button(int button, int pressed) {
    struct surface *s = ptr_grab ? ptr_grab : surface_at(ptr_x, ptr_y);
    if (pressed && buttons_down == 0) {
        bool grabbing = false;
        for (struct xdg *p = popups; p; p = p->next) grabbing |= p->mapped && p->grab;
        if (grabbing && (!s || !in_popup_chain(s))) {
            dismiss_popups();
            s = surface_at(ptr_x, ptr_y);
            pointer_enter(s);
            if (!s) return;
        }
    }
    if (pressed) {
        pressed_at = now_ms();
        if (buttons_down++ == 0) ptr_grab = s;
    } else if (buttons_down > 0 && --buttons_down == 0) {
        ptr_grab = NULL;
    }
    pointer_enter(s);
    if (s) {
        struct client *c = s->obj->c;
        pointer_send(c, WL_POINTER_EVT_BUTTON, "uuuu", next_serial(), now_ms(), (uint32_t)button,
                     pressed ? WL_POINTER_BUTTON_STATE_PRESSED : WL_POINTER_BUTTON_STATE_RELEASED);
        pointer_frame(c);
    }
    if (!pressed && buttons_down == 0) pointer_refocus();
}

static void pointer_axis(double dx, double dy) {
    struct surface *s = ptr_grab ? ptr_grab : surface_at(ptr_x, ptr_y);
    pointer_enter(s);
    if (!s) return;
    struct client *c = s->obj->c;
    uint32_t t = now_ms();
    for (int i = 0; i < c->npointers; i++) {
        struct object *p = c->pointers[i];
        if (p->version >= 5) ev(p, WL_POINTER_EVT_AXIS_SOURCE, "u", WL_POINTER_AXIS_SOURCE_WHEEL);
        if (dy != 0) ev(p, WL_POINTER_EVT_AXIS, "uuf", t, WL_POINTER_AXIS_VERTICAL_SCROLL, to_fixed(dy));
        if (dx != 0) ev(p, WL_POINTER_EVT_AXIS, "uuf", t, WL_POINTER_AXIS_HORIZONTAL_SCROLL, to_fixed(dx));
    }
    pointer_frame(c);
}

static void pointer_pan(double dx, double dy) {
    struct surface *s = ptr_grab ? ptr_grab : surface_at(ptr_x, ptr_y);
    pointer_enter(s);
    if (!s) return;
    struct client *c = s->obj->c;
    uint32_t t = now_ms();
    bool stop = dx == 0 && dy == 0;
    for (int i = 0; i < c->npointers; i++) {
        struct object *p = c->pointers[i];
        if (p->version >= 5) ev(p, WL_POINTER_EVT_AXIS_SOURCE, "u", WL_POINTER_AXIS_SOURCE_FINGER);
        if (dy != 0) ev(p, WL_POINTER_EVT_AXIS, "uuf", t, WL_POINTER_AXIS_VERTICAL_SCROLL, to_fixed(dy));
        if (dx != 0) ev(p, WL_POINTER_EVT_AXIS, "uuf", t, WL_POINTER_AXIS_HORIZONTAL_SCROLL, to_fixed(dx));
        if (stop && p->version >= 5) {
            ev(p, WL_POINTER_EVT_AXIS_STOP, "uu", t, WL_POINTER_AXIS_VERTICAL_SCROLL);
            ev(p, WL_POINTER_EVT_AXIS_STOP, "uu", t, WL_POINTER_AXIS_HORIZONTAL_SCROLL);
        }
    }
    pointer_frame(c);
}

static void pointer_pinch(double scale) {
    bool begin = !pinching && scale > 0;
    if (!pinching && !begin) return;
    pinching = scale > 0;
    if (!ptr_focus) return;
    struct client *c = ptr_focus->obj->c;
    for (int i = 0; i < c->npinches; i++) {
        struct object *p = c->pinches[i];
        if (begin) ev(p, ZWP_POINTER_GESTURE_PINCH_V1_EVT_BEGIN, "uuou", next_serial(), now_ms(), ptr_focus->obj->id, 2u);
        if (pinching) ev(p, ZWP_POINTER_GESTURE_PINCH_V1_EVT_UPDATE, "uffff", now_ms(), 0, 0, to_fixed(scale), 0);
        else ev(p, ZWP_POINTER_GESTURE_PINCH_V1_EVT_END, "uui", next_serial(), now_ms(), 0);
    }
}

static struct surface *keyboard_target(void) {
    struct xdg *last = NULL;
    for (struct xdg *p = popups; p; p = p->next) {
        if (p->mapped && p->grab) last = p;
    }
    if (last) return last->s;
    struct xdg *top = shown_toplevel();
    return top ? top->s : NULL;
}

static void keyboard_send(struct client *c, uint32_t op, const char *sig, ...) {
    for (int i = 0; i < c->nkeyboards; i++) {
        va_list ap;
        va_start(ap, sig);
        sendv(c, c->keyboards[i]->id, op, sig, ap);
        va_end(ap);
    }
}

static void update_keyboard_focus(void) {
    struct surface *s = keyboard_target();
    if (s == kb_focus) return;
    if (kb_focus) keyboard_send(kb_focus->obj->c, WL_KEYBOARD_EVT_LEAVE, "uo", next_serial(), kb_focus->obj->id);
    kb_focus = s;
    if (s) {
        struct client *c = s->obj->c;
        keyboard_send(c, WL_KEYBOARD_EVT_ENTER, "uoa", next_serial(), s->obj->id,
                      (uint32_t)(nkeys_down * sizeof(uint32_t)), keys_down);
        keyboard_send(c, WL_KEYBOARD_EVT_MODIFIERS, "uuuuu", next_serial(), mods_depressed, 0u, mods_locked, 0u);
    }
}

// The XKB real modifiers of Lampara's keymap (pc+us): Shift, Lock, Control, Mod1 (Alt),
// Mod2 (NumLock), Mod4 (Super).
static uint32_t modifier_of(int key) {
    switch (key) {
    case 42: case 54: return 1;    // Shift
    case 29: case 97: return 4;    // Control
    case 56: case 100: return 8;   // Alt
    case 125: case 126: return 64; // Super
    default: return 0;
    }
}

static void key_event(int key, int pressed) {
    if (pressed) {
        bool have = false;
        for (int i = 0; i < nkeys_down; i++) have |= keys_down[i] == (uint32_t)key;
        if (!have && nkeys_down < 64) keys_down[nkeys_down++] = (uint32_t)key;
    } else {
        for (int i = 0; i < nkeys_down; i++) {
            if (keys_down[i] == (uint32_t)key) {
                keys_down[i] = keys_down[--nkeys_down];
                break;
            }
        }
    }
    uint32_t old_dep = mods_depressed, old_lock = mods_locked;
    uint32_t m = modifier_of(key);
    if (m) {
        // Depressed while any key of that modifier is down.
        mods_depressed = 0;
        for (int i = 0; i < nkeys_down; i++) mods_depressed |= modifier_of((int)keys_down[i]);
    }
    if (key == 58 && pressed) mods_locked ^= 2; // Caps Lock
    update_keyboard_focus();
    if (!kb_focus) return;
    struct client *c = kb_focus->obj->c;
    keyboard_send(c, WL_KEYBOARD_EVT_KEY, "uuuu", next_serial(), now_ms(), (uint32_t)key,
                  pressed ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED);
    if (mods_depressed != old_dep || mods_locked != old_lock) {
        keyboard_send(c, WL_KEYBOARD_EVT_MODIFIERS, "uuuuu", next_serial(), mods_depressed, 0u, mods_locked, 0u);
    }
}

// Raw pointer motion (a camera drag, the gyroscope): to the focused client's relative
// pointers; the pointer itself moves too unless a lock holds it.
static void pointer_relative(double dx, double dy) {
    struct surface *s = lock_s ? lock_s : ptr_grab ? ptr_grab : ptr_focus;
    if (!s) {
        struct xdg *top = shown_toplevel();
        s = top ? top->s : NULL;
    }
    if (!s) return;
    if (!lock_s) {
        double x = ptr_x + dx, y = ptr_y + dy;
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x > W - 1) x = W - 1;
        if (y > H - 1) y = H - 1;
        pointer_motion(x, y);
    } else {
        pointer_enter(s);
    }
    struct client *c = s->obj->c;
    if (!c->nrelptrs) return;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t us = (uint64_t)ts.tv_sec * 1000000u + (uint64_t)ts.tv_nsec / 1000u;
    for (int i = 0; i < c->nrelptrs; i++)
        ev(c->relptrs[i], ZWP_RELATIVE_POINTER_V1_EVT_RELATIVE_MOTION, "uuffff", (uint32_t)(us >> 32), (uint32_t)us,
           to_fixed(dx), to_fixed(dy), to_fixed(dx), to_fixed(dy));
    pointer_frame(c);
}

// ------------------------------------------------------------------ globals

struct global {
    enum iface iface;
};

static const struct global GLOBALS[] = {
    {IF_WL_COMPOSITOR}, {IF_WL_SUBCOMPOSITOR}, {IF_WL_SHM}, {IF_WL_OUTPUT}, {IF_WL_SEAT},
    {IF_WL_DATA_DEVICE_MANAGER}, {IF_XDG_WM_BASE}, {IF_WP_VIEWPORTER}, {IF_ZXDG_OUTPUT_MANAGER_V1},
    {IF_LAMPARA_HARDWARE_BUFFER_V1}, // only where the platform has hardware buffers
    {IF_ZWP_RELATIVE_POINTER_MANAGER_V1}, {IF_ZWP_POINTER_CONSTRAINTS_V1},
    {IF_ZWP_POINTER_GESTURES_V1},
};

static bool offered(enum iface f) { return f != IF_LAMPARA_HARDWARE_BUFFER_V1 || platform.hw_import; }
#define NGLOBALS (sizeof GLOBALS / sizeof GLOBALS[0])

static void send_output(struct object *o) {
    int mm_w = W * 254 / 1600, mm_h = H * 254 / 1600; // about 160 logical pixels an inch
    ev(o, WL_OUTPUT_EVT_GEOMETRY, "iiiiissi", 0, 0, mm_w, mm_h, WL_OUTPUT_SUBPIXEL_UNKNOWN, "Lampara", "Display",
       WL_OUTPUT_TRANSFORM_NORMAL);
    ev(o, WL_OUTPUT_EVT_MODE, "uiii", WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED, W, H, 60000);
    if (o->version >= 2) ev(o, WL_OUTPUT_EVT_SCALE, "i", 1);
    if (o->version >= 4) {
        ev(o, WL_OUTPUT_EVT_NAME, "s", "LAMPARA-1");
        ev(o, WL_OUTPUT_EVT_DESCRIPTION, "s", "Lampara display");
    }
    if (o->version >= 2) ev(o, WL_OUTPUT_EVT_DONE, "");
}

static void send_xdg_output(struct object *x) {
    ev(x, ZXDG_OUTPUT_V1_EVT_LOGICAL_POSITION, "ii", 0, 0);
    ev(x, ZXDG_OUTPUT_V1_EVT_LOGICAL_SIZE, "ii", W, H);
    if (x->version >= 2) {
        ev(x, ZXDG_OUTPUT_V1_EVT_NAME, "s", "LAMPARA-1");
        ev(x, ZXDG_OUTPUT_V1_EVT_DESCRIPTION, "s", "Lampara display");
    }
    if (x->version < 3) ev(x, ZXDG_OUTPUT_V1_EVT_DONE, "");
}

static void bind_global(struct client *c, uint32_t name, const char *iface, uint32_t version, uint32_t id) {
    if (name < 1 || name > NGLOBALS) {
        post_error(c, 2, WL_DISPLAY_ERROR_INVALID_OBJECT, "no such global");
        return;
    }
    enum iface f = GLOBALS[name - 1].iface;
    if (!offered(f) || strcmp(iface, IFACES[f].name) != 0 || version == 0 || version > (uint32_t)IFACES[f].version) {
        post_error(c, 2, WL_DISPLAY_ERROR_INVALID_OBJECT, "bad interface or version for global");
        return;
    }
    struct object *o = new_obj(c, id, f, version, NULL);
    if (!o) return;
    switch (f) {
    case IF_WL_SHM:
        ev(o, WL_SHM_EVT_FORMAT, "u", WL_SHM_FORMAT_ARGB8888);
        ev(o, WL_SHM_EVT_FORMAT, "u", WL_SHM_FORMAT_XRGB8888);
        break;
    case IF_WL_OUTPUT:
        if (c->noutputs < 8) c->outputs[c->noutputs++] = o;
        send_output(o);
        break;
    case IF_LAMPARA_HARDWARE_BUFFER_V1:
        if (c->nhwbs < 8) c->hwbs[c->nhwbs++] = o;
        if (version >= 2 && native_w > 0) ev(o, LAMPARA_HARDWARE_BUFFER_V1_EVT_NATIVE_SIZE, "ii", native_w, native_h);
        break;
    case IF_WL_SEAT:
        ev(o, WL_SEAT_EVT_CAPABILITIES, "u", WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD);
        if (version >= 2) ev(o, WL_SEAT_EVT_NAME, "s", "seat0");
        break;
    default:
        break;
    }
}

// ------------------------------------------------------------------ requests

static void req_display(struct client *c, struct object *o, int op, union arg *a) {
    (void)o;
    if (op == WL_DISPLAY_REQ_SYNC) {
        struct object *cb = new_obj(c, a[0].u, IF_WL_CALLBACK, 1, NULL);
        if (!cb) return;
        ev(cb, WL_CALLBACK_EVT_DONE, "u", next_serial());
        destroy_obj(cb);
    } else if (op == WL_DISPLAY_REQ_GET_REGISTRY) {
        struct object *r = new_obj(c, a[0].u, IF_WL_REGISTRY, 1, NULL);
        if (!r) return;
        for (uint32_t i = 0; i < NGLOBALS; i++) {
            enum iface f = GLOBALS[i].iface;
            if (offered(f)) ev(r, WL_REGISTRY_EVT_GLOBAL, "usu", i + 1, IFACES[f].name, (uint32_t)IFACES[f].version);
        }
    }
}

static struct surface *surface_of(struct client *c, uint32_t id) {
    struct object *o = get_obj(c, id);
    return o && o->iface == IF_WL_SURFACE ? o->data : NULL;
}

static void req_surface(struct client *c, struct object *o, int op, union arg *a) {
    struct surface *s = o->data;
    switch (op) {
    case WL_SURFACE_REQ_DESTROY:
        destroy_obj(o);
        break;
    case WL_SURFACE_REQ_ATTACH: {
        struct buffer *b = NULL;
        if (a[0].u) {
            struct object *bo = get_obj(c, a[0].u);
            if (!bo || bo->iface != IF_WL_BUFFER) {
                post_error(c, o->id, WL_DISPLAY_ERROR_INVALID_OBJECT, "not a buffer");
                return;
            }
            b = bo->data;
        }
        buffer_hold(b);
        buffer_drop(s->pend_buf);
        s->pend_buf = b;
        s->pend_attached = true;
        break;
    }
    case WL_SURFACE_REQ_FRAME: {
        struct object *cbo = new_obj(c, a[0].u, IF_WL_CALLBACK, 1, NULL);
        if (!cbo) return;
        struct cb *f = calloc(1, sizeof *f);
        if (!f) return;
        f->o = cbo;
        struct cb **end = &s->pend_frames;
        while (*end) end = &(*end)->next;
        *end = f;
        break;
    }
    case WL_SURFACE_REQ_COMMIT:
        surface_commit(s);
        break;
    case WL_SURFACE_REQ_SET_BUFFER_SCALE:
        if (a[0].i < 1) {
            post_error(c, o->id, WL_SURFACE_ERROR_INVALID_SCALE, "scale below 1");
            return;
        }
        s->pend_scale = a[0].i;
        break;
    case WL_SURFACE_REQ_SET_INPUT_REGION: {
        struct region *g = NULL; // no region: the whole surface
        if (a[0].u) {
            struct object *ro = get_obj(c, a[0].u);
            if (!ro || ro->iface != IF_WL_REGION) {
                post_error(c, o->id, WL_DISPLAY_ERROR_INVALID_OBJECT, "not a region");
                return;
            }
            g = region_copy(ro->data);
            if (!g) {
                c->dead = true;
                return;
            }
        }
        region_free(s->pend_input);
        s->pend_input = g;
        s->pend_input_set = true;
        break;
    }
    default: // damage, opaque region, transform, offset: the whole surface is drawn each frame
        break;
    }
}

static void req_shm(struct client *c, struct object *o, int op, union arg *a) {
    if (o->iface == IF_WL_SHM) {
        if (op != WL_SHM_REQ_CREATE_POOL) return;
        int fd = a[1].h;
        a[1].h = -1; // taken
        if (a[2].i <= 0) {
            close(fd);
            post_error(c, o->id, WL_SHM_ERROR_INVALID_STRIDE, "bad pool size");
            return;
        }
        struct pool *p = calloc(1, sizeof *p);
        if (!p) {
            close(fd);
            return;
        }
        p->refs = 1;
        p->fd = fd;
        p->size = (size_t)a[2].i;
        p->data = mmap(NULL, p->size, PROT_READ, MAP_SHARED, fd, 0);
        if (p->data == MAP_FAILED) {
            p->data = NULL;
            pool_unref(p);
            post_error(c, o->id, WL_SHM_ERROR_INVALID_FD, "cannot map the pool");
            return;
        }
        if (!new_obj(c, a[0].u, IF_WL_SHM_POOL, 1, p)) pool_unref(p);
        return;
    }
    struct pool *p = o->data;
    switch (op) {
    case WL_SHM_POOL_REQ_CREATE_BUFFER: {
        int32_t off = a[1].i, w = a[2].i, h = a[3].i, stride = a[4].i;
        uint32_t fmt = a[5].u;
        if (fmt != WL_SHM_FORMAT_ARGB8888 && fmt != WL_SHM_FORMAT_XRGB8888) {
            post_error(c, o->id, WL_SHM_ERROR_INVALID_FORMAT, "format not offered");
            return;
        }
        if (w <= 0 || h <= 0 || stride < w * 4 || off < 0 ||
            (size_t)off + (size_t)stride * (size_t)h > p->size) {
            post_error(c, o->id, WL_SHM_ERROR_INVALID_STRIDE, "buffer outside the pool");
            return;
        }
        struct buffer *b = calloc(1, sizeof *b);
        if (!b) return;
        b->pool = p;
        p->refs++;
        b->offset = off;
        b->width = w;
        b->height = h;
        b->stride = stride;
        b->format = fmt;
        b->obj = new_obj(c, a[0].u, IF_WL_BUFFER, 1, b);
        if (!b->obj) {
            pool_unref(p);
            free(b);
        }
        break;
    }
    case WL_SHM_POOL_REQ_DESTROY:
        destroy_obj(o);
        break;
    case WL_SHM_POOL_REQ_RESIZE: {
        if (a[0].i < 0 || (size_t)a[0].i < p->size) {
            post_error(c, o->id, WL_SHM_ERROR_INVALID_STRIDE, "pools only grow");
            return;
        }
        void *m = mmap(NULL, (size_t)a[0].i, PROT_READ, MAP_SHARED, p->fd, 0);
        if (m == MAP_FAILED) {
            post_error(c, o->id, WL_SHM_ERROR_INVALID_FD, "cannot map the pool");
            return;
        }
        munmap(p->data, p->size);
        p->data = m;
        p->size = (size_t)a[0].i;
        break;
    }
    }
}

static struct object *seat_device(struct client *c, uint32_t id, enum iface f, uint32_t version) {
    return new_obj(c, id, f, version, NULL);
}

static void req_seat(struct client *c, struct object *o, int op, union arg *a) {
    switch (o->iface) {
    case IF_WL_SEAT:
        if (op == WL_SEAT_REQ_GET_POINTER) {
            struct object *p = seat_device(c, a[0].u, IF_WL_POINTER, o->version);
            if (p && c->npointers < 8) c->pointers[c->npointers++] = p;
        } else if (op == WL_SEAT_REQ_GET_KEYBOARD) {
            struct object *k = seat_device(c, a[0].u, IF_WL_KEYBOARD, o->version);
            if (!k) return;
            if (c->nkeyboards < 8) c->keyboards[c->nkeyboards++] = k;
            ev(k, WL_KEYBOARD_EVT_KEYMAP, "uhu", WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, keymap_fd, (uint32_t)keymap_size);
            if (k->version >= 4) ev(k, WL_KEYBOARD_EVT_REPEAT_INFO, "ii", 30, 400);
            if (kb_focus && kb_focus->obj->c == c) {
                ev(k, WL_KEYBOARD_EVT_ENTER, "uoa", next_serial(), kb_focus->obj->id,
                   (uint32_t)(nkeys_down * sizeof(uint32_t)), keys_down);
                ev(k, WL_KEYBOARD_EVT_MODIFIERS, "uuuuu", next_serial(), mods_depressed, 0u, mods_locked, 0u);
            }
        } else if (op == WL_SEAT_REQ_GET_TOUCH) {
            seat_device(c, a[0].u, IF_WL_TOUCH, o->version);
        } else if (op == WL_SEAT_REQ_RELEASE) {
            destroy_obj(o);
        }
        break;
    case IF_WL_POINTER:
        if (op == WL_POINTER_REQ_SET_CURSOR) {
            struct surface *s = a[1].u ? surface_of(c, a[1].u) : NULL;
            if (s && s->role == ROLE_NONE) s->role = ROLE_CURSOR; // not drawn: a touch screen
        } else if (op == WL_POINTER_REQ_RELEASE) {
            destroy_obj(o);
        }
        break;
    case IF_WL_KEYBOARD:
    case IF_WL_TOUCH:
        if (op == 0) destroy_obj(o); // release
        break;
    default:
        break;
    }
}

// A window shown on top, hidden (it runs on), maximized or restored, by the platform's buttons
// (ld_window) or the program's own; or asked to close.
static void window_set(struct xdg *x, int action) {
    switch (action) {
    case LD_WINDOW_SHOW:
        x->minimized = false;
        if (x->mapped) list_append(&toplevels, x);
        break;
    case LD_WINDOW_MINIMIZE:
        popups_done(x);
        x->minimized = true;
        break;
    case LD_WINDOW_MAXIMIZE:
    case LD_WINDOW_RESTORE:
        // A new window fills the screen, whatever state the program starts in (Chromium asks
        // for "not maximized" before its first frame).
        if (action == LD_WINDOW_RESTORE && !x->mapped) return;
        x->restored = action == LD_WINDOW_RESTORE;
        if (x->initial_sent) send_toplevel_configure(x); // else the first configure says it
        break;
    case LD_WINDOW_CLOSE:
        if (x->role) ev(x->role, XDG_TOPLEVEL_EVT_CLOSE, "");
        return;
    default:
        return;
    }
    dirty = true;
    count_windows();
    update_keyboard_focus();
    pointer_refocus();
}

static void req_xdg(struct client *c, struct object *o, int op, union arg *a) {
    switch (o->iface) {
    case IF_XDG_WM_BASE:
        if (op == XDG_WM_BASE_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == XDG_WM_BASE_REQ_CREATE_POSITIONER) {
            struct positioner *p = calloc(1, sizeof *p);
            if (p && !new_obj(c, a[0].u, IF_XDG_POSITIONER, o->version, p)) free(p);
        } else if (op == XDG_WM_BASE_REQ_GET_XDG_SURFACE) {
            struct surface *s = surface_of(c, a[1].u);
            if (!s || s->role != ROLE_NONE || s->buf) {
                post_error(c, o->id, XDG_WM_BASE_ERROR_ROLE, "surface already has a role or a buffer");
                return;
            }
            struct xdg *x = calloc(1, sizeof *x);
            if (!x) return;
            x->s = s;
            x->obj = new_obj(c, a[0].u, IF_XDG_SURFACE, o->version, x);
            if (!x->obj) {
                free(x);
                return;
            }
            s->role = ROLE_XDG;
            s->xdg = x;
        }
        break;
    case IF_XDG_POSITIONER: {
        struct positioner *p = o->data;
        switch (op) {
        case XDG_POSITIONER_REQ_DESTROY: destroy_obj(o); break;
        case XDG_POSITIONER_REQ_SET_SIZE: p->w = a[0].i; p->h = a[1].i; break;
        case XDG_POSITIONER_REQ_SET_ANCHOR_RECT: p->ax = a[0].i; p->ay = a[1].i; p->aw = a[2].i; p->ah = a[3].i; break;
        case XDG_POSITIONER_REQ_SET_ANCHOR: p->anchor = a[0].u; break;
        case XDG_POSITIONER_REQ_SET_GRAVITY: p->gravity = a[0].u; break;
        case XDG_POSITIONER_REQ_SET_OFFSET: p->ox = a[0].i; p->oy = a[1].i; break;
        default: break;
        }
        break;
    }
    case IF_XDG_SURFACE: {
        struct xdg *x = o->data;
        switch (op) {
        case XDG_SURFACE_REQ_DESTROY:
            destroy_obj(o);
            break;
        case XDG_SURFACE_REQ_GET_TOPLEVEL:
            if (x->role) {
                post_error(c, o->id, XDG_SURFACE_ERROR_ALREADY_CONSTRUCTED, "role already given");
                return;
            }
            x->kind = XDG_TOPLEVEL;
            x->id = next_window_id++;
            x->role = new_obj(c, a[0].u, IF_XDG_TOPLEVEL, o->version, x);
            if (x->role && x->role->version >= 5) {
                // Programs drawing their own title bar (Chromium, GTK) show these buttons.
                uint32_t caps[3] = {XDG_TOPLEVEL_WM_CAPABILITIES_MAXIMIZE, XDG_TOPLEVEL_WM_CAPABILITIES_FULLSCREEN,
                                    XDG_TOPLEVEL_WM_CAPABILITIES_MINIMIZE};
                ev(x->role, XDG_TOPLEVEL_EVT_WM_CAPABILITIES, "a", (uint32_t)sizeof caps, caps);
            }
            break;
        case XDG_SURFACE_REQ_GET_POPUP: {
            if (x->role) {
                post_error(c, o->id, XDG_SURFACE_ERROR_ALREADY_CONSTRUCTED, "role already given");
                return;
            }
            struct object *po = get_obj(c, a[2].u);
            struct object *pa = a[1].u ? get_obj(c, a[1].u) : NULL;
            if (!po || po->iface != IF_XDG_POSITIONER) {
                post_error(c, o->id, XDG_WM_BASE_ERROR_INVALID_POSITIONER, "not a positioner");
                return;
            }
            x->kind = XDG_POPUP;
            x->pos = *(struct positioner *)po->data;
            x->parent = pa && pa->iface == IF_XDG_SURFACE ? pa->data : NULL;
            x->role = new_obj(c, a[0].u, IF_XDG_POPUP, o->version, x);
            break;
        }
        case XDG_SURFACE_REQ_SET_WINDOW_GEOMETRY:
            x->pgx = a[0].i;
            x->pgy = a[1].i;
            x->pgw = a[2].i;
            x->pgh = a[3].i;
            x->pend_geom = true;
            break;
        case XDG_SURFACE_REQ_ACK_CONFIGURE:
            x->acked = true;
            break;
        }
        break;
    }
    case IF_XDG_TOPLEVEL: {
        // The program's own title bar buttons; fullscreen is maximized here. Sizes it asks
        // for are not taken: a window fills the output or three quarters of it.
        struct xdg *x = o->data;
        switch (op) {
        case XDG_TOPLEVEL_REQ_DESTROY: destroy_obj(o); break;
        case XDG_TOPLEVEL_REQ_SET_TITLE: {
            const char *t = a[0].s ? a[0].s : "";
            size_t i = 0;
            for (; t[i] && i < sizeof x->title - 1; i++) x->title[i] = (unsigned char)t[i] < ' ' ? ' ' : t[i];
            x->title[i] = 0;
            count_windows();
            break;
        }
        case XDG_TOPLEVEL_REQ_SET_MAXIMIZED: case XDG_TOPLEVEL_REQ_SET_FULLSCREEN: window_set(x, LD_WINDOW_MAXIMIZE); break;
        case XDG_TOPLEVEL_REQ_UNSET_MAXIMIZED:
            // Only as the answer to a press (its title bar's button): a script that sets the
            // window's size would leave it small on the phone's screen.
            window_set(x, x->restored || now_ms() - pressed_at < 1000 ? LD_WINDOW_RESTORE : LD_WINDOW_MAXIMIZE);
            break;
        case XDG_TOPLEVEL_REQ_UNSET_FULLSCREEN: window_set(x, x->restored ? LD_WINDOW_RESTORE : LD_WINDOW_MAXIMIZE); break;
        case XDG_TOPLEVEL_REQ_SET_MINIMIZED: window_set(x, LD_WINDOW_MINIMIZE); break;
        default: break;
        }
        break;
    }
    case IF_XDG_POPUP: {
        struct xdg *x = o->data;
        if (op == XDG_POPUP_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == XDG_POPUP_REQ_GRAB) {
            x->grab = true;
        } else if (op == XDG_POPUP_REQ_REPOSITION) {
            struct object *po = get_obj(c, a[0].u);
            if (po && po->iface == IF_XDG_POSITIONER) x->pos = *(struct positioner *)po->data;
            ev(o, XDG_POPUP_EVT_REPOSITIONED, "u", a[1].u);
            send_popup_configure(x);
        }
        break;
    }
    default:
        break;
    }
}

// lampara_hardware_buffer_v1: a wl_buffer around a hardware buffer the client sent on a
// socket, and the acquire fence for a surface's next commit.
static void req_hardware_buffer(struct client *c, struct object *o, int op, union arg *a) {
    switch (op) {
    case LAMPARA_HARDWARE_BUFFER_V1_REQ_DESTROY:
        for (int i = 0; i < c->nhwbs; i++)
            if (c->hwbs[i] == o) c->hwbs[i] = c->hwbs[--c->nhwbs];
        destroy_obj(o);
        break;
    case LAMPARA_HARDWARE_BUFFER_V1_REQ_CREATE_BUFFER: {
        int sock = a[1].h;
        a[1].h = -1; // taken: the platform closes it
        void *hw = a[2].i > 0 && a[3].i > 0 && platform.hw_import ? platform.hw_import(sock, a[2].i, a[3].i) : NULL;
        if (!platform.hw_import) close(sock);
        if (!hw) {
            post_error(c, o->id, LAMPARA_HARDWARE_BUFFER_V1_ERROR_BAD_BUFFER, "hardware buffer not received");
            return;
        }
        struct buffer *b = calloc(1, sizeof *b);
        if (!b) {
            platform.hw_free(hw);
            return;
        }
        b->hw = hw;
        c->hw_client = true;
        b->width = a[2].i;
        b->height = a[3].i;
        b->obj = new_obj(c, a[0].u, IF_WL_BUFFER, 1, b);
        if (!b->obj) buffer_free(b);
        break;
    }
    case LAMPARA_HARDWARE_BUFFER_V1_REQ_SET_ACQUIRE_FENCE: {
        struct surface *s = surface_of(c, a[0].u);
        int fd = a[1].h;
        a[1].h = -1;
        if (!s) {
            close(fd);
            post_error(c, o->id, WL_DISPLAY_ERROR_INVALID_OBJECT, "not a surface");
            return;
        }
        if (s->pend_fence >= 0) close(s->pend_fence);
        s->pend_fence = fd;
        break;
    }
    case LAMPARA_HARDWARE_BUFFER_V1_REQ_SET_OVERLAY: {
        struct surface *s = surface_of(c, a[0].u);
        if (!s || (s->role != ROLE_NONE && !s->overlay)) {
            post_error(c, o->id, WL_DISPLAY_ERROR_INVALID_OBJECT, "not a surface without a role");
            return;
        }
        s->overlay = a[3].i > 0 && a[4].i > 0;
        s->ox = a[1].i;
        s->oy = a[2].i;
        s->ow = a[3].i;
        s->oh = a[4].i;
        if (s->overlay) {
            overlay_s = s;
            s->hw_new = s->buf && s->buf->hw;   // shown where it now is
        } else if (overlay_s == s) {
            overlay_s = NULL;
        }
        hw_dirty = true;
        break;
    }
    }
}

static void req_other(struct client *c, struct object *o, int op, union arg *a) {
    switch (o->iface) {
    case IF_WL_REGISTRY:
        if (op == WL_REGISTRY_REQ_BIND) bind_global(c, a[0].u, a[1].s, a[2].u, a[3].u);
        break;
    case IF_WL_COMPOSITOR:
        if (op == WL_COMPOSITOR_REQ_CREATE_SURFACE) {
            struct surface *s = calloc(1, sizeof *s);
            if (!s) return;
            s->scale = s->pend_scale = 1;
            s->pend_fence = s->fence = -1;
            s->vsw = s->vsh = -1;
            s->vdw = s->vdh = -1;
            s->obj = new_obj(c, a[0].u, IF_WL_SURFACE, o->version, s);
            if (!s->obj) free(s);
        } else if (op == WL_COMPOSITOR_REQ_CREATE_REGION) {
            struct region *g = calloc(1, sizeof *g);
            if (!g) {
                c->dead = true;
                return;
            }
            if (!new_obj(c, a[0].u, IF_WL_REGION, 1, g)) free(g);
        }
        break;
    case IF_WL_REGION:
        if (op == WL_REGION_REQ_DESTROY) destroy_obj(o);
        else if (!region_add(o->data, a[0].i, a[1].i, a[2].i, a[3].i, op == WL_REGION_REQ_ADD)) c->dead = true;
        break;
    case IF_LAMPARA_HARDWARE_BUFFER_V1:
        req_hardware_buffer(c, o, op, a);
        break;
    case IF_ZWP_RELATIVE_POINTER_MANAGER_V1:
        if (op == ZWP_RELATIVE_POINTER_MANAGER_V1_REQ_DESTROY) destroy_obj(o);
        else if (op == ZWP_RELATIVE_POINTER_MANAGER_V1_REQ_GET_RELATIVE_POINTER) {
            struct object *r = new_obj(c, a[0].u, IF_ZWP_RELATIVE_POINTER_V1, 1, NULL);
            if (r && c->nrelptrs < 8) c->relptrs[c->nrelptrs++] = r;
        }
        break;
    case IF_ZWP_RELATIVE_POINTER_V1:
        if (op == ZWP_RELATIVE_POINTER_V1_REQ_DESTROY) destroy_obj(o);
        break;
    case IF_ZWP_POINTER_GESTURES_V1:
        if (op == ZWP_POINTER_GESTURES_V1_REQ_GET_SWIPE_GESTURE) {
            new_obj(c, a[0].u, IF_ZWP_POINTER_GESTURE_SWIPE_V1, 1, NULL); // never sent
        } else if (op == ZWP_POINTER_GESTURES_V1_REQ_GET_PINCH_GESTURE) {
            struct object *p = new_obj(c, a[0].u, IF_ZWP_POINTER_GESTURE_PINCH_V1, 1, NULL);
            if (p && c->npinches < 8) c->pinches[c->npinches++] = p;
        }
        break;
    case IF_ZWP_POINTER_GESTURE_SWIPE_V1:
    case IF_ZWP_POINTER_GESTURE_PINCH_V1:
        if (op == 0) destroy_obj(o); // destroy
        break;
    case IF_ZWP_POINTER_CONSTRAINTS_V1:
        if (op == ZWP_POINTER_CONSTRAINTS_V1_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == ZWP_POINTER_CONSTRAINTS_V1_REQ_LOCK_POINTER) {
            // Granted at once: the game's window is the one on the screen.
            struct surface *ls = surface_of(c, a[1].u);
            struct object *l = new_obj(c, a[0].u, IF_ZWP_LOCKED_POINTER_V1, 1, ls);
            if (!l) return;
            if (lock_o) ev(lock_o, ZWP_LOCKED_POINTER_V1_EVT_UNLOCKED, "");
            lock_o = l;
            lock_s = ls;
            locked_now = 1;
            ev(l, ZWP_LOCKED_POINTER_V1_EVT_LOCKED, "");
        } else if (op == ZWP_POINTER_CONSTRAINTS_V1_REQ_CONFINE_POINTER) {
            // The pointer never leaves the screen: confined as asked.
            struct object *f = new_obj(c, a[0].u, IF_ZWP_CONFINED_POINTER_V1, 1, NULL);
            if (f) ev(f, ZWP_CONFINED_POINTER_V1_EVT_CONFINED, "");
        }
        break;
    case IF_ZWP_LOCKED_POINTER_V1:
    case IF_ZWP_CONFINED_POINTER_V1:
        if (op == 0) destroy_obj(o); // destroy; hints and regions need nothing
        break;
    case IF_WL_BUFFER:
        if (op == WL_BUFFER_REQ_DESTROY) destroy_obj(o);
        break;
    case IF_WL_OUTPUT:
        if (op == WL_OUTPUT_REQ_RELEASE) destroy_obj(o);
        break;
    case IF_WL_SUBCOMPOSITOR:
        if (op == WL_SUBCOMPOSITOR_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == WL_SUBCOMPOSITOR_REQ_GET_SUBSURFACE) {
            struct surface *s = surface_of(c, a[1].u), *parent = surface_of(c, a[2].u);
            if (!s || !parent || s == parent || s->role != ROLE_NONE) {
                post_error(c, o->id, WL_SUBCOMPOSITOR_ERROR_BAD_SURFACE, "bad subsurface");
                return;
            }
            struct subsurface *k = calloc(1, sizeof *k);
            if (!k) return;
            k->s = s;
            k->parent = parent;
            k->obj = new_obj(c, a[0].u, IF_WL_SUBSURFACE, 1, k);
            if (!k->obj) {
                free(k);
                return;
            }
            s->role = ROLE_SUB;
            s->sub = k;
            struct subsurface **end = &parent->kids;
            while (*end) end = &(*end)->next;
            *end = k;
        }
        break;
    case IF_WL_SUBSURFACE: {
        struct subsurface *k = o->data;
        if (op == WL_SUBSURFACE_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == WL_SUBSURFACE_REQ_SET_POSITION && k->parent) {
            k->px = a[0].i;
            k->py = a[1].i;
            k->pend_pos = true;
        } else if ((op == WL_SUBSURFACE_REQ_PLACE_ABOVE || op == WL_SUBSURFACE_REQ_PLACE_BELOW) && k->parent) {
            // Reorder among the siblings: above or below the named sibling (the parent itself
            // counts as below every child here).
            struct surface *ref = surface_of(c, a[0].u);
            struct subsurface **p;
            for (p = &k->parent->kids; *p; p = &(*p)->next) {
                if (*p == k) {
                    *p = k->next;
                    break;
                }
            }
            k->next = NULL;
            struct subsurface **at = &k->parent->kids;
            if (ref && ref != k->parent) {
                for (struct subsurface **q = &k->parent->kids; *q; q = &(*q)->next) {
                    if ((*q)->s == ref) {
                        at = op == WL_SUBSURFACE_REQ_PLACE_ABOVE ? &(*q)->next : q;
                        break;
                    }
                }
            } else if (op == WL_SUBSURFACE_REQ_PLACE_ABOVE) {
                while (*at) at = &(*at)->next;
            }
            k->next = *at;
            *at = k;
            dirty = true;
        }
        break;
    }
    case IF_WL_DATA_DEVICE_MANAGER:
        if (op == WL_DATA_DEVICE_MANAGER_REQ_CREATE_DATA_SOURCE) new_obj(c, a[0].u, IF_WL_DATA_SOURCE, o->version, NULL);
        else if (op == WL_DATA_DEVICE_MANAGER_REQ_GET_DATA_DEVICE) new_obj(c, a[0].u, IF_WL_DATA_DEVICE, o->version, NULL);
        break;
    case IF_WL_DATA_SOURCE:
        if (op == WL_DATA_SOURCE_REQ_DESTROY) destroy_obj(o);
        break;
    case IF_WL_DATA_DEVICE:
        if (op == WL_DATA_DEVICE_REQ_RELEASE) destroy_obj(o);
        break;
    case IF_WL_DATA_OFFER:
        if (op == WL_DATA_OFFER_REQ_DESTROY) destroy_obj(o);
        break;
    case IF_WP_VIEWPORTER:
        if (op == WP_VIEWPORTER_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == WP_VIEWPORTER_REQ_GET_VIEWPORT) {
            struct surface *s = surface_of(c, a[1].u);
            if (!s || s->vp) {
                post_error(c, o->id, WP_VIEWPORTER_ERROR_VIEWPORT_EXISTS, "surface already has a viewport");
                return;
            }
            struct viewport *v = calloc(1, sizeof *v);
            if (!v) return;
            v->s = s;
            v->sx = v->sy = 0;
            v->sw = v->sh = -1;
            v->dw = v->dh = -1;
            v->obj = new_obj(c, a[0].u, IF_WP_VIEWPORT, 1, v);
            if (!v->obj) {
                free(v);
                return;
            }
            s->vp = v;
        }
        break;
    case IF_WP_VIEWPORT: {
        struct viewport *v = o->data;
        if (op == WP_VIEWPORT_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == WP_VIEWPORT_REQ_SET_SOURCE) {
            v->sx = from_fixed(a[0].i);
            v->sy = from_fixed(a[1].i);
            v->sw = from_fixed(a[2].i);
            v->sh = from_fixed(a[3].i);
            v->changed = true;
        } else if (op == WP_VIEWPORT_REQ_SET_DESTINATION) {
            v->dw = a[0].i;
            v->dh = a[1].i;
            v->changed = true;
        }
        break;
    }
    case IF_ZXDG_OUTPUT_MANAGER_V1:
        if (op == ZXDG_OUTPUT_MANAGER_V1_REQ_DESTROY) {
            destroy_obj(o);
        } else if (op == ZXDG_OUTPUT_MANAGER_V1_REQ_GET_XDG_OUTPUT) {
            struct object *x = new_obj(c, a[0].u, IF_ZXDG_OUTPUT_V1, o->version, NULL);
            if (!x) return;
            if (c->nxdg_outputs < 8) c->xdg_outputs[c->nxdg_outputs++] = x;
            send_xdg_output(x);
            struct object *out = get_obj(c, a[1].u);
            if (x->version >= 3 && out && out->iface == IF_WL_OUTPUT && out->version >= 2) ev(out, WL_OUTPUT_EVT_DONE, "");
        }
        break;
    case IF_ZXDG_OUTPUT_V1:
        if (op == ZXDG_OUTPUT_V1_REQ_DESTROY) destroy_obj(o);
        break;
    default:
        break;
    }
}

// What an object owns goes when it does.
static void destroy_data(struct object *o) {
    struct client *c = o->c;
    switch (o->iface) {
    case IF_WL_SURFACE: {
        struct surface *s = o->data;
        surface_forget(s);
        if (s->xdg) {
            s->xdg->s = NULL;
            if (s->xdg->mapped) xdg_unmap(s->xdg);
        }
        if (s->sub) {
            struct subsurface *k = s->sub;
            if (k->parent) {
                for (struct subsurface **p = &k->parent->kids; *p; p = &(*p)->next) {
                    if (*p == k) {
                        *p = k->next;
                        break;
                    }
                }
            }
            k->s = NULL;
            k->parent = NULL;
        }
        for (struct subsurface *k = s->kids; k; k = k->next) k->parent = NULL;
        if (s->vp) s->vp->s = NULL;
        if (s->pend_fence >= 0) close(s->pend_fence);
        if (s->fence >= 0) close(s->fence);
        if (overlay_s == s) {
            overlay_s = NULL;
            hw_dirty = true;
        }
        if (lock_s == s) lock_s = NULL, locked_now = 0;
        region_free(s->pend_input);
        region_free(s->input);
        buffer_drop(s->pend_buf);
        buffer_drop(s->buf);
        for (struct cb *f = s->pend_frames; f;) {
            struct cb *n = f->next;
            free(f);
            f = n;
        }
        for (struct cb *f = s->frames; f;) {
            struct cb *n = f->next;
            free(f);
            f = n;
        }
        free(s);
        dirty = true;
        break;
    }
    case IF_WL_BUFFER: {
        struct buffer *b = o->data;
        b->obj = NULL;
        if (b->holders == 0) buffer_free(b);
        break;
    }
    case IF_WL_SHM_POOL:
        pool_unref(o->data);
        break;
    case IF_XDG_SURFACE: {
        struct xdg *x = o->data;
        if (x->mapped) xdg_unmap(x);
        if (x->s) {
            x->s->xdg = NULL;
            x->s->role = ROLE_NONE;
        }
        if (x->role) x->role->data = NULL;
        for (struct xdg *p = popups; p; p = p->next) {
            if (p->parent == x) p->parent = NULL;
        }
        free(x);
        break;
    }
    case IF_XDG_TOPLEVEL:
    case IF_XDG_POPUP: {
        struct xdg *x = o->data;
        if (x) {
            if (x->mapped) xdg_unmap(x);
            x->role = NULL;
            x->initial_sent = x->acked = false;
            x->kind = XDG_NONE;
        }
        break;
    }
    case IF_XDG_POSITIONER:
        free(o->data);
        break;
    case IF_WL_SUBSURFACE: {
        struct subsurface *k = o->data;
        if (k->parent) {
            for (struct subsurface **p = &k->parent->kids; *p; p = &(*p)->next) {
                if (*p == k) {
                    *p = k->next;
                    break;
                }
            }
        }
        if (k->s) {
            k->s->sub = NULL;
            k->s->role = ROLE_NONE;
        }
        free(k);
        dirty = true;
        break;
    }
    case IF_WP_VIEWPORT: {
        struct viewport *v = o->data;
        if (v->s) {
            v->s->vp = NULL;
            v->s->vsw = v->s->vsh = -1;
            v->s->vdw = v->s->vdh = -1;
        }
        free(v);
        break;
    }
    case IF_WL_REGION:
        region_free(o->data);
        break;
    case IF_WL_POINTER:
        remove_from(c->pointers, &c->npointers, o);
        break;
    case IF_ZWP_RELATIVE_POINTER_V1:
        remove_from(c->relptrs, &c->nrelptrs, o);
        break;
    case IF_ZWP_POINTER_GESTURE_PINCH_V1:
        remove_from(c->pinches, &c->npinches, o);
        break;
    case IF_ZWP_LOCKED_POINTER_V1:
        if (lock_o == o) lock_o = NULL, lock_s = NULL, locked_now = 0;
        break;
    case IF_WL_KEYBOARD:
        remove_from(c->keyboards, &c->nkeyboards, o);
        break;
    case IF_WL_OUTPUT:
        remove_from(c->outputs, &c->noutputs, o);
        break;
    case IF_ZXDG_OUTPUT_V1:
        remove_from(c->xdg_outputs, &c->nxdg_outputs, o);
        break;
    default:
        break;
    }
}

static void dispatch(struct client *c, struct object *o, int op, union arg *a) {
    switch (o->iface) {
    case IF_WL_DISPLAY: req_display(c, o, op, a); break;
    case IF_WL_SURFACE: req_surface(c, o, op, a); break;
    case IF_WL_SHM: case IF_WL_SHM_POOL: req_shm(c, o, op, a); break;
    case IF_WL_SEAT: case IF_WL_POINTER: case IF_WL_KEYBOARD: case IF_WL_TOUCH: req_seat(c, o, op, a); break;
    case IF_XDG_WM_BASE: case IF_XDG_POSITIONER: case IF_XDG_SURFACE: case IF_XDG_TOPLEVEL: case IF_XDG_POPUP:
        req_xdg(c, o, op, a);
        break;
    default: req_other(c, o, op, a); break;
    }
}

// ------------------------------------------------------------------ reading

// Decodes the complete messages in the client's buffer and dispatches them.
static void process(struct client *c) {
    size_t at = 0;
    while (!c->dead && c->in_len - at >= 8) {
        uint32_t id, h2;
        memcpy(&id, c->in + at, 4);
        memcpy(&h2, c->in + at + 4, 4);
        uint32_t size = h2 >> 16, op = h2 & 0xffff;
        if (size < 8 || (size & 3)) {
            post_error(c, 1, WL_DISPLAY_ERROR_INVALID_METHOD, "bad message size");
            break;
        }
        if (c->in_len - at < size) break;
        struct object *o = get_obj(c, id);
        if (!o) {
            // A request to an object already destroyed here (a race the protocol allows):
            // skipped. Its fds cannot be told apart, so the client is told it erred.
            post_error(c, 1, WL_DISPLAY_ERROR_INVALID_OBJECT, "no such object");
            break;
        }
        const struct iface_info *info = &IFACES[o->iface];
        if ((int)op >= info->nrequests) {
            post_error(c, id, WL_DISPLAY_ERROR_INVALID_METHOD, "no such request");
            break;
        }
        union arg args[20];
        int nargs = 0, fds_used = 0;
        const uint8_t *p = c->in + at + 8, *end = c->in + at + size;
        bool ok = true, nullable = false;
        for (const char *s = info->requests[op]; *s && ok; s++) {
            if (*s == '?') {
                nullable = true;
                continue;
            }
            bool may_be_null = nullable;
            nullable = false;
            if (nargs >= 20) {
                ok = false;
                break;
            }
            union arg *v = &args[nargs++];
            switch (*s) {
            case 'i': case 'u': case 'f': case 'o': case 'n':
                if (end - p < 4) {
                    ok = false;
                    break;
                }
                memcpy(&v->u, p, 4);
                p += 4;
                break;
            case 's': case 'a': {
                uint32_t len;
                if (end - p < 4) {
                    ok = false;
                    break;
                }
                memcpy(&len, p, 4);
                p += 4;
                uint32_t padded = (len + 3) & ~3u;
                if ((uint32_t)(end - p) < padded) {
                    ok = false;
                    break;
                }
                if (*s == 's') {
                    if (len && p[len - 1] != 0) {
                        ok = false;
                        break;
                    }
                    v->s = len ? (const char *)p : NULL;
                    if (!v->s && !may_be_null) v->s = "";
                } else {
                    v->a.len = len;
                    v->a.data = p;
                }
                p += padded;
                break;
            }
            case 'h':
                if (fds_used >= c->nfds_in) {
                    ok = false;
                    break;
                }
                v->h = c->fds_in[fds_used++];
                break;
            }
        }
        if (!ok) {
            post_error(c, id, WL_DISPLAY_ERROR_INVALID_METHOD, "malformed request");
            break;
        }
        // The fds are the handler's now (it closes what it does not keep).
        memmove(c->fds_in, c->fds_in + fds_used, (size_t)(c->nfds_in - fds_used) * sizeof(int));
        c->nfds_in -= fds_used;
        dispatch(c, o, (int)op, args);
        // An fd argument the handler did not take is closed.
        int k = 0;
        for (const char *s = info->requests[op]; *s; s++) {
            if (*s == '?') continue;
            if (*s == 'h' && args[k].h >= 0) close(args[k].h);
            k++;
        }
        at += size;
    }
    memmove(c->in, c->in + at, c->in_len - at);
    c->in_len -= at;
}

static void client_read(struct client *c) {
    for (;;) {
        if (c->in_len == IN_CAP) {
            post_error(c, 1, WL_DISPLAY_ERROR_INVALID_METHOD, "message too large");
            return;
        }
        struct iovec iov = {c->in + c->in_len, IN_CAP - c->in_len};
        char cbuf[CMSG_SPACE(sizeof(int) * MAX_FDS)];
        struct msghdr m = {0};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        m.msg_control = cbuf;
        m.msg_controllen = sizeof cbuf;
        ssize_t n = recvmsg(c->fd, &m, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno != EAGAIN) c->dead = true;
            return;
        }
        if (n == 0) {
            c->dead = true;
            return;
        }
        for (struct cmsghdr *h = CMSG_FIRSTHDR(&m); h; h = CMSG_NXTHDR(&m, h)) {
            if (h->cmsg_level != SOL_SOCKET || h->cmsg_type != SCM_RIGHTS) continue;
            int count = (int)((h->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            int *fds = (int *)CMSG_DATA(h);
            for (int i = 0; i < count; i++) {
                if (c->nfds_in < (int)(sizeof c->fds_in / sizeof c->fds_in[0])) c->fds_in[c->nfds_in++] = fds[i];
                else close(fds[i]);
            }
        }
        c->in_len += (size_t)n;
        process(c);
        if (c->dead) return;
    }
}

static void client_destroy(struct client *c) {
    // Surfaces before what they hold; then everything else.
    for (uint32_t i = 0; i < c->nobjs; i++) {
        struct object *o = c->objs[i];
        if (o && (o->iface == IF_XDG_POPUP || o->iface == IF_XDG_TOPLEVEL)) {
            destroy_data(o);
            free(o);
            c->objs[i] = NULL;
        }
    }
    for (uint32_t i = 0; i < c->nobjs; i++) {
        struct object *o = c->objs[i];
        if (o && o->iface == IF_XDG_SURFACE) {
            destroy_data(o);
            free(o);
            c->objs[i] = NULL;
        }
    }
    for (uint32_t i = 0; i < c->nobjs; i++) {
        struct object *o = c->objs[i];
        if (o && (o->iface == IF_WL_SUBSURFACE || o->iface == IF_WP_VIEWPORT)) {
            destroy_data(o);
            free(o);
            c->objs[i] = NULL;
        }
    }
    for (uint32_t i = 0; i < c->nobjs; i++) {
        struct object *o = c->objs[i];
        if (o && o->iface == IF_WL_SURFACE) {
            destroy_data(o);
            free(o);
            c->objs[i] = NULL;
        }
    }
    for (uint32_t i = 0; i < c->nobjs; i++) {
        struct object *o = c->objs[i];
        if (o) {
            destroy_data(o);
            free(o);
        }
    }
    free(c->objs);
    for (int i = 0; i < c->nfds_in; i++) close(c->fds_in[i]);
    for (int i = 0; i < c->nfds_out; i++) close(c->fds_out[i]);
    epoll_ctl(epfd, EPOLL_CTL_DEL, c->fd, NULL);
    close(c->fd);
    free(c->out);
    for (struct client **p = &clients; *p; p = &(*p)->next) {
        if (*p == c) {
            *p = c->next;
            break;
        }
    }
    free(c);
    dirty = true;
    update_keyboard_focus();
    pointer_refocus();
}

static void client_new(int fd) {
    struct client *c = calloc(1, sizeof *c);
    if (!c) {
        close(fd);
        return;
    }
    c->fd = fd;
    if (!new_obj(c, 1, IF_WL_DISPLAY, 1, NULL)) {
        close(fd);
        free(c);
        return;
    }
    struct epoll_event e = {.events = EPOLLIN, .data.ptr = c};
    if (epoll_ctl(epfd, EPOLL_CTL_ADD, fd, &e) < 0) {
        close(fd);
        free(c->objs[1]);
        free(c->objs);
        free(c);
        return;
    }
    c->next = clients;
    clients = c;
}

// ------------------------------------------------------------------ commands from other threads

enum cmd_kind { CMD_MOTION, CMD_BUTTON, CMD_AXIS, CMD_PAN, CMD_PINCH, CMD_RELATIVE, CMD_KEY, CMD_RESIZE, CMD_CLOSE, CMD_REDRAW, CMD_HW_RELEASED,
                CMD_HW_PRESENTED, CMD_NATIVE, CMD_PAD, CMD_WINDOW, CMD_SHOT, CMD_SYNC };

// ------------------------------------------------------------------ the game controller

// The game controller (ADR-0025): lampara's runtime turns a game's open of
// /dev/input/event200 into a connection to this socket (`gamepad` next to the Wayland
// socket); every connection gets the controller's struct input_event records as they come.
// SDL opens the device once to look at it and again to use it: every connection is kept
// until a write finds it closed.
#define PAD_PEERS 16
static int pad_listen = -1;
static int pad_peers[PAD_PEERS];
static int npad_peers;
static char pad_path[sizeof sock_path];
struct pad_event {   // struct input_event on 64-bit Linux
    int64_t sec, usec;
    uint16_t type, code;
    int32_t value;
};
static struct pad_event pad_buf[64];
static int npad_buf;

static void pad_accept(void) {
    for (;;) {
        int fd = accept4(pad_listen, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (fd < 0) return;
        // Room for it: connections their readers closed go first.
        for (int i = 0; i < npad_peers;) {
            char c;
            if (recv(pad_peers[i], &c, 1, MSG_PEEK | MSG_DONTWAIT) == 0) {
                close(pad_peers[i]);
                pad_peers[i] = pad_peers[--npad_peers];
            } else {
                i++;
            }
        }
        if (npad_peers == PAD_PEERS) {
            close(pad_peers[0]);
            memmove(pad_peers, pad_peers + 1, (PAD_PEERS - 1) * sizeof pad_peers[0]);
            npad_peers--;
        }
        pad_peers[npad_peers++] = fd;
    }
}

// One event; a SYN_REPORT sends what came since the last one, to every reader.
static void pad_event(int type, int code, int value) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    if (npad_buf < 64) pad_buf[npad_buf++] = (struct pad_event){ts.tv_sec, ts.tv_nsec / 1000, (uint16_t)type, (uint16_t)code, value};
    if (type != 0 || npad_buf == 0) return;
    size_t len = (size_t)npad_buf * sizeof pad_buf[0];
    for (int i = 0; i < npad_peers;) {
        ssize_t w = send(pad_peers[i], pad_buf, len, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (w < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {   // its reader is gone
            close(pad_peers[i]);
            pad_peers[i] = pad_peers[--npad_peers];
            continue;
        }
        i++;   // a reader not reading (full): this report is skipped for it
    }
    npad_buf = 0;
}

static void pad_start(const char *wayland_path) {
    const char *slash = strrchr(wayland_path, '/');
    size_t dir = slash ? (size_t)(slash - wayland_path) + 1 : 0;
    if (!slash || dir + sizeof "gamepad" > sizeof pad_path) return;
    memcpy(pad_path, wayland_path, dir);
    memcpy(pad_path + dir, "gamepad", sizeof "gamepad");
    unlink(pad_path);
    pad_listen = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    memcpy(a.sun_path, pad_path, sizeof pad_path);
    if (pad_listen < 0 || bind(pad_listen, (struct sockaddr *)&a, sizeof a) < 0 || listen(pad_listen, 16) < 0) {
        if (pad_listen >= 0) close(pad_listen);
        pad_listen = -1;
        return;
    }
    chmod(pad_path, 0700);
    struct epoll_event e = {.events = EPOLLIN, .data.ptr = &pad_listen};
    epoll_ctl(epfd, EPOLL_CTL_ADD, pad_listen, &e);
}

static void pad_stop(void) {
    for (int i = 0; i < npad_peers; i++) close(pad_peers[i]);
    npad_peers = npad_buf = 0;
    if (pad_listen >= 0) {
        close(pad_listen);
        unlink(pad_path);
    }
    pad_listen = -1;
}

struct cmd {
    enum cmd_kind kind;
    double a, b;
    void *p;
    int fd;
};

// A buffer the display gave back, released to its client when its fence signals.
struct fence_wait {
    struct buffer *b;
    int fd;
    struct fence_wait *next;
};
static struct fence_wait *fence_waits;

static void hw_give_back(struct buffer *b) {
    b->on_display = false;
    // Released when no surface holds it any more (one that still shows it keeps it).
    if (b->obj && b->holders == 1) ev(b->obj, WL_BUFFER_EVT_RELEASE, "");
    buffer_drop(b);
}

static void hw_released(struct buffer *b, int fd) {
    if (fd < 0) {
        hw_give_back(b);
        return;
    }
    struct fence_wait *w = calloc(1, sizeof *w);
    struct epoll_event e = {.events = EPOLLIN, .data.ptr = w};
    if (!w || epoll_ctl(epfd, EPOLL_CTL_ADD, fd, &e) != 0) {
        free(w);
        close(fd);
        hw_give_back(b); // cannot wait: as released (the fence was the display's courtesy)
        return;
    }
    w->b = b;
    w->fd = fd;
    w->next = fence_waits;
    fence_waits = w;
}

static bool fence_signalled(void *p) {
    for (struct fence_wait **pw = &fence_waits; *pw; pw = &(*pw)->next) {
        struct fence_wait *w = *pw;
        if (w != p) continue;
        *pw = w->next;
        epoll_ctl(epfd, EPOLL_CTL_DEL, w->fd, NULL);
        close(w->fd);
        hw_give_back(w->b);
        free(w);
        return true;
    }
    return false;
}

static pthread_mutex_t cmd_lock = PTHREAD_MUTEX_INITIALIZER;
static struct cmd cmds[1024];
static int ncmds;

static void cmd_push(enum cmd_kind k, double a, double b) {
    pthread_mutex_lock(&cmd_lock);
    if (ncmds < 1024) cmds[ncmds++] = (struct cmd){k, a, b, NULL, -1};
    pthread_mutex_unlock(&cmd_lock);
    uint64_t one = 1;
    if (wake_fd >= 0) (void)!write(wake_fd, &one, sizeof one);
}

// ld_capture and ld_sync: the caller waits until the server's thread has come to its command.
static pthread_mutex_t done_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t done_cond = PTHREAD_COND_INITIALIZER;
static unsigned asked, done;      // commands waited for: sent, and answered
static uint32_t *shot_pixels;     // the last picture, until its caller takes it
static int shot_w, shot_h, shot_error;

static void take_shot(int id) {
    struct xdg *top = id ? NULL : shown_toplevel();
    for (struct xdg *t = toplevels; id && t; t = t->next) {
        if (t->id == (uint32_t)id && t->mapped) top = t;
    }
    uint32_t *px = NULL;
    int error = 0;
    if (!top) error = -ENOENT;
    else if ((top->s->buf && top->s->buf->hw) || (top == shown_toplevel() && overlay_s && overlay_s->buf)) error = -ENOTSUP;
    else if (!(px = malloc((size_t)W * H * 4))) error = -ENOMEM;
    if (px) {
        layout(top);
        draw_window(top, px, W);
        layout(shown_toplevel()); // where clicks land is the shown window's again
    }
    pthread_mutex_lock(&done_lock);
    free(shot_pixels);
    shot_pixels = px;
    shot_w = W;
    shot_h = H;
    shot_error = error;
    pthread_mutex_unlock(&done_lock);
}

static void run_commands(void) {
    struct cmd local[1024];
    pthread_mutex_lock(&cmd_lock);
    int n = ncmds;
    memcpy(local, cmds, (size_t)n * sizeof local[0]);
    ncmds = 0;
    pthread_mutex_unlock(&cmd_lock);
    for (int i = 0; i < n; i++) {
        struct cmd *m = &local[i];
        switch (m->kind) {
        case CMD_MOTION: pointer_motion(m->a, m->b); break;
        case CMD_BUTTON: pointer_button((int)m->a, (int)m->b); break;
        case CMD_AXIS: pointer_axis(m->a, m->b); break;
        case CMD_PAN: pointer_pan(m->a, m->b); break;
        case CMD_PINCH: pointer_pinch(m->a); break;
        case CMD_RELATIVE: pointer_relative(m->a, m->b); break;
        case CMD_PAD: pad_event((int)m->a >> 16, (int)m->a & 0xffff, (int)m->b); break;
        case CMD_KEY: key_event((int)m->a, (int)m->b); break;
        case CMD_REDRAW: dirty = true; break;
        case CMD_SHOT: take_shot((int)m->b); // fall through
        case CMD_SYNC:
            pthread_mutex_lock(&done_lock);
            done = (unsigned)m->a;
            pthread_cond_broadcast(&done_cond);
            pthread_mutex_unlock(&done_lock);
            break;
        case CMD_HW_RELEASED: hw_released(m->p, m->fd); break;
        case CMD_NATIVE:
            if ((int)m->a == native_w && (int)m->b == native_h) break;
            native_w = (int)m->a;
            native_h = (int)m->b;
            for (struct client *c = clients; c; c = c->next)
                for (int k = 0; k < c->nhwbs; k++)
                    if (c->hwbs[k]->version >= 2 && native_w > 0)
                        ev(c->hwbs[k], LAMPARA_HARDWARE_BUFFER_V1_EVT_NATIVE_SIZE, "ii", native_w, native_h);
            break;
        case CMD_HW_PRESENTED:
            // The frame in flight is latched: the newest one waiting goes now.
            hw_in_flight = false;
            hw_dirty = true;
            if (hw_frames_pending) {
                hw_frames_pending = false;
                send_frame_done(true);
                last_frame_done = now_ms();
            }
            break;
        case CMD_RESIZE:
            if ((int)m->a == W && (int)m->b == H) break;
            W = (int)m->a;
            H = (int)m->b;
            for (struct client *c = clients; c; c = c->next) {
                for (int k = 0; k < c->noutputs; k++) send_output(c->outputs[k]);
                for (int k = 0; k < c->nxdg_outputs; k++) send_xdg_output(c->xdg_outputs[k]);
            }
            for (struct xdg *t = toplevels; t; t = t->next) {
                if (t->role) send_toplevel_configure(t);
            }
            dirty = true;
            break;
        case CMD_CLOSE: {
            struct xdg *top = shown_toplevel();
            if (top && top->role) ev(top->role, XDG_TOPLEVEL_EVT_CLOSE, "");
            break;
        }
        case CMD_WINDOW:
            for (struct xdg *t = toplevels; t; t = t->next) {
                if (t->id == (uint32_t)m->a) {
                    window_set(t, (int)m->b);
                    break;
                }
            }
            break;
        }
    }
}

// ------------------------------------------------------------------ the loop

static void *loop(void *unused) {
    (void)unused;
    struct epoll_event evs[32];
    while (running) {
        // Frame callbacks wait for a screen; without one they are answered ten times a
        // second, so programs neither stall nor spin.
        int timeout = -1;
        if (!have_target && frame_list) {
            int left = 100 - (int)(now_ms() - last_frame_done);
            timeout = left < 0 ? 0 : left;
        }
        int n = epoll_wait(epfd, evs, 32, timeout);
        if (n < 0 && errno != EINTR) break;
        for (int i = 0; i < n; i++) {
            void *p = evs[i].data.ptr;
            if (p == &pad_listen) {
                pad_accept();
            } else if (p == &listen_fd) {
                int fd = accept4(listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (fd >= 0) client_new(fd);
            } else if (p == &wake_fd) {
                uint64_t v;
                (void)!read(wake_fd, &v, sizeof v);
                run_commands();
            } else if (fence_signalled(p)) {
                // a hardware buffer back from the display
            } else {
                struct client *c = p;
                bool hw = c->hw_client;   // counted from its first hardware buffer on
                double t0 = hw ? mono() : 0;
                if (evs[i].events & EPOLLIN) client_read(c);
                if (hw) server_cost_sum += mono() - t0;
                if (evs[i].events & (EPOLLHUP | EPOLLERR)) c->dead = true;
            }
        }
        if (dirty) render();
        else if (hw_dirty) render_overlay();
        if (!have_target && frame_list && now_ms() - last_frame_done >= 100) {
            send_frame_done(true);
            last_frame_done = now_ms();
        }
        for (struct client *c = clients; c;) {
            struct client *next = c->next;
            flush(c);
            if (c->dead) client_destroy(c);
            c = next;
        }
    }
    return NULL;
}

// ------------------------------------------------------------------ the API

int ld_start(const char *path, int width, int height, const char *keymap, size_t keymap_len) {
    if (running) return -EBUSY;
    // A server started again after ld_stop begins with nothing from the last one.
    clients = NULL;
    toplevels = popups = NULL;
    frame_list = NULL;
    ptr_focus = ptr_grab = kb_focus = NULL;
    buttons_down = nkeys_down = 0;
    mods_depressed = mods_locked = 0;
    ncmds = 0;
    dirty = false;
    __atomic_store_n(&window_count, 0, __ATOMIC_RELAXED);
    windows_text[0] = 0;
    if (strlen(path) >= sizeof sock_path) return -ENAMETOOLONG;
    W = width > 0 ? width : 1280;
    H = height > 0 ? height : 720;
    // The keymap, in a file the clients map: next to the socket, unlinked at once.
    char kpath[sizeof sock_path + 16];
    snprintf(kpath, sizeof kpath, "%s.keymap", path);
    unlink(kpath);
    keymap_fd = open(kpath, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (keymap_fd < 0) return -errno;
    unlink(kpath);
    keymap_size = keymap_len + 1;
    if (write(keymap_fd, keymap, keymap_len) != (ssize_t)keymap_len || write(keymap_fd, "", 1) != 1) {
        int e = errno;
        close(keymap_fd);
        return -e;
    }
    listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (listen_fd < 0) return -errno;
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    strcpy(a.sun_path, path);
    strcpy(sock_path, path);
    unlink(path);
    if (bind(listen_fd, (struct sockaddr *)&a, sizeof a) < 0 || listen(listen_fd, 16) < 0) {
        int e = errno;
        close(listen_fd);
        close(keymap_fd);
        return -e;
    }
    chmod(path, 0700);
    epfd = epoll_create1(EPOLL_CLOEXEC);
    wake_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    struct epoll_event e1 = {.events = EPOLLIN, .data.ptr = &listen_fd};
    struct epoll_event e2 = {.events = EPOLLIN, .data.ptr = &wake_fd};
    epoll_ctl(epfd, EPOLL_CTL_ADD, listen_fd, &e1);
    epoll_ctl(epfd, EPOLL_CTL_ADD, wake_fd, &e2);
    pad_start(path);
    running = true;
    if (pthread_create(&thread, NULL, loop, NULL) != 0) {
        running = false;
        return -EAGAIN;
    }
    return 0;
}

void ld_stop(void) {
    if (!running) return;
    running = false;
    cmd_push(CMD_REDRAW, 0, 0);
    pthread_join(thread, NULL);
    while (clients) client_destroy(clients);
    pad_stop();
    close(listen_fd);
    close(wake_fd);
    close(epfd);
    close(keymap_fd);
    unlink(sock_path);
    listen_fd = wake_fd = epfd = keymap_fd = -1;
    __atomic_store_n(&window_count, 0, __ATOMIC_RELAXED);
}

void ld_set_target(const struct ld_target *t) {
    pthread_mutex_lock(&target_lock);
    if (t) target = *t;
    have_target = t != NULL;
    pthread_mutex_unlock(&target_lock);
    cmd_push(CMD_REDRAW, 0, 0);
    // A frame in flight to the old screen is never latched there: none is in flight now.
    cmd_push(CMD_HW_PRESENTED, 0, 0);
}

void ld_resize(int width, int height) { cmd_push(CMD_RESIZE, width, height); }
void ld_pointer_motion(double x, double y) { cmd_push(CMD_MOTION, x, y); }
void ld_pointer_button(int button, int pressed) { cmd_push(CMD_BUTTON, button, pressed); }
void ld_pointer_axis(double dx, double dy) { cmd_push(CMD_AXIS, dx, dy); }
void ld_pointer_pan(double dx, double dy) { cmd_push(CMD_PAN, dx, dy); }
void ld_pointer_pinch(double scale) { cmd_push(CMD_PINCH, scale, 0); }
void ld_pointer_relative(double dx, double dy) { cmd_push(CMD_RELATIVE, dx, dy); }
void ld_pad(int type, int code, int value) { cmd_push(CMD_PAD, (double)((type << 16) | code), value); }
int ld_pointer_locked(void) { return __atomic_load_n(&locked_now, __ATOMIC_RELAXED); }
void ld_key(int key, int pressed) { cmd_push(CMD_KEY, key, pressed); }
void ld_close_focused(void) { cmd_push(CMD_CLOSE, 0, 0); }
void ld_window(int id, int action) { cmd_push(CMD_WINDOW, id, action); }

// Sends `k` and waits for the server's thread to run it, 5 s at most. Called and returns with
// done_lock held.
static bool cmd_wait(enum cmd_kind k, int arg) {
    unsigned mine = ++asked;
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 5;
    if (!running) return false;
    cmd_push(k, mine, arg);
    while ((int)(done - mine) < 0) {
        if (pthread_cond_timedwait(&done_cond, &done_lock, &until) == ETIMEDOUT) return false;
    }
    return true;
}

int ld_sync(void) {
    pthread_mutex_lock(&done_lock);
    bool ok = cmd_wait(CMD_SYNC, 0);
    pthread_mutex_unlock(&done_lock);
    return ok ? 0 : -ETIMEDOUT;
}

void ld_pointer(double *x, double *y) {
    ld_sync();
    *x = ptr_x;
    *y = ptr_y;
}

int ld_capture(int id, uint32_t **pixels, int *width, int *height) {
    pthread_mutex_lock(&done_lock);
    int r = cmd_wait(CMD_SHOT, id) ? shot_error : -ETIMEDOUT;
    if (r == 0 && !shot_pixels) r = -EAGAIN; // another caller's picture came and went meanwhile
    if (r == 0) {
        *pixels = shot_pixels;
        *width = shot_w;
        *height = shot_h;
        shot_pixels = NULL;
    }
    pthread_mutex_unlock(&done_lock);
    return r;
}

int ld_windows(char *buf, size_t size) {
    pthread_mutex_lock(&windows_lock);
    int n = snprintf(buf, size, "%s", windows_text);
    pthread_mutex_unlock(&windows_lock);
    return n;
}

void ld_set_platform(const struct ld_platform *p) { platform = *p; }

void ld_hw_released(void *cookie, int fence) {
    pthread_mutex_lock(&cmd_lock);
    if (ncmds < 1024) cmds[ncmds++] = (struct cmd){CMD_HW_RELEASED, 0, 0, cookie, fence};
    else if (fence >= 0) close(fence);
    pthread_mutex_unlock(&cmd_lock);
    uint64_t one = 1;
    if (wake_fd >= 0) (void)!write(wake_fd, &one, sizeof one);
}

void ld_hw_presented(void) { cmd_push(CMD_HW_PRESENTED, 0, 0); }

void ld_set_native(int width, int height) { cmd_push(CMD_NATIVE, width, height); }

void ld_set_log(const char *path) { snprintf(log_path, sizeof log_path, "%s", path ? path : ""); }

// The server's own time per hardware frame since the last call (the platform's present_hw
// left out), and the frames. Called on the server's thread (from present_hw).
double ld_take_server_cost(long *frames) {
    double own = server_cost_sum - present_hw_time;
    *frames = server_cost_frames;
    server_cost_sum = present_hw_time = 0;
    server_cost_frames = 0;
    return *frames ? own / *frames : 0;
}
int ld_window_count(void) { return __atomic_load_n(&window_count, __ATOMIC_RELAXED); }
long ld_frame_count(void) { return __atomic_load_n(&frame_count, __ATOMIC_RELAXED); }
