#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <objbase.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <stdlib.h>
#include <string.h>

#include "media_win.h"

static const GUID SL_CLSID_MMDeviceEnumerator =
    {0xbcde0395, 0xe52f, 0x467c, {0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}};
static const GUID SL_IID_IMMDeviceEnumerator =
    {0xa95664d2, 0x9614, 0x4f35, {0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}};
static const GUID SL_IID_IAudioClient =
    {0x1cb9ad4c, 0xdbfa, 0x4c32, {0xb1, 0x78, 0xc2, 0xf5, 0x68, 0xa7, 0x03, 0xb2}};
static const GUID SL_IID_IAudioCaptureClient =
    {0xc8adbd64, 0xe71e, 0x48a0, {0xa4, 0xde, 0x18, 0x5c, 0x39, 0x5c, 0xd3, 0x17}};

extern "C" {

struct AudioCaptureCtx {
    bool comInited;
    IMMDeviceEnumerator* enumerator;
    IMMDevice* device;
    IAudioClient* client;
    IAudioCaptureClient* capture;
    WAVEFORMATEX* mixFmt;
    bool isFloat;
    int srcRate;
    int srcChannels;
    double phase;
};

AudioCaptureCtx* audio_create(void) {
    auto* ctx = static_cast<AudioCaptureCtx*>(calloc(1, sizeof(AudioCaptureCtx)));
    if (!ctx) return nullptr;
    ctx->srcRate = 48000;
    ctx->srcChannels = 2;
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (SUCCEEDED(hr)) ctx->comInited = true;

    hr = CoCreateInstance(
        SL_CLSID_MMDeviceEnumerator, nullptr, CLSCTX_ALL,
        SL_IID_IMMDeviceEnumerator, reinterpret_cast<void**>(&ctx->enumerator)
    );
    if (FAILED(hr) || !ctx->enumerator) { audio_destroy(ctx); return nullptr; }

    hr = ctx->enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &ctx->device);
    if (FAILED(hr) || !ctx->device) { audio_destroy(ctx); return nullptr; }

    hr = ctx->device->Activate(SL_IID_IAudioClient, CLSCTX_ALL, nullptr, reinterpret_cast<void**>(&ctx->client));
    if (FAILED(hr) || !ctx->client) { audio_destroy(ctx); return nullptr; }

    hr = ctx->client->GetMixFormat(&ctx->mixFmt);
    if (FAILED(hr) || !ctx->mixFmt) { audio_destroy(ctx); return nullptr; }

    ctx->srcRate = static_cast<int>(ctx->mixFmt->nSamplesPerSec);
    ctx->srcChannels = static_cast<int>(ctx->mixFmt->nChannels);
    if (ctx->mixFmt->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) {
        ctx->isFloat = true;
    } else if (ctx->mixFmt->wFormatTag == WAVE_FORMAT_EXTENSIBLE && ctx->mixFmt->cbSize >= 22) {
        auto* ext = reinterpret_cast<WAVEFORMATEXTENSIBLE*>(ctx->mixFmt);
        static const GUID KSDATAFORMAT_SUBTYPE_IEEE_FLOAT_SL =
            {0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
        ctx->isFloat = (memcmp(&ext->SubFormat, &KSDATAFORMAT_SUBTYPE_IEEE_FLOAT_SL, sizeof(GUID)) == 0);
    }

    REFERENCE_TIME hnsDur = 400000; // 40ms low-latency loopback buffer
    hr = ctx->client->Initialize(
        AUDCLNT_SHAREMODE_SHARED,
        AUDCLNT_STREAMFLAGS_LOOPBACK,
        hnsDur, 0, ctx->mixFmt, nullptr
    );
    if (FAILED(hr)) { audio_destroy(ctx); return nullptr; }

    hr = ctx->client->GetService(SL_IID_IAudioCaptureClient, reinterpret_cast<void**>(&ctx->capture));
    if (FAILED(hr) || !ctx->capture) { audio_destroy(ctx); return nullptr; }

    hr = ctx->client->Start();
    if (FAILED(hr)) { audio_destroy(ctx); return nullptr; }
    return ctx;
}

void audio_destroy(AudioCaptureCtx* ctx) {
    if (!ctx) return;
    if (ctx->client) { ctx->client->Stop(); ctx->client->Release(); }
    if (ctx->capture) ctx->capture->Release();
    if (ctx->device) ctx->device->Release();
    if (ctx->enumerator) ctx->enumerator->Release();
    if (ctx->mixFmt) CoTaskMemFree(ctx->mixFmt);
    if (ctx->comInited) CoUninitialize();
    free(ctx);
}

int audio_read_pcm(AudioCaptureCtx* ctx, uint8_t* dst_pcm, int max_bytes) {
    if (!ctx || !ctx->capture || !dst_pcm || max_bytes < 4) return -1;
    int16_t* outSamples = reinterpret_cast<int16_t*>(dst_pcm);
    int maxSamples = max_bytes / 2;
    int written = 0;

    const double step = static_cast<double>(ctx->srcRate) / 24000.0;

    for (;;) {
        UINT32 packetFrames = 0;
        HRESULT hr = ctx->capture->GetNextPacketSize(&packetFrames);
        if (FAILED(hr) || packetFrames == 0) break;

        BYTE* data = nullptr;
        UINT32 numFrames = 0;
        DWORD flags = 0;
        hr = ctx->capture->GetBuffer(&data, &numFrames, &flags, nullptr, nullptr);
        if (FAILED(hr)) break;

        bool silent = (flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0;
        int ch = ctx->srcChannels > 0 ? ctx->srcChannels : 2;

        while (ctx->phase < static_cast<double>(numFrames) && written < maxSamples) {
            int idx = static_cast<int>(ctx->phase);
            int16_t sample16 = 0;
            if (!silent && data) {
                if (ctx->isFloat) {
                    const float* f = reinterpret_cast<const float*>(data) + idx * ch;
                    float sum = 0.0f;
                    for (int c = 0; c < ch; c++) sum += f[c];
                    float avg = sum / static_cast<float>(ch);
                    if (avg > 1.0f) avg = 1.0f;
                    if (avg < -1.0f) avg = -1.0f;
                    sample16 = static_cast<int16_t>(avg * 32767.0f);
                } else {
                    const int16_t* s = reinterpret_cast<const int16_t*>(data) + idx * ch;
                    int sum = 0;
                    for (int c = 0; c < ch; c++) sum += s[c];
                    sample16 = static_cast<int16_t>(sum / ch);
                }
            }
            outSamples[written++] = sample16;
            ctx->phase += step;
        }
        ctx->phase -= static_cast<double>(numFrames);
        if (ctx->phase < 0.0) ctx->phase = 0.0;

        ctx->capture->ReleaseBuffer(numFrames);
        if (written >= maxSamples) break;
    }

    return written * 2;
}

} // extern "C"
