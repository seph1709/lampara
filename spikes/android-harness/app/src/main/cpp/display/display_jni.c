// The display server's Android side: frames go to the desktop screen's Surface through
// ANativeWindow (RGBA_8888, sized to the output's logical pixels; the system scales the buffer
// to the view, in hardware), and input comes from Java.
//
// JNI surface (dev.lampara.spike.Display, all static):
//   int  start(String socketPath, int width, int height, byte[] keymap)  -> 0 or -errno
//   void setSurface(Surface surface, int width, int height)
//                                       (null: no screen, as in the background; the size is
//                                       the view's, in its own pixels)
//   void resize(int width, int height)
//   void motion(float x, float y); void button(int code, boolean down)
//   void axis(float dx, float dy); void key(int code, boolean down)
//   void closeFocused(); int windowCount(); long frameCount()
//   byte[] windowList()                 (ld_windows' text, UTF-8: titles are the programs')
//   void window(int id, int action)     (ld_window)
//   void stop()                         (ends the server; every client is disconnected)
#include "display.h"
#include "audio.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <time.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

// Android's SurfaceControl (API 29, libandroid). Its NDK header is C++ (references), so the
// few functions used here are declared for C: a reference is passed as a pointer.
typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;
ASurfaceControl *ASurfaceControl_createFromWindow(ANativeWindow *parent, const char *name);
void ASurfaceControl_release(ASurfaceControl *sc);
ASurfaceTransaction *ASurfaceTransaction_create(void);
void ASurfaceTransaction_delete(ASurfaceTransaction *t);
void ASurfaceTransaction_apply(ASurfaceTransaction *t);
void ASurfaceTransaction_setOnComplete(ASurfaceTransaction *t, void *ctx, void (*fn)(void *, ASurfaceTransactionStats *));
int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats *st, ASurfaceControl *sc);
void ASurfaceTransaction_reparent(ASurfaceTransaction *t, ASurfaceControl *sc, ASurfaceControl *parent);
void ASurfaceTransaction_setVisibility(ASurfaceTransaction *t, ASurfaceControl *sc, int8_t visibility);
void ASurfaceTransaction_setZOrder(ASurfaceTransaction *t, ASurfaceControl *sc, int32_t z);
void ASurfaceTransaction_setBuffer(ASurfaceTransaction *t, ASurfaceControl *sc, AHardwareBuffer *b, int fence);
void ASurfaceTransaction_setGeometry(ASurfaceTransaction *t, ASurfaceControl *sc, const ARect *src, const ARect *dst, int32_t transform);
void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction *t, ASurfaceControl *sc, int8_t transparency);
#define VISIBILITY_HIDE 0
#define VISIBILITY_SHOW 1
#define TRANSPARENCY_OPAQUE 2

// What a frame costs the server here (the transaction, built and applied), logged every 600
// frames (logcat, tag lampara-display).
static double cost_sum, cost_max, apply_sum;
static char stats_path[512];   // <socket's directory>/hardware-frames.log: readable from Linux too
static int cost_n;
static double mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}

static ANativeWindow *window;
static int geom_w, geom_h;
static int view_w, view_h;     // the window's own size, before the frames' geometry is set

// Hardware buffers (lampara_hardware_buffer_v1): a layer over the window that the display
// hardware composes. Each frame is one transaction; when it completes, the buffer it replaced
// goes back to the server with its release fence, and frame callbacks follow.
static ASurfaceControl *layer;
static ANativeWindow *hw_window;   // the empty surface over the desktop's that the layer is made on
static pthread_mutex_t layer_lock = PTHREAD_MUTEX_INITIALIZER;   // completions run on binder threads
static void *layer_cookie;     // the server's cookie for the buffer the layer holds
static int layer_w, layer_h;   // the frame size the layer's geometry was set for (0: not yet)
static ARect layer_dst;        // and where

static void *hw_import(int sock, int width, int height) {
    AHardwareBuffer *b = NULL;
    int r = AHardwareBuffer_recvHandleFromUnixSocket(sock, &b);
    close(sock);
    if (r != 0 || !b) return NULL;
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(b, &d);
    if ((int)d.width != width || (int)d.height != height) {
        AHardwareBuffer_release(b);
        return NULL;
    }
    return b;
}

static void hw_free(void *hw) { AHardwareBuffer_release(hw); }

static const struct ld_platform PLATFORM = {hw_import, hw_free};

// Android 12 and later say when a transaction is latched (taken for the next refresh): the
// moment for the client's next frame, Wayland's frame callback. Before, when it is complete.
static void (*set_on_commit)(ASurfaceTransaction *, void *, void (*)(void *, ASurfaceTransactionStats *));
static pthread_once_t on_commit_once = PTHREAD_ONCE_INIT;
static void find_on_commit(void) {
    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_NOLOAD);
    if (lib) set_on_commit = (__typeof__(set_on_commit))dlsym(lib, "ASurfaceTransaction_setOnCommit");
}

static void on_commit(void *ctx, ASurfaceTransactionStats *st) {
    (void)ctx; (void)st;
    ld_hw_presented();
}

static void on_complete(void *ctx, ASurfaceTransactionStats *st) {
    // ctx: the cookie of the buffer this transaction replaced (or NULL).
    pthread_mutex_lock(&layer_lock);
    if (ctx) ld_hw_released(ctx, layer ? ASurfaceTransactionStats_getPreviousReleaseFenceFd(st, layer) : -1);
    pthread_mutex_unlock(&layer_lock);
    if (!set_on_commit) ld_hw_presented();
}


static void present_hw(void *ctx, void *hw, int fence, int width, int height, const float *rect, void *cookie) {
    (void)ctx;
    if (!layer) {
        if (fence >= 0) close(fence);
        ld_hw_released(cookie, -1);
        ld_hw_presented();   // nothing in flight: the server's mailbox goes on
        return;
    }
    pthread_once(&on_commit_once, find_on_commit);
    double t0 = mono_ms();
    ASurfaceTransaction *t = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(t, layer, hw, fence);
    // Where: the rectangle asked for (an overlay over an X11 window), or the whole screen with
    // the frame fitted, centred, its aspect kept.
    ARect dst;
    if (rect) {
        dst.left = (int)(rect[0] * view_w + 0.5f);
        dst.top = (int)(rect[1] * view_h + 0.5f);
        dst.right = (int)((rect[0] + rect[2]) * view_w + 0.5f);
        dst.bottom = (int)((rect[1] + rect[3]) * view_h + 0.5f);
    } else {
        int dw = view_w, dh = view_h;
        if ((long)width * view_h > (long)height * view_w) dh = (int)((long)view_w * height / width);
        else dw = (int)((long)view_h * width / height);
        dst = (ARect){(view_w - dw) / 2, (view_h - dh) / 2, (view_w - dw) / 2 + dw, (view_h - dh) / 2 + dh};
    }
    // The layer is the empty overlay surface's child: placed in the view's own pixels.
    static ARect noted;
    if (memcmp(&noted, &dst, sizeof dst) && stats_path[0]) {
        noted = dst;
        char lp[512];
        snprintf(lp, sizeof lp, "%s", stats_path);
        char *slash = strrchr(lp, '/');
        if (slash) {
            snprintf(slash, sizeof lp - (size_t)(slash - lp), "/display.log");
            FILE *f = fopen(lp, "a");
            if (f) {
                fprintf(f, "present: view %dx%d, frame %dx%d, in the view %d,%d-%d,%d\n", view_w, view_h, width, height,
                        dst.left, dst.top, dst.right, dst.bottom);
                fclose(f);
            }
        }
    }
    // The layer's own state goes with the first frame and when size or place change: a frame
    // is then the buffer alone.
    if (width != layer_w || height != layer_h || memcmp(&dst, &layer_dst, sizeof dst)) {
        ARect src = {0, 0, width, height};
        layer_dst = dst;
        ASurfaceTransaction_setGeometry(t, layer, &src, &dst, 0);
        ASurfaceTransaction_setBufferTransparency(t, layer, TRANSPARENCY_OPAQUE);
        ASurfaceTransaction_setZOrder(t, layer, 1);
        ASurfaceTransaction_setVisibility(t, layer, VISIBILITY_SHOW);
        layer_w = width;
        layer_h = height;
    }
    ASurfaceTransaction_setOnComplete(t, layer_cookie, on_complete);
    if (set_on_commit) set_on_commit(t, NULL, on_commit);
    layer_cookie = cookie;
    double t1 = mono_ms();
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
    double c = mono_ms() - t0;
    apply_sum += mono_ms() - t1;
    cost_sum += c;
    if (c > cost_max) cost_max = c;
    if (++cost_n == 600) {
        __android_log_print(ANDROID_LOG_INFO, "lampara-display", "hardware frames: %.3f ms each on average, %.3f ms at most (%d frames)",
                            cost_sum / cost_n, cost_max, cost_n);
        if (stats_path[0]) {
            FILE *f = fopen(stats_path, "a");
            if (f) {
                long frames;
                double own = ld_take_server_cost(&frames);
                fprintf(f, "hardware frames: present %.3f ms each on average (%.3f ms of it applying), %.3f ms at most; "
                           "the server's own work %.3f ms (%d frames)\n",
                        cost_sum / cost_n, apply_sum / cost_n, cost_max, own, cost_n);
                fclose(f);
            }
        }
        cost_sum = cost_max = apply_sum = 0;
        cost_n = 0;
    }
}

// The layer is hidden; the buffer it holds goes back when the next one replaces it, or when
// the layer goes with its window.
static void hide_hw(void *ctx) {
    (void)ctx;
    if (!layer) return;
    ASurfaceTransaction *t = ASurfaceTransaction_create();
    ASurfaceTransaction_setVisibility(t, layer, VISIBILITY_HIDE);
    ASurfaceTransaction_apply(t);
    layer_w = layer_h = 0;   // shown again with the next frame
    ASurfaceTransaction_delete(t);
}

static void layer_drop(void) {
    if (!layer) return;
    ASurfaceTransaction *t = ASurfaceTransaction_create();
    ASurfaceTransaction_reparent(t, layer, NULL);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
    pthread_mutex_lock(&layer_lock);
    ASurfaceControl_release(layer);
    layer = NULL;
    pthread_mutex_unlock(&layer_lock);
    layer_w = layer_h = 0;
    if (layer_cookie) ld_hw_released(layer_cookie, -1);
    layer_cookie = NULL;
}


static uint32_t *lock_window(void *ctx, int w, int h, int *stride) {
    (void)ctx;
    if (!window) return NULL;
    if (w != geom_w || h != geom_h) {
        if (ANativeWindow_setBuffersGeometry(window, w, h, WINDOW_FORMAT_RGBA_8888) != 0) return NULL;
        geom_w = w;
        geom_h = h;
    }
    ANativeWindow_Buffer b;
    if (ANativeWindow_lock(window, &b, NULL) != 0) return NULL;
    if (b.width < w || b.height < h) {
        ANativeWindow_unlockAndPost(window);
        return NULL;
    }
    *stride = b.stride;
    return b.bits;
}

// Android's own way an app shows a frame (queueBuffer, then its transaction), timed for
// comparison with the hardware frames' present (hardware-frames.log).
static double post_sum, post_max;
static int post_n;

static void post_window(void *ctx) {
    (void)ctx;
    double t0 = mono_ms();
    ANativeWindow_unlockAndPost(window);
    double c = mono_ms() - t0;
    post_sum += c;
    if (c > post_max) post_max = c;
    if (++post_n == 600) {
        if (stats_path[0]) {
            FILE *f = fopen(stats_path, "a");
            if (f) {
                fprintf(f, "CPU frames, Android's own present (ANativeWindow_unlockAndPost): %.3f ms each on average, %.3f ms at most (%d frames)\n",
                        post_sum / post_n, post_max, post_n);
                fclose(f);
            }
        }
        post_sum = post_max = 0;
        post_n = 0;
    }
}

static const struct ld_target TARGET = {NULL, lock_window, post_window, present_hw, hide_hw};

JNIEXPORT jint JNICALL Java_dev_lampara_spike_Display_start(JNIEnv *env, jclass cls, jstring path, jint w, jint h, jbyteArray keymap) {
    (void)cls;
    ld_set_platform(&PLATFORM);
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    const char *slash = strrchr(p, '/');
    if (slash && (size_t)(slash - p) < sizeof stats_path - 32)
        snprintf(stats_path, sizeof stats_path, "%.*s/hardware-frames.log", (int)(slash - p), p);
    if (slash) {
        char lp[512];
        snprintf(lp, sizeof lp, "%.*s/display.log", (int)(slash - p), p);
        ld_set_log(lp);
    }
    jsize n = (*env)->GetArrayLength(env, keymap);
    jbyte *k = (*env)->GetByteArrayElements(env, keymap, NULL);
    int r = ld_start(p, w, h, (const char *)k, (size_t)n);
    // The desktop's sound: a ring beside the socket (audio.h), played while sound arrives.
    if (r == 0 && slash) {
        char ap[512];
        snprintf(ap, sizeof ap, "%.*s/audio", (int)(slash - p), p);
        lampara_audio_start(ap);
    }
    (*env)->ReleaseByteArrayElements(env, keymap, k, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return r;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_stop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    ld_set_target(NULL);
    ld_stop(); // the clients are disconnected: Xwayland, and with it the whole desktop, ends
    lampara_audio_stop();
    layer_drop();
    if (window) {
        ANativeWindow_release(window);
        window = NULL;
    }
    geom_w = geom_h = 0;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_setSurface(JNIEnv *env, jclass cls, jobject surface, jint width, jint height) {
    (void)cls;
    ld_set_target(NULL); // waits for a frame in progress: the old window is free after this
    if (window) {
        ANativeWindow_release(window);
        window = NULL;
    }
    geom_w = geom_h = 0;
    (void)width; (void)height;   // the hardware layer's surface has its own size (setHwSurface)
    if (surface) {
        window = ANativeWindow_fromSurface(env, surface);
        if (window) ld_set_target(&TARGET);
    }
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_setHwSurface(JNIEnv *env, jclass cls, jobject surface, jint width, jint height) {
    (void)cls;
    ld_set_target(NULL);   // no frame in progress while the layer changes
    layer_drop();
    if (hw_window) {
        ANativeWindow_release(hw_window);
        hw_window = NULL;
    }
    if (surface) {
        hw_window = ANativeWindow_fromSurface(env, surface);
        if (hw_window) {
            view_w = width;
            view_h = height;
            layer = ASurfaceControl_createFromWindow(hw_window, "lampara-hardware-buffers");
            ld_set_native(view_w, view_h);
        }
    }
    if (window) ld_set_target(&TARGET);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_resize(JNIEnv *env, jclass cls, jint w, jint h) {
    (void)env; (void)cls;
    ld_resize(w, h);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_motion(JNIEnv *env, jclass cls, jfloat x, jfloat y) {
    (void)env; (void)cls;
    ld_pointer_motion(x, y);
}

JNIEXPORT jfloatArray JNICALL Java_dev_lampara_spike_Display_pointer(JNIEnv *env, jclass cls) {
    (void)cls;
    double x, y;
    ld_pointer(&x, &y);
    jfloatArray a = (*env)->NewFloatArray(env, 2);
    if (a) (*env)->SetFloatArrayRegion(env, a, 0, 2, (jfloat[]){(jfloat)x, (jfloat)y});
    return a;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_button(JNIEnv *env, jclass cls, jint code, jboolean down) {
    (void)env; (void)cls;
    ld_pointer_button(code, down);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_axis(JNIEnv *env, jclass cls, jfloat dx, jfloat dy) {
    (void)env; (void)cls;
    ld_pointer_axis(dx, dy);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_pan(JNIEnv *env, jclass cls, jfloat dx, jfloat dy) {
    (void)env; (void)cls;
    ld_pointer_pan(dx, dy);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_pinch(JNIEnv *env, jclass cls, jfloat scale) {
    (void)env; (void)cls;
    ld_pointer_pinch(scale);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_relative(JNIEnv *env, jclass cls, jfloat dx, jfloat dy) {
    (void)env; (void)cls;
    ld_pointer_relative(dx, dy);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_pad(JNIEnv *env, jclass cls, jint type, jint code, jint value) {
    (void)env; (void)cls;
    ld_pad(type, code, value);
}

JNIEXPORT jboolean JNICALL Java_dev_lampara_spike_Display_pointerLocked(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return ld_pointer_locked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_key(JNIEnv *env, jclass cls, jint code, jboolean down) {
    (void)env; (void)cls;
    ld_key(code, down);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_closeFocused(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    ld_close_focused();
}

JNIEXPORT jlong JNICALL Java_dev_lampara_spike_Display_frameCount(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return ld_frame_count();
}

JNIEXPORT jint JNICALL Java_dev_lampara_spike_Display_windowCount(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return ld_window_count();
}

// Bytes, not a jstring: NewStringUTF refuses titles with 4-byte UTF-8 (emoji).
JNIEXPORT jbyteArray JNICALL Java_dev_lampara_spike_Display_windowList(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[8192];
    int n = ld_windows(buf, sizeof buf);
    if (n < 0) n = 0;
    if (n >= (int)sizeof buf) n = sizeof buf - 1;
    jbyteArray out = (*env)->NewByteArray(env, n);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *)buf);
    return out;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_window(JNIEnv *env, jclass cls, jint id, jint action) {
    (void)env; (void)cls;
    ld_window(id, action);
}

// ld_capture: {width, height, pixels (ARGB)...}, or {-errno}.
JNIEXPORT jintArray JNICALL Java_dev_lampara_spike_Display_capture(JNIEnv *env, jclass cls, jint id) {
    (void)cls;
    uint32_t *px = NULL;
    int w = 0, h = 0;
    jint head[2] = {ld_capture(id, &px, &w, &h), 0};
    jintArray out = (*env)->NewIntArray(env, px ? 2 + w * h : 1);
    if (out && px) {
        for (long i = 0; i < (long)w * h; i++) {
            uint32_t p = px[i];
            px[i] = 0xff000000u | (p & 0xff00u) | ((p & 0xffu) << 16) | ((p >> 16) & 0xffu);
        }
        head[0] = w;
        head[1] = h;
        (*env)->SetIntArrayRegion(env, out, 2, w * h, (const jint *)px);
    }
    if (out) (*env)->SetIntArrayRegion(env, out, 0, px ? 2 : 1, head);
    free(px);
    return out;
}

JNIEXPORT jint JNICALL Java_dev_lampara_spike_Display_sync(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return ld_sync();
}
