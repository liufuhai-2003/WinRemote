#ifndef SUNLINK_MEDIA_WIN_H
#define SUNLINK_MEDIA_WIN_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct H264EncoderCtx H264EncoderCtx;
typedef struct AudioCaptureCtx AudioCaptureCtx;

// H.264 Media Foundation low-latency encoder
H264EncoderCtx* h264_create(int width, int height, int fps, int bitrate_bps);
void h264_destroy(H264EncoderCtx* ctx);
// Input: top-down BGRA (src_w*src_h*4). Scales & converts to NV12 in a single C++ pass.
// Output: Annex-B H.264 bytes written into *out_buf.
// Returns output byte length (>0), 0 if buffered, or <0 on error.
int h264_encode_bgra_scaled(
    H264EncoderCtx* ctx,
    const uint8_t* bgra,
    int src_w,
    int src_h,
    int force_keyframe,
    uint8_t** out_buf,
    int* out_is_keyframe
);

// WASAPI system audio loopback capture (24kHz mono 16-bit PCM)
AudioCaptureCtx* audio_create(void);
void audio_destroy(AudioCaptureCtx* ctx);
// Reads available PCM16 mono 24kHz samples into dst_pcm (max_bytes). Returns bytes written (>=0) or <0 on error.
int audio_read_pcm(AudioCaptureCtx* ctx, uint8_t* dst_pcm, int max_bytes);

#ifdef __cplusplus
}
#endif

#endif
