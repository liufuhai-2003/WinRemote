#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <x264.h>
#include <turbojpeg.h>

#include "media_win.h"

static inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Fast single-pass BGRA (with arbitrary row pitch) -> scaled I420 (YUV420p)
void sl_bgra_to_i420_scaled(
    const uint8_t* src,
    int src_pitch,
    int sw,
    int sh,
    uint8_t* dst_y,
    uint8_t* dst_u,
    uint8_t* dst_v,
    int dw,
    int dh
) {
    const int uv_w = dw >> 1;
    for (int y = 0; y < dh; y++) {
        const int sy = (y * sh) / dh;
        const uint8_t* row = src + sy * src_pitch;
        uint8_t* y_row = dst_y + y * dw;

        if (sw == dw) {
            for (int x = 0; x < dw; x++) {
                const uint8_t* p = row + (x << 2);
                y_row[x] = clamp_u8(((66 * p[2] + 129 * p[1] + 25 * p[0] + 128) >> 8) + 16);
            }
        } else {
            for (int x = 0; x < dw; x++) {
                const int sx = (x * sw) / dw;
                const uint8_t* p = row + (sx << 2);
                y_row[x] = clamp_u8(((66 * p[2] + 129 * p[1] + 25 * p[0] + 128) >> 8) + 16);
            }
        }

        if ((y & 1) == 0) {
            uint8_t* u_row = dst_u + (y >> 1) * uv_w;
            uint8_t* v_row = dst_v + (y >> 1) * uv_w;
            for (int ux = 0; ux < uv_w; ux++) {
                const int x = ux << 1;
                const int sx = (sw == dw) ? x : ((x * sw) / dw);
                const uint8_t* p = row + (sx << 2);
                const int b = p[0], g = p[1], r = p[2];
                u_row[ux] = clamp_u8(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                v_row[ux] = clamp_u8(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
            }
        }
    }
}

void sl_scale_bgra(
    const uint8_t* src,
    int src_pitch,
    int sw,
    int sh,
    uint8_t* dst,
    int dw,
    int dh
) {
    const int dst_pitch = dw * 4;
    if (sw == dw && sh == dh && src_pitch == dst_pitch) {
        memcpy(dst, src, static_cast<size_t>(dst_pitch) * dh);
        return;
    }
    for (int y = 0; y < dh; y++) {
        const int sy = (y * sh) / dh;
        const uint8_t* srow = src + sy * src_pitch;
        uint8_t* drow = dst + y * dst_pitch;
        if (sw == dw) {
            memcpy(drow, srow, static_cast<size_t>(dst_pitch));
        } else {
            const uint32_t* s32 = reinterpret_cast<const uint32_t*>(srow);
            uint32_t* d32 = reinterpret_cast<uint32_t*>(drow);
            for (int x = 0; x < dw; x++) {
                d32[x] = s32[(x * sw) / dw];
            }
        }
    }
}

struct SLX264State {
    x264_t* enc;
    x264_param_t param;
    int width;
    int height;
    int fps;
    int kbps;
    int64_t pts;
    uint8_t* y_plane;
    uint8_t* u_plane;
    uint8_t* v_plane;
};

static SLX264State g_x264 = {};

void sl_x264_close_internal() {
    if (g_x264.enc) {
        x264_encoder_close(g_x264.enc);
        g_x264.enc = nullptr;
    }
    if (g_x264.y_plane) {
        free(g_x264.y_plane);
        g_x264.y_plane = nullptr;
        g_x264.u_plane = nullptr;
        g_x264.v_plane = nullptr;
    }
    g_x264.width = 0;
    g_x264.height = 0;
}

int sl_x264_encode_bgra_internal(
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
) {
    dw &= ~1;
    dh &= ~1;
    if (dw < 64 || dh < 64) return -1;
    if (fps < 5) fps = 15;
    if (fps > 60) fps = 60;
    if (kbps < 300) kbps = 1200;

    if (!g_x264.enc || g_x264.width != dw || g_x264.height != dh || g_x264.fps != fps) {
        sl_x264_close_internal();

        x264_param_t param;
        if (x264_param_default_preset(&param, "ultrafast", "zerolatency") < 0) {
            return -2;
        }
        param.i_csp = X264_CSP_I420;
        param.i_width = dw;
        param.i_height = dh;
        param.i_fps_num = fps;
        param.i_fps_den = 1;
        param.i_threads = 4;
        param.b_sliced_threads = 1;
        param.i_bframe = 0;
        param.i_frame_reference = 1; // Forces SPS max_num_reorder_frames=0 & max_dec_frame_buffering=1
        param.rc.i_lookahead = 0;
        param.i_sync_lookahead = 0;
        param.b_vfr_input = 0;
        param.b_repeat_headers = 1;
        param.b_annexb = 1;
        param.i_keyint_max = fps * 3;
        param.i_keyint_min = fps;
        param.i_log_level = X264_LOG_NONE;

        // Sharp desktop text with tight per-frame VBV cap so WAN/Frp tunnels never suffer burst stalls
        param.rc.i_rc_method = X264_RC_CRF;
        param.rc.f_rf_constant = (kbps <= 1500) ? 27.0f : ((kbps <= 2200) ? 25.0f : 23.0f);
        param.rc.f_rf_constant_max = 36.0f;
        param.rc.i_vbv_max_bitrate = kbps;
        int vbv_buf = (kbps * 2) / fps; // ~2-frame ultra-tight burst cap for smooth SakuraFrp TCP!
        if (vbv_buf < 100) vbv_buf = 100;
        if (vbv_buf > kbps / 2) vbv_buf = kbps / 2;
        param.rc.i_vbv_buffer_size = vbv_buf;

        x264_param_apply_profile(&param, "baseline");

        g_x264.enc = x264_encoder_open(&param);
        if (!g_x264.enc) return -3;
        g_x264.param = param;

        size_t y_sz = static_cast<size_t>(dw) * dh;
        size_t uv_sz = y_sz >> 2;
        uint8_t* mem = static_cast<uint8_t*>(malloc(y_sz + uv_sz * 2));
        if (!mem) {
            sl_x264_close_internal();
            return -4;
        }
        g_x264.y_plane = mem;
        g_x264.u_plane = mem + y_sz;
        g_x264.v_plane = mem + y_sz + uv_sz;
        g_x264.width = dw;
        g_x264.height = dh;
        g_x264.fps = fps;
        g_x264.kbps = kbps;
        g_x264.pts = 0;
        force_key = 1;
    } else if (g_x264.kbps != kbps) {
        // Live ABR bitrate adjustment via x264_encoder_reconfig: ZERO encoder restart, ZERO IDR spike!
        g_x264.param.rc.i_vbv_max_bitrate = kbps;
        int vbv_buf = (kbps * 2) / fps;
        if (vbv_buf < 100) vbv_buf = 100;
        if (vbv_buf > kbps / 2) vbv_buf = kbps / 2;
        g_x264.param.rc.i_vbv_buffer_size = vbv_buf;
        g_x264.param.rc.f_rf_constant = (kbps <= 1500) ? 27.0f : ((kbps <= 2200) ? 25.0f : 23.0f);
        x264_encoder_reconfig(g_x264.enc, &g_x264.param);
        g_x264.kbps = kbps;
    }

    sl_bgra_to_i420_scaled(bgra, pitch, sw, sh, g_x264.y_plane, g_x264.u_plane, g_x264.v_plane, dw, dh);

    x264_picture_t pic_in;
    x264_picture_t pic_out;
    x264_picture_init(&pic_in);
    pic_in.img.i_csp = X264_CSP_I420;
    pic_in.img.i_plane = 3;
    pic_in.img.plane[0] = g_x264.y_plane;
    pic_in.img.plane[1] = g_x264.u_plane;
    pic_in.img.plane[2] = g_x264.v_plane;
    pic_in.img.i_stride[0] = dw;
    pic_in.img.i_stride[1] = dw >> 1;
    pic_in.img.i_stride[2] = dw >> 1;
    pic_in.i_pts = g_x264.pts++;
    pic_in.i_type = force_key ? X264_TYPE_IDR : X264_TYPE_AUTO;

    x264_nal_t* nals = nullptr;
    int num_nals = 0;
    int bytes = x264_encoder_encode(g_x264.enc, &nals, &num_nals, &pic_in, &pic_out);
    if (bytes <= 0 || !nals || num_nals <= 0) {
        return 0;
    }
    *out_ptr = nals[0].p_payload; // x264 guarantees all NAL payloads are contiguous in nals[0].p_payload
    *out_is_key = pic_out.b_keyframe ? 1 : 0;
    return bytes;
}

// --- SIMD libturbojpeg Dirty-Tile & Full-Frame Encoder ---

struct SLTileState {
    tjhandle tj;
    uint8_t* scaled_bgra;
    size_t scaled_cap;
    uint32_t* hashes;
    int cols;
    int rows;
    int last_w;
    int last_h;
    uint8_t* out_buf;
    size_t out_cap;
};

static SLTileState g_tiles = {nullptr, nullptr, 0, nullptr, 0, 0, 0, 0, nullptr, 0};

void sl_tiles_close_internal() {
    if (g_tiles.tj) {
        tjDestroy(g_tiles.tj);
        g_tiles.tj = nullptr;
    }
    if (g_tiles.scaled_bgra) { free(g_tiles.scaled_bgra); g_tiles.scaled_bgra = nullptr; g_tiles.scaled_cap = 0; }
    if (g_tiles.hashes) { free(g_tiles.hashes); g_tiles.hashes = nullptr; }
    if (g_tiles.out_buf) { free(g_tiles.out_buf); g_tiles.out_buf = nullptr; g_tiles.out_cap = 0; }
    g_tiles.cols = 0;
    g_tiles.rows = 0;
    g_tiles.last_w = 0;
    g_tiles.last_h = 0;
}

static uint32_t fnv1a_tile_bgra(const uint8_t* bgra, int stride, int x0, int y0, int tw, int th) {
    uint32_t h = 2166136261u;
    for (int y = 0; y < th; y += 2) {
        const uint32_t* row = reinterpret_cast<const uint32_t*>(bgra + (y0 + y) * stride + x0 * 4);
        for (int x = 0; x < tw; x++) {
            h ^= (row[x] & 0x00FFFFFFu);
            h *= 16777619u;
        }
    }
    return h;
}

static bool ensure_tile_out_cap(size_t need) {
    if (need <= g_tiles.out_cap) return true;
    size_t cap = need < 524288 ? 524288 : need * 2;
    uint8_t* nb = static_cast<uint8_t*>(realloc(g_tiles.out_buf, cap));
    if (!nb) return false;
    g_tiles.out_buf = nb;
    g_tiles.out_cap = cap;
    return true;
}

int sl_tiles_encode_bgra_internal(
    const uint8_t* bgra,
    int pitch,
    int sw,
    int sh,
    int dw,
    int dh,
    int quality,
    int force_full,
    uint8_t** out_ptr
) {
    if (dw < 16 || dh < 16) return -1;
    if (quality < 25) quality = 25;
    if (quality > 92) quality = 92;

    if (!g_tiles.tj) {
        g_tiles.tj = tjInitCompress();
        if (!g_tiles.tj) return -2;
    }

    size_t needed = static_cast<size_t>(dw) * dh * 4;
    if (needed > g_tiles.scaled_cap) {
        uint8_t* nb = static_cast<uint8_t*>(realloc(g_tiles.scaled_bgra, needed));
        if (!nb) return -3;
        g_tiles.scaled_bgra = nb;
        g_tiles.scaled_cap = needed;
    }

    sl_scale_bgra(bgra, pitch, sw, sh, g_tiles.scaled_bgra, dw, dh);

    const int TILE = 96;
    const int cols = (dw + TILE - 1) / TILE;
    const int rows = (dh + TILE - 1) / TILE;
    const int total = cols * rows;
    const int stride = dw * 4;

    if (force_full || !g_tiles.hashes || g_tiles.cols != cols || g_tiles.rows != rows ||
        g_tiles.last_w != dw || g_tiles.last_h != dh) {
        uint32_t* nh = static_cast<uint32_t*>(realloc(g_tiles.hashes, static_cast<size_t>(total) * sizeof(uint32_t)));
        if (!nh) return -4;
        g_tiles.hashes = nh;
        g_tiles.cols = cols;
        g_tiles.rows = rows;
        g_tiles.last_w = dw;
        g_tiles.last_h = dh;
        for (int ty = 0; ty < rows; ty++) {
            int y0 = ty * TILE;
            int th = (y0 + TILE > dh) ? (dh - y0) : TILE;
            for (int tx = 0; tx < cols; tx++) {
                int x0 = tx * TILE;
                int tw = (x0 + TILE > dw) ? (dw - x0) : TILE;
                g_tiles.hashes[ty * cols + tx] = fnv1a_tile_bgra(g_tiles.scaled_bgra, stride, x0, y0, tw, th);
            }
        }
        force_full = 1;
    }

    struct DirtyRect { int x, y, w, h; };
    DirtyRect* dirty = nullptr;
    int dirty_cnt = 0;

    if (!force_full) {
        dirty = static_cast<DirtyRect*>(malloc(static_cast<size_t>(total) * sizeof(DirtyRect)));
        if (!dirty) return -5;
        for (int ty = 0; ty < rows; ty++) {
            int y0 = ty * TILE;
            int th = (y0 + TILE > dh) ? (dh - y0) : TILE;
            for (int tx = 0; tx < cols; tx++) {
                int x0 = tx * TILE;
                int tw = (x0 + TILE > dw) ? (dw - x0) : TILE;
                int idx = ty * cols + tx;
                uint32_t h = fnv1a_tile_bgra(g_tiles.scaled_bgra, stride, x0, y0, tw, th);
                if (h != g_tiles.hashes[idx]) {
                    g_tiles.hashes[idx] = h;
                    dirty[dirty_cnt++] = {x0, y0, tw, th};
                }
            }
        }
        if (dirty_cnt == 0) {
            free(dirty);
            return 0;
        }
        if (dirty_cnt * 100 > total * 45) {
            force_full = 1;
        }
    }

    if (force_full) {
        if (dirty) free(dirty);
        unsigned char* jpg_buf = nullptr;
        unsigned long jpg_sz = 0;
        if (tjCompress2(g_tiles.tj, g_tiles.scaled_bgra, dw, stride, dh, TJPF_BGRA,
                        &jpg_buf, &jpg_sz, TJSAMP_420, quality, TJFLAG_FASTDCT) != 0 || !jpg_buf) {
            if (jpg_buf) tjFree(jpg_buf);
            return -6;
        }
        if (!ensure_tile_out_cap(1 + jpg_sz)) {
            tjFree(jpg_buf);
            return -7;
        }
        g_tiles.out_buf[0] = 1; // 1 = full frame JPEG
        memcpy(g_tiles.out_buf + 1, jpg_buf, jpg_sz);
        tjFree(jpg_buf);
        *out_ptr = g_tiles.out_buf;
        return static_cast<int>(1 + jpg_sz);
    }

    if (!ensure_tile_out_cap(3 + static_cast<size_t>(dirty_cnt) * 4096)) {
        free(dirty);
        return -8;
    }
    g_tiles.out_buf[0] = 0; // 0 = dirty tiles packet
    g_tiles.out_buf[1] = static_cast<uint8_t>((dirty_cnt >> 8) & 0xFF);
    g_tiles.out_buf[2] = static_cast<uint8_t>(dirty_cnt & 0xFF);
    size_t pos = 3;
    int encoded_cnt = 0;

    for (int i = 0; i < dirty_cnt; i++) {
        const DirtyRect& r = dirty[i];
        const uint8_t* sub = g_tiles.scaled_bgra + r.y * stride + r.x * 4;
        unsigned char* jpg_buf = nullptr;
        unsigned long jpg_sz = 0;
        if (tjCompress2(g_tiles.tj, sub, r.w, stride, r.h, TJPF_BGRA,
                        &jpg_buf, &jpg_sz, TJSAMP_420, quality, TJFLAG_FASTDCT) != 0 || !jpg_buf) {
            if (jpg_buf) tjFree(jpg_buf);
            continue;
        }
        if (!ensure_tile_out_cap(pos + 12 + jpg_sz)) {
            tjFree(jpg_buf);
            break;
        }
        uint8_t* p = g_tiles.out_buf + pos;
        p[0] = static_cast<uint8_t>((r.x >> 8) & 0xFF);
        p[1] = static_cast<uint8_t>(r.x & 0xFF);
        p[2] = static_cast<uint8_t>((r.y >> 8) & 0xFF);
        p[3] = static_cast<uint8_t>(r.y & 0xFF);
        p[4] = static_cast<uint8_t>((r.w >> 8) & 0xFF);
        p[5] = static_cast<uint8_t>(r.w & 0xFF);
        p[6] = static_cast<uint8_t>((r.h >> 8) & 0xFF);
        p[7] = static_cast<uint8_t>(r.h & 0xFF);
        p[8] = static_cast<uint8_t>((jpg_sz >> 24) & 0xFF);
        p[9] = static_cast<uint8_t>((jpg_sz >> 16) & 0xFF);
        p[10] = static_cast<uint8_t>((jpg_sz >> 8) & 0xFF);
        p[11] = static_cast<uint8_t>(jpg_sz & 0xFF);
        memcpy(p + 12, jpg_buf, jpg_sz);
        pos += 12 + jpg_sz;
        encoded_cnt++;
        tjFree(jpg_buf);
    }
    free(dirty);
    if (encoded_cnt == 0) return 0;
    g_tiles.out_buf[1] = static_cast<uint8_t>((encoded_cnt >> 8) & 0xFF);
    g_tiles.out_buf[2] = static_cast<uint8_t>(encoded_cnt & 0xFF);
    *out_ptr = g_tiles.out_buf;
    return static_cast<int>(pos);
}

extern "C" {

uint32_t sl_fast_frame_hash(const uint8_t* bgra, int sw, int sh, int pitch) {
    if (!bgra || sw <= 0 || sh <= 0) return 0;
    uint32_t h = 2166136261u;
    // Sample every 4th row and every 4th pixel for <0.15ms full-screen change detection
    for (int y = 0; y < sh; y += 4) {
        const uint32_t* row = reinterpret_cast<const uint32_t*>(bgra + y * pitch);
        for (int x = 0; x < sw; x += 4) {
            h ^= (row[x] & 0x00FFFFFFu);
            h *= 16777619u;
        }
    }
    return h == 0 ? 1 : h;
}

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
) {
    return sl_x264_encode_bgra_internal(bgra, pitch, sw, sh, dw, dh, fps, kbps, force_key, out_ptr, out_is_key);
}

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
) {
    return sl_tiles_encode_bgra_internal(bgra, pitch, sw, sh, dw, dh, quality, force_full, out_ptr);
}

void sl_release_video_codecs(void) {
    sl_x264_close_internal();
    sl_tiles_close_internal();
}

} // extern "C"
