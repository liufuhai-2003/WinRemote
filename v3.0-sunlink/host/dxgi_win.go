package main

/*
#cgo LDFLAGS: -ld3d11 -ldxgi
#include <stdint.h>

void* dxgi_open(int monitor_idx, int* out_w, int* out_h);
int   dxgi_capture(void* handle, int timeout_ms, uint8_t** out_ptr, int* out_w, int* out_h);
void  dxgi_close(void* handle);
*/
import "C"
import (
	"errors"
	"unsafe"
)

var (
	errDXGIAccessLost = errors.New("dxgi access lost")
	errDXGIUnchanged  = errors.New("dxgi frame unchanged")
)

// DXGICapturer wraps Windows native IDXGIOutputDuplication (D3D11 GPU compositor capture).
// Unlike GDI BitBlt (which returns black/frozen frames on Windows 11 24H2 LogonUI Password Screen),
// DXGI Desktop Duplication reads directly from DWM's final scanout buffer at ~2-5ms/frame!
type DXGICapturer struct {
	handle    unsafe.Pointer
	monitorID int
	width     int
	height    int
}

func OpenDXGICapturer(monitorID int) *DXGICapturer {
	if monitorID < 0 {
		// Virtual multi-monitor (-1) uses GDI fallback
		return nil
	}
	var w, h C.int
	hnd := C.dxgi_open(C.int(monitorID), &w, &h)
	if hnd == nil || w <= 0 || h <= 0 {
		if hnd != nil {
			C.dxgi_close(hnd)
		}
		return nil
	}
	return &DXGICapturer{
		handle:    hnd,
		monitorID: monitorID,
		width:     int(w),
		height:    int(h),
	}
}

func (d *DXGICapturer) Close() {
	if d != nil && d.handle != nil {
		C.dxgi_close(d.handle)
		d.handle = nil
	}
}

// Capture returns (bgra, width, height, hash, err).
// - err == nil: new frame (or cached last frame when forceFull is true)
// - err == errDXGIUnchanged: screen did not change during timeoutMs
// - err == errDXGIAccessLost: desktop switched (Default <-> Winlogon / LogonUI) -> caller must spawn fresh OS thread!
func (d *DXGICapturer) Capture(timeoutMs int, forceFull bool) ([]byte, int, int, uint32, error) {
	if d == nil || d.handle == nil {
		return nil, 0, 0, 0, errDXGIAccessLost
	}
	var ptr *C.uint8_t
	var w, h C.int
	rc := int(C.dxgi_capture(d.handle, C.int(timeoutMs), &ptr, &w, &h))
	if rc == -2 {
		return nil, 0, 0, 0, errDXGIAccessLost
	}
	if rc < 0 {
		return nil, 0, 0, 0, errors.New("dxgi capture failed")
	}
	if rc == 0 {
		if forceFull && ptr != nil && w > 0 && h > 0 {
			pix := unsafe.Slice((*byte)(unsafe.Pointer(ptr)), int(w)*int(h)*4)
			return pix, int(w), int(h), FastFrameHash(pix, int(w), int(h)), nil
		}
		return nil, int(w), int(h), 0, errDXGIUnchanged
	}
	if ptr == nil || w <= 0 || h <= 0 {
		return nil, 0, 0, 0, errDXGIUnchanged
	}
	pix := unsafe.Slice((*byte)(unsafe.Pointer(ptr)), int(w)*int(h)*4)
	return pix, int(w), int(h), FastFrameHash(pix, int(w), int(h)), nil
}
