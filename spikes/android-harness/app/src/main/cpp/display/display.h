// Lampara's display server: a small Wayland compositor that Linux programs inside a
// distribution draw to. The pixels come over shared memory (wl_shm); the server composes the
// focused window, its popups and subsurfaces into one frame, which the platform shows (an
// Android Surface, or a memory buffer in the desktop test harness). X11 programs and whole
// desktops (XFCE) run through rootful Xwayland, which is one window here.
//
// One thread runs the server; the functions below may be called from any thread.
#pragma once
#include <stddef.h>
#include <stdint.h>

// Where frames go. lock() returns a frame to draw into, `*stride` pixels per row, its pixels
// in memory order R, G, B, A (Android's RGBA_8888), or NULL when there is no screen now.
struct ld_target {
    void *ctx;
    uint32_t *(*lock)(void *ctx, int width, int height, int *stride);
    void (*post)(void *ctx);
    // Hardware buffers (lampara_hardware_buffer_v1), where the platform has them: shown by the
    // display hardware as they are, over the frame. present_hw takes the buffer (from
    // ld_platform.hw_import) and an acquire fence (-1: none; the target owns it); when the
    // display is done with the buffer it replaces, the platform calls ld_hw_released with that
    // one's cookie, and ld_hw_presented when this one is on screen. hide_hw takes it away.
    // rect: where on the screen, as fractions of it (x, y, width, height); NULL: the whole
    // screen, the frame fitted and centred.
    void (*present_hw)(void *ctx, void *hw, int fence, int width, int height, const float *rect, void *cookie);
    void (*hide_hw)(void *ctx);
};

// The platform's hardware buffers: hw_import reads one the client sent on `socket` (the
// platform closes it), hw_free lets it go. NULL hw_import: the global is not offered.
struct ld_platform {
    void *(*hw_import)(int socket, int width, int height);
    void (*hw_free)(void *hw);
};
// Before ld_start.
void ld_set_platform(const struct ld_platform *p);

// The screen's own size in pixels (where frames are shown: hardware buffers of this size are
// shown one to one); 0 when unknown. From any thread.
void ld_set_native(int width, int height);
// A file the server notes its decisions about hardware frames in (overlays' places); NULL: none.
void ld_set_log(const char *path);

// The server's own time per hardware frame (ms) since the last call, the platform's
// present_hw left out; *frames: how many. On the server's thread (from present_hw).
double ld_take_server_cost(long *frames);

// From any thread: the display is done with the buffer `cookie` once `fence` signals (-1:
// already; the server owns the fence); the last presented buffer is on screen.
void ld_hw_released(void *cookie, int fence);
void ld_hw_presented(void);

// Starts the server listening on the Unix socket `path` (a host path), for an output of
// width x height logical pixels. `keymap` is an XKB keymap (text) for the keyboard.
// Returns 0, or -errno.
int ld_start(const char *path, int width, int height, const char *keymap, size_t keymap_len);
void ld_stop(void);

// The screen: frames are drawn to `t` from now on (NULL: none, as while in the background).
void ld_set_target(const struct ld_target *t);
void ld_resize(int width, int height);

// Input, in logical pixels. Buttons are Linux input codes (BTN_LEFT 0x110, BTN_RIGHT 0x111,
// BTN_MIDDLE 0x112); keys are Linux input key codes (KEY_A 30, ...).
void ld_pointer_motion(double x, double y);
// Where the pointer is, after the motion sent before.
void ld_pointer(double *x, double *y);
void ld_pointer_button(int button, int pressed);
void ld_pointer_axis(double dx, double dy); // scroll, in pixels: positive is down / right
// Scrolling by fingers, as on a touchpad: the page follows them. 0, 0: the fingers lifted (the
// program may let the page glide on).
void ld_pointer_pan(double dx, double dy);
// Two fingers pinching where the pointer is: their distance over the first one (the first call
// begins the pinch); 0: lifted.
void ld_pointer_pinch(double scale);
// Raw motion in output pixels (a camera drag, the gyroscope): relative-pointer clients get it
// as it is; the pointer moves with it unless a game locked it.
void ld_pointer_relative(double dx, double dy);
// Whether a game holds the pointer locked (its mouse look is on).
int ld_pointer_locked(void);
// The game controller (ADR-0025): one Linux input event (EV_KEY, EV_ABS; EV_SYN 0 sends the
// report to the games reading /dev/input/event200).
void ld_pad(int type, int code, int value);
void ld_key(int key, int pressed);

// Asks the focused window to close (xdg_toplevel.close).
void ld_close_focused(void);

// The windows, bottom to top, one line each: "ID FLAGS TITLE\n". FLAGS are three letters:
// 's' shown (the one on screen) or '-', 'h' hidden (minimized) or '-', 'm' maximized or '-'
// (restored: three quarters of the output, centred). Returns what snprintf would.
int ld_windows(char *buf, size_t size);
// Acts on window ID: shown on top, hidden (it runs on), maximized, restored, or asked to close.
enum { LD_WINDOW_SHOW, LD_WINDOW_MINIMIZE, LD_WINDOW_MAXIMIZE, LD_WINDOW_RESTORE, LD_WINDOW_CLOSE };
void ld_window(int id, int action);

// The output as it looks with window ID on it (0: the one on screen), drawn into memory: it
// needs no screen, and the window may be minimized. *pixels is the caller's to free (R, G, B, A
// in memory). Returns 0, -ENOENT (no such window), -ENOTSUP (it shows hardware buffers, which
// the CPU does not read) or -ETIMEDOUT.
int ld_capture(int id, uint32_t **pixels, int *width, int *height);
// Waits until everything asked before (input, ld_window) has been done. 0, or -ETIMEDOUT.
int ld_sync(void);

// Number of mapped windows, and of frames shown so far, for the platform's status.
int ld_window_count(void);
long ld_frame_count(void);
