package main

/*
#cgo CXXFLAGS: -fno-exceptions -fno-rtti
#cgo LDFLAGS: -lole32 -loleaut32 -lmfplat -lmfuuid -lpropsys
#include "media_win.h"
*/
import "C"
import (
	"encoding/binary"
	"fmt"
	"unsafe"
)

const (
	FrameTypeH264  = 0x04
	FrameTypeAudio = 0x05
)

type H264Encoder struct {
	ctx    *C.H264EncoderCtx
	width  int
	height int
	fps    int
	kbps   int
}

func NewH264Encoder(width, height, fps, kbps int) (*H264Encoder, error) {
	w := width &^ 1
	h := height &^ 1
	c := C.h264_create(C.int(w), C.int(h), C.int(fps), C.int(kbps*1000))
	if c == nil {
		return nil, fmt.Errorf("media foundation h264_create failed")
	}
	return &H264Encoder{ctx: c, width: w, height: h, fps: fps, kbps: kbps}, nil
}

func (e *H264Encoder) Close() {
	if e != nil && e.ctx != nil {
		C.h264_destroy(e.ctx)
		e.ctx = nil
	}
}

// EncodeBGRAScaled scales and encodes top-down BGRA directly in C++ into [0x04][isKey:u8][w:u16][h:u16][annex_b...]
func (e *H264Encoder) EncodeBGRAScaled(bgra []byte, srcW, srcH int, forceKey bool) ([]byte, error) {
	if e == nil || e.ctx == nil || len(bgra) < srcW*srcH*4 {
		return nil, fmt.Errorf("invalid h264 encoder state")
	}
	var outPtr *C.uint8_t
	var isKey C.int
	fk := C.int(0)
	if forceKey {
		fk = 1
	}
	n := C.h264_encode_bgra_scaled(
		e.ctx,
		(*C.uint8_t)(unsafe.Pointer(&bgra[0])),
		C.int(srcW),
		C.int(srcH),
		fk,
		&outPtr,
		&isKey,
	)
	if n < 0 {
		return nil, fmt.Errorf("h264_encode_bgra err=%d", int(n))
	}
	if n == 0 || outPtr == nil {
		return nil, nil
	}

	pkt := make([]byte, 6+int(n))
	pkt[0] = FrameTypeH264
	if isKey != 0 {
		pkt[1] = 1
	}
	binary.BigEndian.PutUint16(pkt[2:4], uint16(e.width))
	binary.BigEndian.PutUint16(pkt[4:6], uint16(e.height))
	copy(pkt[6:], unsafe.Slice((*byte)(unsafe.Pointer(outPtr)), int(n)))
	return pkt, nil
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
		buf: make([]byte, 4800), // up to 100ms of 24kHz mono PCM16
	}, nil
}

func (a *AudioCapturer) Close() {
	if a != nil && a.ctx != nil {
		C.audio_destroy(a.ctx)
		a.ctx = nil
	}
}

// ReadPacket returns [0x05][sampleRate:u16][channels:u8][pcm16...] or nil if no audio ready.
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
