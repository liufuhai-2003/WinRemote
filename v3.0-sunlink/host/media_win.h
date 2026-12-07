#ifndef SUNLINK_MEDIA_WIN_H
#define SUNLINK_MEDIA_WIN_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

int sl_encode_h264_frame(
    const uint8_t* bgra,
    int pitch,
    int sw,
    int sh,
    int dw,
    int dh,
    int fps,
    int kbps,
    int force_key,
    uint8_t** out_ptr,
    int* out_is_key
);

int sl_encode_tiles_frame(
    const uint8_t* bgra,
    int pitch,
    int sw,
    int sh,
    int dw,
    int dh,
    int quality,
    int force_full,
    uint8_t** out_ptr
);

uint32_t sl_fast_frame_hash(const uint8_t* bgra, int sw, int sh, int pitch);

void sl_release_video_codecs(void);

// WASAPI system audio loopback capture (24kHz mono 16-bit PCM)
typedef struct AudioCaptureCtx AudioCaptureCtx;
AudioCaptureCtx* audio_create(void);
void audio_destroy(AudioCaptureCtx* ctx);
int audio_read_pcm(AudioCaptureCtx* ctx, uint8_t* dst_pcm, int max_bytes);

#ifdef __cplusplus
}
#endif

#endif
