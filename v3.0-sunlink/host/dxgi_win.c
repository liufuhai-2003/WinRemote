#define COBJMACROS
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// Explicit official Windows COM IIDs (avoids MinGW uuid linker discrepancies)
static const GUID SUNLINK_IID_IDXGIFactory1 =
    {0x770aae78, 0xf26f, 0x4dba, {0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87}};
static const GUID SUNLINK_IID_IDXGIOutput1 =
    {0x00cddea8, 0x939b, 0x4b83, {0xa3, 0x40, 0xa6, 0x85, 0x22, 0x66, 0x66, 0xcc}};
static const GUID SUNLINK_IID_ID3D11Texture2D =
    {0x6f15aaf2, 0xd208, 0x4e89, {0x9a, 0xb4, 0x48, 0x95, 0x35, 0xd3, 0x4f, 0x9c}};

#ifndef DXGI_ERROR_ACCESS_LOST
#define DXGI_ERROR_ACCESS_LOST ((HRESULT)0x887A0026L)
#endif
#ifndef DXGI_ERROR_WAIT_TIMEOUT
#define DXGI_ERROR_WAIT_TIMEOUT ((HRESULT)0x887A0027L)
#endif

typedef struct {
    ID3D11Device*           device;
    ID3D11DeviceContext*    ctx;
    IDXGIOutputDuplication* dupl;
    ID3D11Texture2D*        staging;
    uint8_t*                buf;
    int                     width;
    int                     height;
    int                     has_frame;
} DXGICapturer;

void dxgi_close(void* handle) {
    if (!handle) return;
    DXGICapturer* c = (DXGICapturer*)handle;
    if (c->staging) {
        ID3D11Texture2D_Release(c->staging);
        c->staging = NULL;
    }
    if (c->dupl) {
        IDXGIOutputDuplication_Release(c->dupl);
        c->dupl = NULL;
    }
    if (c->ctx) {
        ID3D11DeviceContext_Release(c->ctx);
        c->ctx = NULL;
    }
    if (c->device) {
        ID3D11Device_Release(c->device);
        c->device = NULL;
    }
    if (c->buf) {
        free(c->buf);
        c->buf = NULL;
    }
    free(c);
}

// Opens DXGI Desktop Duplication for monitor_idx (0 = primary desktop output).
// Supports hybrid GPU laptops (Intel iGPU + NVIDIA/AMD dGPU) by enumerating all adapters
// and creating the D3D11 device on the exact adapter driving the target display.
void* dxgi_open(int monitor_idx, int* out_w, int* out_h) {
    IDXGIFactory1* factory = NULL;
    HRESULT hr = CreateDXGIFactory1(&SUNLINK_IID_IDXGIFactory1, (void**)&factory);
    if (FAILED(hr) || !factory) {
        return NULL;
    }

    IDXGIAdapter1* target_adapter = NULL;
    IDXGIOutput*   target_output  = NULL;
    DXGI_OUTPUT_DESC target_desc;
    memset(&target_desc, 0, sizeof(target_desc));

    int found_idx = 0;
    for (UINT a = 0; ; a++) {
        IDXGIAdapter1* adapter = NULL;
        if (FAILED(IDXGIFactory1_EnumAdapters1(factory, a, &adapter)) || !adapter) {
            break;
        }
        for (UINT o = 0; ; o++) {
            IDXGIOutput* output = NULL;
            if (FAILED(IDXGIAdapter1_EnumOutputs(adapter, o, &output)) || !output) {
                break;
            }
            DXGI_OUTPUT_DESC desc;
            memset(&desc, 0, sizeof(desc));
            if (SUCCEEDED(IDXGIOutput_GetDesc(output, &desc)) && desc.AttachedToDesktop) {
                int is_primary = (desc.DesktopCoordinates.left == 0 && desc.DesktopCoordinates.top == 0);
                int match = (monitor_idx == 0) ? is_primary : (found_idx == monitor_idx);
                if (match && !target_output) {
                    target_adapter = adapter;
                    IDXGIAdapter1_AddRef(target_adapter);
                    target_output = output;
                    IDXGIOutput_AddRef(target_output);
                    target_desc = desc;
                } else if (!target_output && monitor_idx == 0 && found_idx == 0) {
                    // Fallback to first attached output if primary check didn't hit
                    target_adapter = adapter;
                    IDXGIAdapter1_AddRef(target_adapter);
                    target_output = output;
                    IDXGIOutput_AddRef(target_output);
                    target_desc = desc;
                }
                found_idx++;
            }
            IDXGIOutput_Release(output);
        }
        IDXGIAdapter1_Release(adapter);
        if (target_output && (monitor_idx != 0 || (target_desc.DesktopCoordinates.left == 0 && target_desc.DesktopCoordinates.top == 0))) {
            break;
        }
    }
    IDXGIFactory1_Release(factory);

    if (!target_adapter || !target_output) {
        if (target_output) IDXGIOutput_Release(target_output);
        if (target_adapter) IDXGIAdapter1_Release(target_adapter);
        return NULL;
    }

    D3D_FEATURE_LEVEL fl_in[] = {
        D3D_FEATURE_LEVEL_11_1,
        D3D_FEATURE_LEVEL_11_0,
        D3D_FEATURE_LEVEL_10_1,
        D3D_FEATURE_LEVEL_10_0
    };
    D3D_FEATURE_LEVEL fl_out = D3D_FEATURE_LEVEL_11_0;
    ID3D11Device* device = NULL;
    ID3D11DeviceContext* ctx = NULL;

    hr = D3D11CreateDevice(
        (IDXGIAdapter*)target_adapter,
        D3D_DRIVER_TYPE_UNKNOWN,
        NULL,
        0,
        fl_in,
        4,
        D3D11_SDK_VERSION,
        &device,
        &fl_out,
        &ctx
    );
    IDXGIAdapter1_Release(target_adapter);

    if (FAILED(hr) || !device || !ctx) {
        IDXGIOutput_Release(target_output);
        if (ctx) ID3D11DeviceContext_Release(ctx);
        if (device) ID3D11Device_Release(device);
        return NULL;
    }

    IDXGIOutput1* output1 = NULL;
    hr = IDXGIOutput_QueryInterface(target_output, &SUNLINK_IID_IDXGIOutput1, (void**)&output1);
    IDXGIOutput_Release(target_output);
    if (FAILED(hr) || !output1) {
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }

    IDXGIOutputDuplication* dupl = NULL;
    hr = IDXGIOutput1_DuplicateOutput(output1, (IUnknown*)device, &dupl);
    IDXGIOutput1_Release(output1);
    if (FAILED(hr) || !dupl) {
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }

    DXGI_OUTDUPL_DESC dupl_desc;
    memset(&dupl_desc, 0, sizeof(dupl_desc));
    IDXGIOutputDuplication_GetDesc(dupl, &dupl_desc);
    int w = (int)dupl_desc.ModeDesc.Width;
    int h = (int)dupl_desc.ModeDesc.Height;
    if (w <= 0 || h <= 0) {
        w = target_desc.DesktopCoordinates.right - target_desc.DesktopCoordinates.left;
        h = target_desc.DesktopCoordinates.bottom - target_desc.DesktopCoordinates.top;
    }
    if (w <= 0 || h <= 0) {
        IDXGIOutputDuplication_Release(dupl);
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }

    D3D11_TEXTURE2D_DESC st_desc;
    memset(&st_desc, 0, sizeof(st_desc));
    st_desc.Width              = (UINT)w;
    st_desc.Height             = (UINT)h;
    st_desc.MipLevels          = 1;
    st_desc.ArraySize          = 1;
    st_desc.Format             = DXGI_FORMAT_B8G8R8A8_UNORM;
    st_desc.SampleDesc.Count   = 1;
    st_desc.SampleDesc.Quality = 0;
    st_desc.Usage              = D3D11_USAGE_STAGING;
    st_desc.BindFlags          = 0;
    st_desc.CPUAccessFlags     = D3D11_CPU_ACCESS_READ;
    st_desc.MiscFlags          = 0;

    ID3D11Texture2D* staging = NULL;
    hr = ID3D11Device_CreateTexture2D(device, &st_desc, NULL, &staging);
    if (FAILED(hr) || !staging) {
        IDXGIOutputDuplication_Release(dupl);
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }

    uint8_t* buf = (uint8_t*)malloc((size_t)w * (size_t)h * 4);
    if (!buf) {
        ID3D11Texture2D_Release(staging);
        IDXGIOutputDuplication_Release(dupl);
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }

    DXGICapturer* c = (DXGICapturer*)calloc(1, sizeof(DXGICapturer));
    if (!c) {
        free(buf);
        ID3D11Texture2D_Release(staging);
        IDXGIOutputDuplication_Release(dupl);
        ID3D11DeviceContext_Release(ctx);
        ID3D11Device_Release(device);
        return NULL;
    }
    c->device  = device;
    c->ctx     = ctx;
    c->dupl    = dupl;
    c->staging = staging;
    c->buf     = buf;
    c->width   = w;
    c->height  = h;
    c->has_frame = 0;

    if (out_w) *out_w = w;
    if (out_h) *out_h = h;
    return c;
}

// Captures the next GPU compositor frame (including Win11 24H2 LockApp & LogonUI Password Screen!).
// Returns:
//   1  = fresh frame available in *out_ptr
//   0  = timeout / no screen change (if has_frame, *out_ptr still points to last valid frame)
//  -2  = DXGI_ERROR_ACCESS_LOST / desktop switched (caller must close & re-open on fresh OS thread!)
//  -1  = other error
int dxgi_capture(void* handle, int timeout_ms, uint8_t** out_ptr, int* out_w, int* out_h) {
    if (!handle) return -1;
    DXGICapturer* c = (DXGICapturer*)handle;
    if (out_w) *out_w = c->width;
    if (out_h) *out_h = c->height;
    if (out_ptr) *out_ptr = c->has_frame ? c->buf : NULL;

    DXGI_OUTDUPL_FRAME_INFO info;
    memset(&info, 0, sizeof(info));
    IDXGIResource* res = NULL;

    HRESULT hr = IDXGIOutputDuplication_AcquireNextFrame(c->dupl, (UINT)timeout_ms, &info, &res);
    if (hr == DXGI_ERROR_WAIT_TIMEOUT) {
        return 0;
    }
    if (hr == DXGI_ERROR_ACCESS_LOST || hr == E_ACCESSDENIED || FAILED(hr) || !res) {
        if (res) IDXGIResource_Release(res);
        return -2;
    }

    ID3D11Texture2D* tex = NULL;
    hr = IDXGIResource_QueryInterface(res, &SUNLINK_IID_ID3D11Texture2D, (void**)&tex);
    IDXGIResource_Release(res);
    if (FAILED(hr) || !tex) {
        IDXGIOutputDuplication_ReleaseFrame(c->dupl);
        return -1;
    }

    D3D11_TEXTURE2D_DESC td;
    memset(&td, 0, sizeof(td));
    ID3D11Texture2D_GetDesc(tex, &td);
    if ((int)td.Width != c->width || (int)td.Height != c->height) {
        ID3D11Texture2D_Release(tex);
        IDXGIOutputDuplication_ReleaseFrame(c->dupl);
        return -2; // Resolution changed -> trigger clean reopen
    }

    ID3D11DeviceContext_CopyResource(c->ctx, (ID3D11Resource*)c->staging, (ID3D11Resource*)tex);
    ID3D11Texture2D_Release(tex);

    D3D11_MAPPED_SUBRESOURCE mapped;
    memset(&mapped, 0, sizeof(mapped));
    hr = ID3D11DeviceContext_Map(c->ctx, (ID3D11Resource*)c->staging, 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr) || !mapped.pData) {
        IDXGIOutputDuplication_ReleaseFrame(c->dupl);
        return -1;
    }

    int row_bytes = c->width * 4;
    if ((int)mapped.RowPitch == row_bytes) {
        memcpy(c->buf, mapped.pData, (size_t)row_bytes * (size_t)c->height);
    } else {
        const uint8_t* src = (const uint8_t*)mapped.pData;
        uint8_t* dst = c->buf;
        for (int y = 0; y < c->height; y++) {
            memcpy(dst, src, (size_t)row_bytes);
            src += mapped.RowPitch;
            dst += row_bytes;
        }
    }

    ID3D11DeviceContext_Unmap(c->ctx, (ID3D11Resource*)c->staging, 0);
    IDXGIOutputDuplication_ReleaseFrame(c->dupl);

    c->has_frame = 1;
    if (out_ptr) *out_ptr = c->buf;
    return 1;
}
