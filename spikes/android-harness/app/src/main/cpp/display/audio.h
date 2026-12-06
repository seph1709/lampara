// The desktop's sound: Linux programs write into a ring of samples shared with the app (sulo's
// ALSA plugin, pcm_lampara); the app plays it through AAudio, Android's low-latency output.
//
// The ring is a file beside the display's socket (RUN_DIR/audio), mapped by both sides:
//   struct lampara_audio header, then frames * 4 bytes: 16-bit stereo at 48000 Hz.
// The writer owns `written`, the reader `read`; both count frames from the start and only
// grow. The writer keeps no more than `latency` frames ahead of the reader.
#pragma once
#include <stdint.h>

#define LAMPARA_AUDIO_MAGIC 0x4455414c   // "LAUD"
#define LAMPARA_AUDIO_FRAMES 8192         // the ring's capacity (a power of two)

struct lampara_audio {
    uint32_t magic, version;
    uint32_t rate, channels;              // 48000, 2 (16-bit samples)
    uint32_t frames;                      // LAMPARA_AUDIO_FRAMES
    uint32_t latency;                     // the most frames the writer keeps queued
    uint64_t written;                     // the writer's, atomically
    uint64_t read;                        // the reader's, atomically
    uint32_t underruns;                   // reads that found too little (counted)
    uint32_t pad[5];
    int16_t data[];                       // frames * 2 samples
};

// Creates the ring at `path` and plays it while sound arrives. Returns 0 or -errno.
int lampara_audio_start(const char *path);
void lampara_audio_stop(void);
