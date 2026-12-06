// The desktop's sound through AAudio (audio.h). A watcher wakes ten times a second: when the
// writer has added frames, the output stream starts (low latency); after two seconds of
// nothing new, it stops. The stream's callback copies from the ring, silence where the writer
// is behind.
#define _GNU_SOURCE
#include "audio.h"

#include <aaudio/AAudio.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static struct lampara_audio *ring;
static size_t ring_size;
static AAudioStream *stream;
static pthread_t watcher;
static volatile int running;

static aaudio_data_callback_result_t play(AAudioStream *s, void *ctx, void *out, int32_t frames) {
    (void)s; (void)ctx;
    int16_t *o = out;
    uint64_t r = atomic_load_explicit((_Atomic uint64_t *)&ring->read, memory_order_relaxed);
    uint64_t w = atomic_load_explicit((_Atomic uint64_t *)&ring->written, memory_order_acquire);
    uint64_t have = w - r;
    uint32_t n = have < (uint64_t)frames ? (uint32_t)have : (uint32_t)frames;
    for (uint32_t i = 0; i < n; i++) {
        uint32_t at = (uint32_t)((r + i) & (LAMPARA_AUDIO_FRAMES - 1));
        o[2 * i] = ring->data[2 * at];
        o[2 * i + 1] = ring->data[2 * at + 1];
    }
    if (n < (uint32_t)frames) {
        memset(o + 2 * n, 0, (size_t)(frames - n) * 4);
        if (n) ring->underruns++;
    }
    atomic_store_explicit((_Atomic uint64_t *)&ring->read, r + n, memory_order_release);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static int open_stream(void) {
    AAudioStreamBuilder *b;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return -1;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, 48000);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
    AAudioStreamBuilder_setDataCallback(b, play, NULL);
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &stream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) {
        stream = NULL;
        return -1;
    }
    // Android may resample to its own rate; the ring stays 48000 Hz.
    if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
        AAudioStream_close(stream);
        stream = NULL;
        return -1;
    }
    return 0;
}

static void close_stream(void) {
    if (!stream) return;
    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    stream = NULL;
}

static void *watch(void *unused) {
    (void)unused;
    uint64_t last = 0;
    int quiet = 0;
    while (running) {
        struct timespec ts = {0, 100 * 1000 * 1000};
        nanosleep(&ts, NULL);
        uint64_t w = atomic_load((_Atomic uint64_t *)&ring->written);
        if (w != last) {
            last = w;
            quiet = 0;
            if (!stream) open_stream();
        } else if (stream && ++quiet >= 20) {
            close_stream();   // two seconds of nothing
            // What was not played is dropped: the next sound starts now, not behind.
            atomic_store((_Atomic uint64_t *)&ring->read, atomic_load((_Atomic uint64_t *)&ring->written));
        }
    }
    close_stream();
    return NULL;
}

int lampara_audio_start(const char *path) {
    if (ring) return 0;
    ring_size = sizeof *ring + (size_t)LAMPARA_AUDIO_FRAMES * 4;
    unlink(path);
    int fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0666);   // the distribution's user writes it
    if (fd >= 0) fchmod(fd, 0666);
    if (fd < 0) return -errno;
    if (ftruncate(fd, (off_t)ring_size) != 0) {
        int e = errno;
        close(fd);
        return -e;
    }
    void *m = mmap(NULL, ring_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return -errno;
    ring = m;
    memset(ring, 0, sizeof *ring);
    ring->rate = 48000;
    ring->channels = 2;
    ring->frames = LAMPARA_AUDIO_FRAMES;
    ring->latency = 1024;   // about 21 ms queued at most
    ring->version = 1;
    atomic_thread_fence(memory_order_release);
    ring->magic = LAMPARA_AUDIO_MAGIC;
    running = 1;
    if (pthread_create(&watcher, NULL, watch, NULL) != 0) {
        running = 0;
        return -EAGAIN;
    }
    return 0;
}

void lampara_audio_stop(void) {
    if (!ring) return;
    running = 0;
    pthread_join(watcher, NULL);
    munmap(ring, ring_size);
    ring = NULL;
}
