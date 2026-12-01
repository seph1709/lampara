// The display server's Android side: frames go to the desktop screen's Surface through
// ANativeWindow (RGBA_8888, sized to the output's logical pixels; the system scales the buffer
// to the view, in hardware), and input comes from Java.
//
// JNI surface (dev.lampara.spike.Display, all static):
//   int  start(String socketPath, int width, int height, byte[] keymap)  -> 0 or -errno
//   void setSurface(Surface surface)    (null: no screen, as in the background)
//   void resize(int width, int height)
//   void motion(float x, float y); void button(int code, boolean down)
//   void axis(float dx, float dy); void key(int code, boolean down)
//   void closeFocused(); int windowCount(); long frameCount()
//   void stop()                         (ends the server; every client is disconnected)
#include "display.h"

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>

static ANativeWindow *window;
static int geom_w, geom_h;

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

static void post_window(void *ctx) {
    (void)ctx;
    ANativeWindow_unlockAndPost(window);
}

static const struct ld_target TARGET = {NULL, lock_window, post_window};

JNIEXPORT jint JNICALL Java_dev_lampara_spike_Display_start(JNIEnv *env, jclass cls, jstring path, jint w, jint h, jbyteArray keymap) {
    (void)cls;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    jsize n = (*env)->GetArrayLength(env, keymap);
    jbyte *k = (*env)->GetByteArrayElements(env, keymap, NULL);
    int r = ld_start(p, w, h, (const char *)k, (size_t)n);
    (*env)->ReleaseByteArrayElements(env, keymap, k, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return r;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_stop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    ld_set_target(NULL);
    ld_stop(); // the clients are disconnected: Xwayland, and with it the whole desktop, ends
    if (window) {
        ANativeWindow_release(window);
        window = NULL;
    }
    geom_w = geom_h = 0;
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_setSurface(JNIEnv *env, jclass cls, jobject surface) {
    (void)cls;
    ld_set_target(NULL); // waits for a frame in progress: the old window is free after this
    if (window) {
        ANativeWindow_release(window);
        window = NULL;
    }
    geom_w = geom_h = 0;
    if (surface) {
        window = ANativeWindow_fromSurface(env, surface);
        if (window) ld_set_target(&TARGET);
    }
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_resize(JNIEnv *env, jclass cls, jint w, jint h) {
    (void)env; (void)cls;
    ld_resize(w, h);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_motion(JNIEnv *env, jclass cls, jfloat x, jfloat y) {
    (void)env; (void)cls;
    ld_pointer_motion(x, y);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_button(JNIEnv *env, jclass cls, jint code, jboolean down) {
    (void)env; (void)cls;
    ld_pointer_button(code, down);
}

JNIEXPORT void JNICALL Java_dev_lampara_spike_Display_axis(JNIEnv *env, jclass cls, jfloat dx, jfloat dy) {
    (void)env; (void)cls;
    ld_pointer_axis(dx, dy);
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
