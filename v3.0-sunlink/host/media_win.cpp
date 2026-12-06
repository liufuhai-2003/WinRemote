#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <objbase.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <stdlib.h>
#include <string.h>

#include "media_win.h"

// Exact Microsoft ICodecAPI COM vtable layout (avoids MinGW-w64 header omission)
struct SL_ICodecAPI : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE IsSupported(const GUID* Api) = 0;
    virtual HRESULT STDMETHODCALLTYPE IsModifiable(const GUID* Api) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetParameterRange(const GUID* Api, VARIANT* ValueMin, VARIANT* ValueMax, VARIANT* SteppingDelta) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetParameterValues(const GUID* Api, VARIANT** Values, ULONG* ValuesCount) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetDefaultValue(const GUID* Api, VARIANT* Value) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetValue(const GUID* Api, VARIANT* Value) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetValue(const GUID* Api, VARIANT* Value) = 0;
};

// Explicit standard Microsoft GUIDs so MinGW-w64 links cleanly across all versions
static const GUID SL_CLSID_CMSH264EncoderMFT =
    {0x6ca50344, 0x051a, 0x4ded, {0x97, 0x79, 0xa4, 0x33, 0x05, 0x16, 0x5e, 0x35}};
static const GUID SL_MFMediaType_Video =
    {0x73646976, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
static const GUID SL_MFVideoFormat_H264 =
    {0x34363248, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
static const GUID SL_MFVideoFormat_NV12 =
    {0x3231564E, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};
static const GUID SL_MF_MT_MAJOR_TYPE =
    {0x48eba18e, 0xf8c9, 0x4687, {0xbf, 0x11, 0x0a, 0x74, 0xc9, 0xf9, 0x6a, 0x8f}};
static const GUID SL_MF_MT_SUBTYPE =
    {0xf7e34c9a, 0x42e8, 0x4714, {0xb7, 0x4b, 0xcb, 0x29, 0xd7, 0x2c, 0x35, 0xe5}};
static const GUID SL_MF_MT_AVG_BITRATE =
    {0x20332624, 0xfb0d, 0x4d9e, {0xbd, 0x0d, 0xcb, 0xf6, 0x78, 0x6c, 0x10, 0x2e}};
static const GUID SL_MF_MT_INTERLACE_MODE =
    {0xe2724bb8, 0xe676, 0x4806, {0xb4, 0xb2, 0xa8, 0xd6, 0xef, 0xb4, 0x4c, 0xcd}};
static const GUID SL_MF_MT_FRAME_SIZE =
    {0x1652c33d, 0xd6b2, 0x4012, {0xb8, 0x34, 0x72, 0x03, 0x08, 0x49, 0xa3, 0x7d}};
static const GUID SL_MF_MT_FRAME_RATE =
    {0xc459a2e8, 0x3d2c, 0x4e44, {0xb1, 0x32, 0xfe, 0xe5, 0x15, 0x6c, 0x7b, 0xb0}};
static const GUID SL_MF_MT_PIXEL_ASPECT_RATIO =
    {0xc6376a1e, 0x8d0a, 0x4027, {0xbe, 0x45, 0x6d, 0x9a, 0x0a, 0xd3, 0x9b, 0xb6}};
static const GUID SL_MF_MT_MPEG2_PROFILE =
    {0xad76a80b, 0x2d5c, 0x4e0b, {0x84, 0xfd, 0x64, 0x6c, 0x22, 0xb9, 0x41, 0x71}};
static const GUID SL_CODECAPI_AVEncCommonLowLatency =
    {0x9d3ecd55, 0x89e8, 0x490a, {0x97, 0x0a, 0x0c, 0x95, 0x48, 0xd5, 0xa5, 0x6e}};
static const GUID SL_CODECAPI_AVEncCommonRateControlMode =
    {0x1c0608e9, 0x370c, 0x4710, {0x8a, 0x58, 0xcb, 0x61, 0x81, 0xc4, 0x24, 0x23}};
static const GUID SL_CODECAPI_AVEncCommonQualityVsSpeed =
    {0x98332df8, 0x03cd, 0x476b, {0x89, 0xfa, 0x3f, 0x9e, 0x44, 0x2d, 0xec, 0x9f}};
static const GUID SL_CODECAPI_AVEncMPVDefaultBPictureCount =
    {0x8d390aac, 0xdc5c, 0x4200, {0xb5, 0x7f, 0x81, 0x4d, 0x04, 0xba, 0xba, 0xb2}};
static const GUID SL_CODECAPI_AVEncMPVGOPSize =
    {0x95f31b26, 0x95a4, 0x41aa, {0x93, 0x03, 0x24, 0x6a, 0x7f, 0xc6, 0xee, 0xf1}};
static const GUID SL_CODECAPI_AVEncVideoForceKeyFrame =
    {0x398c1b98, 0x8353, 0x475a, {0x9e, 0xf2, 0x8f, 0x26, 0x5d, 0x26, 0x03, 0x45}};
static const GUID SL_MFSampleExtension_CleanPoint =
    {0x9cdf01d8, 0xa0f0, 0x43ba, {0xb0, 0x77, 0xea, 0xa0, 0x6c, 0xbd, 0x72, 0x8a}};

static const GUID SL_CLSID_MMDeviceEnumerator =
    {0xbcde0395, 0xe52f, 0x467c, {0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}};
static const GUID SL_IID_IMMDeviceEnumerator =
    {0xa95664d2, 0x9614, 0x4f35, {0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}};
static const GUID SL_IID_IAudioClient =
    {0x1cb9ad4c, 0xdbfa, 0x4c32, {0xb1, 0x78, 0xc2, 0xf5, 0x68, 0xa7, 0x03, 0xb2}};
static const GUID SL_IID_IAudioCaptureClient =
    {0xc8adbd64, 0xe71e, 0x48a0, {0xa4, 0xde, 0x18, 0x5c, 0x39, 0x5c, 0xd3, 0x17}};
static const GUID SL_IID_ICodecAPI =
    {0x901db4c7, 0x31ce, 0x41a2, {0x85, 0xdc, 0x8f, 0xa0, 0xbf, 0x41, 0xb8, 0xda}};
static const GUID SL_IID_IMFTransform =
    {0xbf94c121, 0x5b05, 0x4e6f, {0x80, 0x00, 0xba, 0x59, 0x89, 0x61, 0x41, 0x4d}};

static inline uint64_t pack_u32_pair(uint32_t hi, uint32_t lo) {
    return (static_cast<uint64_t>(hi) << 32) | static_cast<uint64_t>(lo);
}

static inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

struct H264EncoderCtx {
    int width = 0;
    int height = 0;
    int fps = 30;
    int64_t frameIndex = 0;
    bool mfStarted = false;
    bool comInited = false;
    IMFTransform* mft = nullptr;
    SL_ICodecAPI* codecApi = nullptr;
    IMFSample* inSample = nullptr;
    IMFMediaBuffer* inBuffer = nullptr;
    IMFSample* outSample = nullptr;
    IMFMediaBuffer* outBuffer = nullptr;
    bool mftProvidesSamples = false;
    uint8_t* outBytes = nullptr;
    size_t outLen = 0;
    size_t outCap = 0;
};

static void bgra_to_nv12(const uint8_t* bgra, uint8_t* nv12, int w, int h) {
    uint8_t* yPlane = nv12;
    uint8_t* uvPlane = nv12 + w * h;

    for (int y = 0; y < h; y++) {
        const uint8_t* row = bgra + y * w * 4;
        uint8_t* yRow = yPlane + y * w;
        for (int x = 0; x < w; x++) {
            int b = row[x * 4 + 0];
            int g = row[x * 4 + 1];
            int r = row[x * 4 + 2];
            int yVal = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yRow[x] = clamp_u8(yVal);
        }
        if ((y & 1) == 0) {
            const uint8_t* row2 = (y + 1 < h) ? (bgra + (y + 1) * w * 4) : row;
            uint8_t* uvRow = uvPlane + (y / 2) * w;
            for (int x = 0; x < w; x += 2) {
                int x1 = (x + 1 < w) ? (x + 1) : x;
                int b = (row[x * 4 + 0] + row[x1 * 4 + 0] + row2[x * 4 + 0] + row2[x1 * 4 + 0]) >> 2;
                int g = (row[x * 4 + 1] + row[x1 * 4 + 1] + row2[x * 4 + 1] + row2[x1 * 4 + 1]) >> 2;
                int r = (row[x * 4 + 2] + row[x1 * 4 + 2] + row2[x * 4 + 2] + row2[x1 * 4 + 2]) >> 2;
                int uVal = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int vVal = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                uvRow[x] = clamp_u8(uVal);
                uvRow[x + 1] = clamp_u8(vVal);
            }
        }
    }
}

extern "C" {

H264EncoderCtx* h264_create(int width, int height, int fps, int bitrate_bps) {
    if (width < 64 || height < 64) return nullptr;
    width &= ~1;
    height &= ~1;
    if (fps < 5) fps = 15;
    if (fps > 60) fps = 60;
    if (bitrate_bps < 300000) bitrate_bps = 1500000;

    auto* ctx = static_cast<H264EncoderCtx*>(calloc(1, sizeof(H264EncoderCtx)));
    if (!ctx) return nullptr;
    ctx->width = width;
    ctx->height = height;
    ctx->fps = fps;

    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (SUCCEEDED(hr)) ctx->comInited = true;

    hr = MFStartup(MF_VERSION, MFSTARTUP_LITE);
    if (FAILED(hr)) {
        h264_destroy(ctx);
        return nullptr;
    }
    ctx->mfStarted = true;

    hr = CoCreateInstance(
        SL_CLSID_CMSH264EncoderMFT, nullptr, CLSCTX_INPROC_SERVER,
        SL_IID_IMFTransform, reinterpret_cast<void**>(&ctx->mft)
    );
    if (FAILED(hr) || !ctx->mft) {
        h264_destroy(ctx);
        return nullptr;
    }

    // Configure ultra-low-latency zero-B-frame CBR encoding (minimizes encoder buffering)
    if (SUCCEEDED(ctx->mft->QueryInterface(SL_IID_ICodecAPI, reinterpret_cast<void**>(&ctx->codecApi))) && ctx->codecApi) {
        VARIANT vLow;
        VariantInit(&vLow);
        vLow.vt = VT_BOOL;
        vLow.boolVal = VARIANT_TRUE;
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncCommonLowLatency, &vLow);

        VARIANT vBFrames;
        VariantInit(&vBFrames);
        vBFrames.vt = VT_UI4;
        vBFrames.ulVal = 0; // Zero B-frames -> zero reorder latency!
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncMPVDefaultBPictureCount, &vBFrames);

        VARIANT vSpeed;
        VariantInit(&vSpeed);
        vSpeed.vt = VT_UI4;
        vSpeed.ulVal = 0; // Maximum encode speed, minimum delay
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncCommonQualityVsSpeed, &vSpeed);

        VARIANT vCbr;
        VariantInit(&vCbr);
        vCbr.vt = VT_UI4;
        vCbr.ulVal = 0; // eAVEncCommonRateControlMode_CBR = 0
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncCommonRateControlMode, &vCbr);

        VARIANT vGop;
        VariantInit(&vGop);
        vGop.vt = VT_UI4;
        vGop.ulVal = static_cast<ULONG>(fps * 2); // IDR every 2 seconds
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncMPVGOPSize, &vGop);
    }

    // Set Output Type: H.264 Baseline Profile (universal Android MediaCodec + WebCodecs compatibility!)
    IMFMediaType* outType = nullptr;
    hr = MFCreateMediaType(&outType);
    if (FAILED(hr)) { h264_destroy(ctx); return nullptr; }
    outType->SetGUID(SL_MF_MT_MAJOR_TYPE, SL_MFMediaType_Video);
    outType->SetGUID(SL_MF_MT_SUBTYPE, SL_MFVideoFormat_H264);
    outType->SetUINT32(SL_MF_MT_AVG_BITRATE, static_cast<UINT32>(bitrate_bps));
    outType->SetUINT32(SL_MF_MT_INTERLACE_MODE, 2); // MFVideoInterlace_Progressive
    outType->SetUINT64(SL_MF_MT_FRAME_SIZE, pack_u32_pair(width, height));
    outType->SetUINT64(SL_MF_MT_FRAME_RATE, pack_u32_pair(fps, 1));
    outType->SetUINT64(SL_MF_MT_PIXEL_ASPECT_RATIO, pack_u32_pair(1, 1));
    outType->SetUINT32(SL_MF_MT_MPEG2_PROFILE, 66); // eAVEncH264VProfile_Base
    hr = ctx->mft->SetOutputType(0, outType, 0);
    outType->Release();
    if (FAILED(hr)) { h264_destroy(ctx); return nullptr; }

    // Set Input Type: NV12
    IMFMediaType* inType = nullptr;
    hr = MFCreateMediaType(&inType);
    if (FAILED(hr)) { h264_destroy(ctx); return nullptr; }
    inType->SetGUID(SL_MF_MT_MAJOR_TYPE, SL_MFMediaType_Video);
    inType->SetGUID(SL_MF_MT_SUBTYPE, SL_MFVideoFormat_NV12);
    inType->SetUINT32(SL_MF_MT_INTERLACE_MODE, 2);
    inType->SetUINT64(SL_MF_MT_FRAME_SIZE, pack_u32_pair(width, height));
    inType->SetUINT64(SL_MF_MT_FRAME_RATE, pack_u32_pair(fps, 1));
    inType->SetUINT64(SL_MF_MT_PIXEL_ASPECT_RATIO, pack_u32_pair(1, 1));
    hr = ctx->mft->SetInputType(0, inType, 0);
    inType->Release();
    if (FAILED(hr)) { h264_destroy(ctx); return nullptr; }

    MFT_OUTPUT_STREAM_INFO osi{};
    if (SUCCEEDED(ctx->mft->GetOutputStreamInfo(0, &osi))) {
        ctx->mftProvidesSamples = (osi.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
    }

    // Pre-allocate reusable input NV12 sample/buffer (zero per-frame allocation!)
    DWORD nv12Size = static_cast<DWORD>(width * height * 3 / 2);
    if (FAILED(MFCreateMemoryBuffer(nv12Size, &ctx->inBuffer)) ||
        FAILED(MFCreateSample(&ctx->inSample))) {
        h264_destroy(ctx);
        return nullptr;
    }
    ctx->inSample->AddBuffer(ctx->inBuffer);

    if (!ctx->mftProvidesSamples) {
        DWORD outCap = osi.cbSize > 0 ? osi.cbSize : (1024 * 1024);
        if (outCap < 512 * 1024) outCap = 512 * 1024;
        if (FAILED(MFCreateMemoryBuffer(outCap, &ctx->outBuffer)) ||
            FAILED(MFCreateSample(&ctx->outSample))) {
            h264_destroy(ctx);
            return nullptr;
        }
        ctx->outSample->AddBuffer(ctx->outBuffer);
    }

    ctx->mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    ctx->mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    return ctx;
}

void h264_destroy(H264EncoderCtx* ctx) {
    if (!ctx) return;
    if (ctx->mft) {
        ctx->mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        ctx->mft->Release();
        ctx->mft = nullptr;
    }
    if (ctx->codecApi) { ctx->codecApi->Release(); ctx->codecApi = nullptr; }
    if (ctx->inBuffer) { ctx->inBuffer->Release(); ctx->inBuffer = nullptr; }
    if (ctx->inSample) { ctx->inSample->Release(); ctx->inSample = nullptr; }
    if (ctx->outBuffer) { ctx->outBuffer->Release(); ctx->outBuffer = nullptr; }
    if (ctx->outSample) { ctx->outSample->Release(); ctx->outSample = nullptr; }
    if (ctx->outBytes) { free(ctx->outBytes); ctx->outBytes = nullptr; }
    if (ctx->mfStarted) MFShutdown();
    if (ctx->comInited) CoUninitialize();
    free(ctx);
}

int h264_encode_bgra(
    H264EncoderCtx* ctx,
    const uint8_t* bgra,
    int force_keyframe,
    uint8_t** out_buf,
    int* out_is_keyframe
) {
    if (!ctx || !ctx->mft || !bgra || !out_buf || !out_is_keyframe) return -1;

    if (force_keyframe && ctx->codecApi) {
        VARIANT vKey;
        VariantInit(&vKey);
        vKey.vt = VT_UI4;
        vKey.ulVal = 1;
        ctx->codecApi->SetValue(&SL_CODECAPI_AVEncVideoForceKeyFrame, &vKey);
    }

    BYTE* dst = nullptr;
    DWORD maxLen = 0;
    HRESULT hr = ctx->inBuffer->Lock(&dst, &maxLen, nullptr);
    if (FAILED(hr) || !dst) return -2;

    bgra_to_nv12(bgra, dst, ctx->width, ctx->height);
    ctx->inBuffer->Unlock();
    ctx->inBuffer->SetCurrentLength(static_cast<DWORD>(ctx->width * ctx->height * 3 / 2));

    LONGLONG dur = 10000000LL / ctx->fps;
    LONGLONG pts = ctx->frameIndex * dur;
    ctx->frameIndex++;
    ctx->inSample->SetSampleTime(pts);
    ctx->inSample->SetSampleDuration(dur);

    hr = ctx->mft->ProcessInput(0, ctx->inSample, 0);
    if (FAILED(hr) && hr != MF_E_NOTACCEPTING) return -3;

    ctx->outLen = 0;
    *out_is_keyframe = 0;

    for (;;) {
        MFT_OUTPUT_DATA_BUFFER odb{};
        odb.dwStreamID = 0;
        if (!ctx->mftProvidesSamples) {
            ctx->outBuffer->SetCurrentLength(0);
            odb.pSample = ctx->outSample;
        }
        DWORD status = 0;
        hr = ctx->mft->ProcessOutput(0, 1, &odb, &status);
        if (odb.pEvents) odb.pEvents->Release();

        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
            break;
        }
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            IMFMediaType* newType = nullptr;
            if (SUCCEEDED(ctx->mft->GetOutputAvailableType(0, 0, &newType)) && newType) {
                ctx->mft->SetOutputType(0, newType, 0);
                newType->Release();
            }
            continue;
        }
        if (FAILED(hr)) {
            if (ctx->mftProvidesSamples && odb.pSample) odb.pSample->Release();
            return -4;
        }

        if (odb.pSample) {
            UINT32 clean = 0;
            if (SUCCEEDED(odb.pSample->GetUINT32(SL_MFSampleExtension_CleanPoint, &clean)) && clean != 0) {
                *out_is_keyframe = 1;
            }
            IMFMediaBuffer* mb = nullptr;
            if (SUCCEEDED(odb.pSample->ConvertToContiguousBuffer(&mb)) && mb) {
                BYTE* pData = nullptr;
                DWORD curLen = 0;
                if (SUCCEEDED(mb->Lock(&pData, nullptr, &curLen)) && pData && curLen > 0) {
                    size_t needed = ctx->outLen + curLen;
                    if (needed > ctx->outCap) {
                        size_t newCap = needed < 262144 ? 262144 : needed * 2;
                        uint8_t* nb = static_cast<uint8_t*>(realloc(ctx->outBytes, newCap));
                        if (nb) {
                            ctx->outBytes = nb;
                            ctx->outCap = newCap;
                        }
                    }
                    if (ctx->outBytes && ctx->outLen + curLen <= ctx->outCap) {
                        memcpy(ctx->outBytes + ctx->outLen, pData, curLen);
                        ctx->outLen += curLen;
                    }
                    mb->Unlock();
                }
                mb->Release();
            }
            if (ctx->mftProvidesSamples) odb.pSample->Release();
        }
    }

    if (ctx->outLen == 0 || !ctx->outBytes) {
        *out_buf = nullptr;
        return 0;
    }
    *out_buf = ctx->outBytes;
    return static_cast<int>(ctx->outLen);
}

// --- WASAPI System Audio Loopback Capture (downsampled to 24kHz mono PCM16) ---

struct AudioCaptureCtx {
    bool comInited = false;
    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* client = nullptr;
    IAudioCaptureClient* capture = nullptr;
    WAVEFORMATEX* mixFmt = nullptr;
    bool isFloat = false;
    int srcRate = 48000;
    int srcChannels = 2;
    double phase = 0.0;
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

    REFERENCE_TIME hnsDur = 1000000; // 100ms buffer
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
