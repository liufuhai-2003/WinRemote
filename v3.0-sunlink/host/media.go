package main

/*
#cgo CXXFLAGS: -O3 -fno-exceptions -fno-rtti -DTURBOJPEG_STATIC
#cgo LDFLAGS: -lx264 -lturbojpeg -lole32 -loleaut32 -lpropsys
#include "media_win.h"
*/
import "C"
import (
	"encoding/binary"
	"fmt"
	"sync"
	"unsafe"
)

const (
	FrameTypeH264      = 0x04
	FrameTypeAudio     = 0x05
	FrameTypeH264V2    = 0x06
	FrameTypeJpegFull2 = 0x07
	FrameTypeTilesV2   = 0x08
)

var codecMu sync.Mutex

func FastFrameHash(bgra []byte, w, h int) uint32 {
	if len(bgra) < w*h*4 || w <= 0 || h <= 0 {
		return 0
	}
	return uint32(C.sl_fast_frame_hash(
		(*C.uint8_t)(unsafe.Pointer(&bgra[0])),
		C.int(w),
		C.int(h),
		C.int(w*4),
	))
}

func ReleaseVideoCodecs() {
	codecMu.Lock()
	defer codecMu.Unlock()
	C.sl_release_video_codecs()
}

// EncodeH264V2 scales & encodes BGRA via static libx264 (0-frame-delay zerolatency)
// into [0x06][flags:u8][w:u16][h:u16][seq:u16][capTenthsMs:u16][encTenthsMs:u16][annex_b...] (12-byte header).
func EncodeH264V2(
	bgra []byte,
	srcW, srcH, dstW, dstH, fps, kbps int,
	forceKey bool,
	seq uint16,
	capTenthsMs uint16,
) (pkt []byte, encTenthsMs uint16, err error) {
	dstW &= ^1
	dstH &= ^1
	if len(bgra) < srcW*srcH*4 || dstW < 64 || dstH < 64 {
		return nil, 0, fmt.Errorf("invalid frame size")
	}
	codecMu.Lock()
	defer codecMu.Unlock()

	var outPtr *C.uint8_t
	var isKey C.int
	fk := C.int(0)
	if forceKey {
		fk = 1
	}
	tEnc := nowMicros()
	n := C.sl_encode_h264_frame(
		(*C.uint8_t)(unsafe.Pointer(&bgra[0])),
		C.int(srcW*4),
		C.int(srcW),
		C.int(srcH),
		C.int(dstW),
		C.int(dstH),
		C.int(fps),
		C.int(kbps),
		fk,
		&outPtr,
		&isKey,
	)
	encTenths := clampTenthsMs(nowMicros() - tEnc)
	if n < 0 {
		return nil, encTenths, fmt.Errorf("x264 encode err=%d", int(n))
	}
	if n == 0 || outPtr == nil {
		return nil, encTenths, nil
	}

	pkt = make([]byte, 12+int(n))
	pkt[0] = FrameTypeH264V2
	if isKey != 0 {
		pkt[1] = 1
	}
	binary.BigEndian.PutUint16(pkt[2:4], uint16(dstW))
	binary.BigEndian.PutUint16(pkt[4:6], uint16(dstH))
	binary.BigEndian.PutUint16(pkt[6:8], seq)
	binary.BigEndian.PutUint16(pkt[8:10], capTenthsMs)
	binary.BigEndian.PutUint16(pkt[10:12], encTenths)
	copy(pkt[12:], unsafe.Slice((*byte)(unsafe.Pointer(outPtr)), int(n)))
	return pkt, encTenths, nil
}

// EncodeTilesV2 scales, diffs 96x96 tiles, and encodes via SIMD libturbojpeg
// into [0x07][0][w:u16][h:u16][seq:u16][cap:u16][enc:u16][jpeg...] (full)
// or   [0x08][0][w:u16][h:u16][seq:u16][cap:u16][enc:u16][count:u16][tiles...] (dirty tiles).
func EncodeTilesV2(
	bgra []byte,
	srcW, srcH, dstW, dstH, quality int,
	forceFull bool,
	seq uint16,
	capTenthsMs uint16,
) (pkt []byte, encTenthsMs uint16, err error) {
	if len(bgra) < srcW*srcH*4 || dstW < 16 || dstH < 16 {
		return nil, 0, fmt.Errorf("invalid frame size")
	}
	codecMu.Lock()
	defer codecMu.Unlock()

	var outPtr *C.uint8_t
	ff := C.int(0)
	if forceFull {
		ff = 1
	}
	tEnc := nowMicros()
	n := C.sl_encode_tiles_frame(
		(*C.uint8_t)(unsafe.Pointer(&bgra[0])),
		C.int(srcW*4),
		C.int(srcW),
		C.int(srcH),
		C.int(dstW),
		C.int(dstH),
		C.int(quality),
		ff,
		&outPtr,
	)
	encTenths := clampTenthsMs(nowMicros() - tEnc)
	if n < 0 {
		return nil, encTenths, fmt.Errorf("turbojpeg encode err=%d", int(n))
	}
	if n == 0 || outPtr == nil {
		return nil, encTenths, nil
	}

	raw := unsafe.Slice((*byte)(unsafe.Pointer(outPtr)), int(n))
	isFull := raw[0] == 1
	body := raw[1:]
	pkt = make([]byte, 12+len(body))
	if isFull {
		pkt[0] = FrameTypeJpegFull2
	} else {
		pkt[0] = FrameTypeTilesV2
	}
	pkt[1] = 0
	binary.BigEndian.PutUint16(pkt[2:4], uint16(dstW))
	binary.BigEndian.PutUint16(pkt[4:6], uint16(dstH))
	binary.BigEndian.PutUint16(pkt[6:8], seq)
	binary.BigEndian.PutUint16(pkt[8:10], capTenthsMs)
	binary.BigEndian.PutUint16(pkt[10:12], encTenths)
	copy(pkt[12:], body)
	return pkt, encTenths, nil
}

type AudioCapturer struct {
	ctx *C.AudioCaptureCtx
	buf []byte
}

func NewAudioCapturer() (*AudioCapturer, error) {
	c := C.audio_create()
	if c == nil {
		return nil, fmt.Errorf("wasapi audio_create failed")
	}
	return &AudioCapturer{
		ctx: c,
		buf: make([]byte, 4800),
	}, nil
}

func (a *AudioCapturer) Close() {
	if a != nil && a.ctx != nil {
		C.audio_destroy(a.ctx)
		a.ctx = nil
	}
}

func (a *AudioCapturer) ReadPacket() []byte {
	if a == nil || a.ctx == nil {
		return nil
	}
	n := C.audio_read_pcm(a.ctx, (*C.uint8_t)(unsafe.Pointer(&a.buf[0])), C.int(len(a.buf)))
	if n <= 0 {
		return nil
	}
	pkt := make([]byte, 4+int(n))
	pkt[0] = FrameTypeAudio
	binary.BigEndian.PutUint16(pkt[1:3], 24000)
	pkt[3] = 1
	copy(pkt[4:], a.buf[:int(n)])
	return pkt
}
