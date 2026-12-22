// Desktop test harness for Lampara's display server (display.c): the same compositor, drawing
// into memory instead of an Android Surface, driven by commands on stdin, one per line:
//
//   move X Y | down BTN | up BTN | click X Y | scroll DY | pan DY | pinch SCALE | key CODE | type TEXT
//   wait MS | windows | list | window ID show|minimize|maximize|restore|close
//   shot FILE.ppm | capture ID FILE.ppm | screen on|off | resize W H | restart | quit
//
// Build: cc -O2 -o headless headless.c ../android-harness/app/src/main/cpp/display/display.c
//          -I../android-harness/app/src/main/cpp/display -lpthread -lm
// Run:   headless SOCKET WIDTH HEIGHT KEYMAP.xkb
#define _GNU_SOURCE
#include "display.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static int fw, fh;
static uint32_t *drawing, *shown;
static pthread_mutex_t shown_lock = PTHREAD_MUTEX_INITIALIZER;
static long frames;

static uint32_t *lock_fb(void *ctx, int w, int h, int *stride) {
    (void)ctx;
    if (w != fw || h != fh) {
        pthread_mutex_lock(&shown_lock);
        free(drawing);
        free(shown);
        fw = w;
        fh = h;
        drawing = calloc((size_t)w * h, 4);
        shown = calloc((size_t)w * h, 4);
        pthread_mutex_unlock(&shown_lock);
    }
    *stride = w;
    return drawing;
}

static void post_fb(void *ctx) {
    (void)ctx;
    pthread_mutex_lock(&shown_lock);
    memcpy(shown, drawing, (size_t)fw * fh * 4);
    frames++;
    pthread_mutex_unlock(&shown_lock);
}

static void shot(const char *path) {
    FILE *f = fopen(path, "wb");
    if (!f) {
        perror(path);
        return;
    }
    pthread_mutex_lock(&shown_lock);
    fprintf(f, "P6\n%d %d\n255\n", fw, fh);
    for (long i = 0; i < (long)fw * fh; i++) {
        uint32_t p = shown[i]; // memory R G B A
        unsigned char rgb[3] = {p & 0xff, (p >> 8) & 0xff, (p >> 16) & 0xff};
        fwrite(rgb, 1, 3, f);
    }
    pthread_mutex_unlock(&shown_lock);
    fclose(f);
    printf("shot %s (%ld frames so far)\n", path, frames);
}

static void sleep_ms(int ms) {
    struct timespec t = {ms / 1000, (long)(ms % 1000) * 1000000};
    nanosleep(&t, NULL);
}

// US layout: a character's Linux key code, and whether it needs Shift.
static int keycode_of(char ch, int *shift) {
    static const char *lower = "1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./";
    static const char *upper = "!@#$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>?";
    static const int codes[] = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27,
                                30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53};
    *shift = 0;
    if (ch == ' ') return 57;
    if (ch == '\n') return 28;
    const char *p = strchr(lower, ch);
    if (p) return codes[p - lower];
    p = strchr(upper, ch);
    if (p) {
        *shift = 1;
        return codes[p - upper];
    }
    return -1;
}

int main(int argc, char **argv) {
    if (argc != 5) {
        fprintf(stderr, "usage: %s SOCKET WIDTH HEIGHT KEYMAP\n", argv[0]);
        return 2;
    }
    FILE *k = fopen(argv[4], "rb");
    if (!k) {
        perror(argv[4]);
        return 1;
    }
    static char keymap[1 << 20];
    size_t klen = fread(keymap, 1, sizeof keymap, k);
    fclose(k);
    int r = ld_start(argv[1], atoi(argv[2]), atoi(argv[3]), keymap, klen);
    if (r < 0) {
        fprintf(stderr, "ld_start: %s\n", strerror(-r));
        return 1;
    }
    struct ld_target t = {.lock = lock_fb, .post = post_fb};
    ld_set_target(&t);
    printf("listening on %s\n", argv[1]);
    fflush(stdout);
    char line[4096];
    double px = 0, py = 0;
    while (fgets(line, sizeof line, stdin)) {
        line[strcspn(line, "\n")] = 0;
        char cmd[32] = {0};
        sscanf(line, "%31s", cmd);
        const char *rest = line + strlen(cmd) + (line[strlen(cmd)] ? 1 : 0);
        if (!strcmp(cmd, "move")) {
            sscanf(rest, "%lf %lf", &px, &py);
            ld_pointer_motion(px, py);
        } else if (!strcmp(cmd, "down") || !strcmp(cmd, "up")) {
            int b = 0x110;
            sscanf(rest, "%i", &b);
            ld_pointer_button(b, cmd[0] == 'd');
        } else if (!strcmp(cmd, "click")) {
            sscanf(rest, "%lf %lf", &px, &py);
            ld_pointer_motion(px, py);
            ld_pointer_button(0x110, 1);
            sleep_ms(30);
            ld_pointer_button(0x110, 0);
        } else if (!strcmp(cmd, "screen")) {
            ld_set_target(strcmp(rest, "off") ? &t : NULL);
        } else if (!strcmp(cmd, "capture")) {
            int id = 0, w = 0, h = 0;
            char path[1024] = {0};
            sscanf(rest, "%d %1023s", &id, path);
            uint32_t *px = NULL;
            int e = ld_capture(id, &px, &w, &h);
            FILE *f = e ? NULL : fopen(path, "wb");
            if (f) {
                fprintf(f, "P6\n%d %d\n255\n", w, h);
                for (long i = 0; i < (long)w * h; i++) fwrite(&px[i], 1, 3, f);
                fclose(f);
            }
            free(px);
            printf("capture %d: %s\n", id, e ? strerror(-e) : "ok");
        } else if (!strcmp(cmd, "scroll")) {
            double dy = 0;
            sscanf(rest, "%lf", &dy);
            ld_pointer_axis(0, dy);
        } else if (!strcmp(cmd, "pan")) {
            ld_pointer_pan(0, atof(rest));
        } else if (!strcmp(cmd, "pinch")) {
            ld_pointer_pinch(atof(rest));
        } else if (!strcmp(cmd, "key")) {
            int code = atoi(rest);
            ld_key(code, 1);
            ld_key(code, 0);
        } else if (!strcmp(cmd, "type")) {
            for (const char *c = rest; *c; c++) {
                int shift, code = keycode_of(*c, &shift);
                if (code < 0) continue;
                if (shift) ld_key(42, 1);
                ld_key(code, 1);
                ld_key(code, 0);
                if (shift) ld_key(42, 0);
                sleep_ms(5);
            }
        } else if (!strcmp(cmd, "wait")) {
            sleep_ms(atoi(rest));
        } else if (!strcmp(cmd, "windows")) {
            printf("windows %d\n", ld_window_count());
        } else if (!strcmp(cmd, "list")) {
            char buf[8192];
            ld_windows(buf, sizeof buf);
            printf("%s.\n", buf);
        } else if (!strcmp(cmd, "window")) {
            static const char *actions[] = {"show", "minimize", "maximize", "restore", "close"};
            int id = 0;
            char act[16] = {0};
            sscanf(rest, "%d %15s", &id, act);
            for (int i = 0; i < 5; i++)
                if (!strcmp(act, actions[i])) ld_window(id, i);
        } else if (!strcmp(cmd, "shot")) {
            shot(rest);
        } else if (!strcmp(cmd, "resize")) {
            int w = 0, h = 0;
            sscanf(rest, "%d %d", &w, &h);
            ld_resize(w, h);
        } else if (!strcmp(cmd, "restart")) {
            // As the app's close button, then opening the desktop again.
            ld_set_target(NULL);
            ld_stop();
            r = ld_start(argv[1], atoi(argv[2]), atoi(argv[3]), keymap, klen);
            printf("restarted: %d\n", r);
            ld_set_target(&t);
        } else if (!strcmp(cmd, "quit")) {
            break;
        }
        fflush(stdout);
    }
    ld_stop();
    return 0;
}
