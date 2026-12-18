package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"hash/adler32"
	"image"
	"image/jpeg"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

const (
	FrameTypeFull   = 0x01
	FrameTypeTiles  = 0x02
	FrameTypeCursor = 0x03
	TileSize        = 96

	SRCCOPY             = 0x00CC0020
	DIB_RGB_COLORS      = 0
	SM_CXSCREEN         = 0
	SM_CYSCREEN         = 1
	SM_XVIRTUALSCREEN   = 76
	SM_YVIRTUALSCREEN   = 77
	SM_CXVIRTUALSCREEN  = 78
	SM_CYVIRTUALSCREEN  = 79
	MONITORINFOF_PRIM   = 1
)

var (
	modGdi32              = syscall.NewLazyDLL("gdi32.dll")
	procGetDC             = modUser32.NewProc("GetDC")
	procReleaseDC         = modUser32.NewProc("ReleaseDC")
	procGetSystemMetrics  = modUser32.NewProc("GetSystemMetrics")
	procGetCursorPos      = modUser32.NewProc("GetCursorPos")
	procEnumDisplayMons   = modUser32.NewProc("EnumDisplayMonitors")
	procGetMonitorInfoW   = modUser32.NewProc("GetMonitorInfoW")
	procCreateCompatDC    = modGdi32.NewProc("CreateCompatibleDC")
	procCreateCompatBmp   = modGdi32.NewProc("CreateCompatibleBitmap")
	procCreateDIBSection  = modGdi32.NewProc("CreateDIBSection")
	procSelectObject      = modGdi32.NewProc("SelectObject")
	procBitBlt            = modGdi32.NewProc("BitBlt")
	procGetDIBits         = modGdi32.NewProc("GetDIBits")
	procDeleteObject      = modGdi32.NewProc("DeleteObject")
	procDeleteDC          = modGdi32.NewProc("DeleteDC")
)

type winRect struct {
	Left, Top, Right, Bottom int32
}

type winPoint struct {
	X, Y int32
}

type monitorInfo struct {
	cbSize    uint32
	rcMonitor winRect
	rcWork    winRect
	dwFlags   uint32
}

type bitmapInfoHeader struct {
	biSize          uint32
	biWidth         int32
	biHeight        int32
	biPlanes        uint16
	biBitCount      uint16
	biCompression   uint32
	biSizeImage     uint32
	biXPelsPerMeter int32
	biYPelsPerMeter int32
	biClrUsed       uint32
	biClrImportant  uint32
}

type bitmapInfo struct {
	bmiHeader bitmapInfoHeader
	bmiColors [3]uint32
}

type MonitorDesc struct {
	ID      int    `json:"id"`
	Name    string `json:"name"`
	Left    int    `json:"left"`
	Top     int    `json:"top"`
	Width   int    `json:"width"`
	Height  int    `json:"height"`
	Primary bool   `json:"primary"`
}

var (
	monCacheMu   sync.Mutex
	monCacheAt   time.Time
	monCacheList []MonitorDesc
)

func getSystemMetric(idx int) int {
	r, _, _ := procGetSystemMetrics.Call(uintptr(idx))
	return int(int32(r))
}

func ListMonitors(forceRefresh bool) []MonitorDesc {
	monCacheMu.Lock()
	defer monCacheMu.Unlock()

	if !forceRefresh && len(monCacheList) > 0 && time.Since(monCacheAt) < 2*time.Second {
		cp := make([]MonitorDesc, len(monCacheList))
		copy(cp, monCacheList)
		return cp
	}

	var mons []MonitorDesc
	cb := syscall.NewCallback(func(hMon uintptr, hdc uintptr, lprc *winRect, dwData uintptr) uintptr {
		var mi monitorInfo
		mi.cbSize = uint32(unsafe.Sizeof(mi))
		r, _, _ := procGetMonitorInfoW.Call(hMon, uintptr(unsafe.Pointer(&mi)))
		if r != 0 {
			idx := len(mons)
			isPrim := (mi.dwFlags & MONITORINFOF_PRIM) != 0
			name := fmt.Sprintf("显示器 %d", idx+1)
			if isPrim {
				name += " (主屏)"
			}
			mons = append(mons, MonitorDesc{
				ID:      idx,
				Name:    name,
				Left:    int(mi.rcMonitor.Left),
				Top:     int(mi.rcMonitor.Top),
				Width:   int(mi.rcMonitor.Right - mi.rcMonitor.Left),
				Height:  int(mi.rcMonitor.Bottom - mi.rcMonitor.Top),
				Primary: isPrim,
			})
		}
		return 1
	})
	_, _, _ = procEnumDisplayMons.Call(0, 0, cb, 0)

	if len(mons) == 0 {
		mons = append(mons, MonitorDesc{
			ID:      0,
			Name:    "主显示器",
			Left:    0,
			Top:     0,
			Width:   getSystemMetric(SM_CXSCREEN),
			Height:  getSystemMetric(SM_CYSCREEN),
			Primary: true,
		})
	} else if len(mons) > 1 {
		mons = append(mons, MonitorDesc{
			ID:      -1,
			Name:    "全部显示器",
			Left:    getSystemMetric(SM_XVIRTUALSCREEN),
			Top:     getSystemMetric(SM_YVIRTUALSCREEN),
			Width:   getSystemMetric(SM_CXVIRTUALSCREEN),
			Height:  getSystemMetric(SM_CYVIRTUALSCREEN),
			Primary: false,
		})
	}

	monCacheList = mons
	monCacheAt = time.Now()
	cp := make([]MonitorDesc, len(mons))
	copy(cp, mons)
	return cp
}

func GetMonitorRect(monitorID int) (left, top, width, height int) {
	mons := ListMonitors(false)
	for _, m := range mons {
		if m.ID == monitorID {
			return m.Left, m.Top, m.Width, m.Height
		}
	}
	for _, m := range mons {
		if m.Primary {
			return m.Left, m.Top, m.Width, m.Height
		}
	}
	m := mons[0]
	return m.Left, m.Top, m.Width, m.Height
}

// ScreenCapturer reuses persistent CreateDIBSection memory (eliminates per-frame 16MB bitmap alloc & GetDIBits copy!).
type ScreenCapturer struct {
	rawBGRA    []byte
	scaledBGRA []byte
	scaledImg  *image.RGBA
	tileHashes []uint32
	lastCols   int
	lastRows   int
	lastW      int
	lastH      int
	lastMon    int
	outBuf     bytes.Buffer
	tileBuf    bytes.Buffer

	// Persistent GDI DIBSection resources (allocated once per monitor size, freed on Release or desktop switch)
	hdcMem          uintptr
	hDib            uintptr
	oldBmp          uintptr
	dibPtr          unsafe.Pointer
	dibW            int
	dibH            int
	lastDesktopName string
}

func NewScreenCapturer() *ScreenCapturer {
	return &ScreenCapturer{}
}

func (s *ScreenCapturer) Reset() {
	s.tileHashes = nil
}

func (s *ScreenCapturer) releaseDIB() {
	if s.hdcMem != 0 && s.oldBmp != 0 {
		procSelectObject.Call(s.hdcMem, s.oldBmp)
		s.oldBmp = 0
	}
	if s.hDib != 0 {
		procDeleteObject.Call(s.hDib)
		s.hDib = 0
	}
	if s.hdcMem != 0 {
		procDeleteDC.Call(s.hdcMem)
		s.hdcMem = 0
	}
	s.dibPtr = nil
	s.dibW = 0
	s.dibH = 0
}

func (s *ScreenCapturer) Release() {
	s.releaseDIB()
	s.rawBGRA = nil
	s.scaledBGRA = nil
	s.scaledImg = nil
	s.tileHashes = nil
	s.outBuf.Reset()
	s.tileBuf.Reset()
}

// CaptureRawBGRA captures monitor directly into persistent CreateDIBSection memory (zero per-frame alloc / GetDIBits copy!),
// and cleanly switches desktops (Default <-> Winlogon) on the caller's pinned OS thread.
func (s *ScreenCapturer) CaptureRawBGRA(monitorID int) ([]byte, int, int, uint32, bool, error) {
	switched := false
	if isServiceAgent {
		switched = syncCaptureDesktopIfChanged(&s.lastDesktopName, s.releaseDIB)
	}
	left, top, width, height := GetMonitorRect(monitorID)
	if width <= 0 || height <= 0 {
		return nil, 0, 0, 0, switched, fmt.Errorf("invalid monitor size")
	}

	hdcScreen, _, _ := procGetDC.Call(0)
	if hdcScreen == 0 {
		s.releaseDIB()
		return nil, 0, 0, 0, switched, fmt.Errorf("GetDC failed")
	}
	defer procReleaseDC.Call(0, hdcScreen)

	if s.hdcMem == 0 || s.hDib == 0 || s.dibPtr == nil || s.dibW != width || s.dibH != height {
		s.releaseDIB()
		hdcMem, _, _ := procCreateCompatDC.Call(hdcScreen)
		if hdcMem == 0 {
			return nil, 0, 0, 0, switched, fmt.Errorf("CreateCompatibleDC failed")
		}
		var bi bitmapInfo
		bi.bmiHeader.biSize = uint32(unsafe.Sizeof(bi.bmiHeader))
		bi.bmiHeader.biWidth = int32(width)
		bi.bmiHeader.biHeight = -int32(height) // top-down BGRA
		bi.bmiHeader.biPlanes = 1
		bi.bmiHeader.biBitCount = 32
		bi.bmiHeader.biCompression = 0

		var bits unsafe.Pointer
		hDib, _, _ := procCreateDIBSection.Call(
			hdcMem,
			uintptr(unsafe.Pointer(&bi)),
			DIB_RGB_COLORS,
			uintptr(unsafe.Pointer(&bits)),
			0, 0,
		)
		if hDib == 0 || bits == nil {
			procDeleteDC.Call(hdcMem)
			return nil, 0, 0, 0, switched, fmt.Errorf("CreateDIBSection failed")
		}
		oldBmp, _, _ := procSelectObject.Call(hdcMem, hDib)
		s.hdcMem = hdcMem
		s.hDib = hDib
		s.oldBmp = oldBmp
		s.dibPtr = bits
		s.dibW = width
		s.dibH = height
	}

	ok, _, _ := procBitBlt.Call(
		s.hdcMem, 0, 0, uintptr(width), uintptr(height),
		hdcScreen, uintptr(int32(left)), uintptr(int32(top)), SRCCOPY,
	)
	if ok == 0 {
		s.releaseDIB()
		s.lastDesktopName = ""
		return nil, 0, 0, 0, switched, fmt.Errorf("BitBlt failed")
	}

	pix := unsafe.Slice((*byte)(s.dibPtr), width*height*4)
	return pix, width, height, FastFrameHash(pix, width, height), switched, nil
}

// CaptureDelta captures the screen and returns either:
// - nil if nothing changed
// - Full JPEG frame [0x01][w:u16][h:u16][jpeg]
// - Dirty tile packet [0x02][w:u16][h:u16][count:u16]([x:u16][y:u16][tw:u16][th:u16][len:u32][jpeg]...)
func (s *ScreenCapturer) CaptureDelta(monitorID int, scale float64, quality int, forceFull bool) ([]byte, error) {
	left, top, width, height := GetMonitorRect(monitorID)
	if width <= 0 || height <= 0 {
		return nil, fmt.Errorf("invalid monitor size")
	}
	if scale < 0.25 {
		scale = 0.25
	} else if scale > 1.0 {
		scale = 1.0
	}
	if quality < 25 {
		quality = 25
	} else if quality > 92 {
		quality = 92
	}

	needed := width * height * 4
	if len(s.rawBGRA) != needed {
		s.rawBGRA = make([]byte, needed)
	}

	hdcScreen, _, _ := procGetDC.Call(0)
	if hdcScreen == 0 {
		return nil, fmt.Errorf("GetDC failed")
	}
	defer procReleaseDC.Call(0, hdcScreen)

	hdcMem, _, _ := procCreateCompatDC.Call(hdcScreen)
	if hdcMem == 0 {
		return nil, fmt.Errorf("CreateCompatibleDC failed")
	}
	defer procDeleteDC.Call(hdcMem)

	hbm, _, _ := procCreateCompatBmp.Call(hdcScreen, uintptr(width), uintptr(height))
	if hbm == 0 {
		return nil, fmt.Errorf("CreateCompatibleBitmap failed")
	}
	defer procDeleteObject.Call(hbm)

	oldObj, _, _ := procSelectObject.Call(hdcMem, hbm)
	defer procSelectObject.Call(hdcMem, oldObj)

	ok, _, _ := procBitBlt.Call(
		hdcMem, 0, 0, uintptr(width), uintptr(height),
		hdcScreen, uintptr(int32(left)), uintptr(int32(top)), SRCCOPY,
	)
	if ok == 0 {
		return nil, fmt.Errorf("BitBlt failed")
	}

	var bi bitmapInfo
	bi.bmiHeader.biSize = uint32(unsafe.Sizeof(bi.bmiHeader))
	bi.bmiHeader.biWidth = int32(width)
	bi.bmiHeader.biHeight = -int32(height) // top-down
	bi.bmiHeader.biPlanes = 1
	bi.bmiHeader.biBitCount = 32
	bi.bmiHeader.biCompression = 0

	lines, _, _ := procGetDIBits.Call(
		hdcMem, hbm, 0, uintptr(height),
		uintptr(unsafe.Pointer(&s.rawBGRA[0])),
		uintptr(unsafe.Pointer(&bi)),
		DIB_RGB_COLORS,
	)
	if lines == 0 {
		return nil, fmt.Errorf("GetDIBits failed")
	}

	outW := int(float64(width) * scale)
	outH := int(float64(height) * scale)
	if outW < 1 {
		outW = 1
	}
	if outH < 1 {
		outH = 1
	}

	if s.scaledImg == nil || s.scaledImg.Bounds().Dx() != outW || s.scaledImg.Bounds().Dy() != outH {
		s.scaledImg = image.NewRGBA(image.Rect(0, 0, outW, outH))
		s.tileHashes = nil
	}

	// Convert BGRA -> scaled RGBA in-place (reusing scaledImg.Pix)
	dst := s.scaledImg.Pix
	if outW == width && outH == height {
		for i := 0; i < len(dst); i += 4 {
			dst[i] = s.rawBGRA[i+2]
			dst[i+1] = s.rawBGRA[i+1]
			dst[i+2] = s.rawBGRA[i]
			dst[i+3] = 255
		}
	} else {
		for y := 0; y < outH; y++ {
			sy := (y * height) / outH
			srcRow := sy * width * 4
			dstRow := y * outW * 4
			for x := 0; x < outW; x++ {
				sx := (x * width) / outW
				si := srcRow + sx*4
				di := dstRow + x*4
				dst[di] = s.rawBGRA[si+2]
				dst[di+1] = s.rawBGRA[si+1]
				dst[di+2] = s.rawBGRA[si]
				dst[di+3] = 255
			}
		}
	}

	cols := (outW + TileSize - 1) / TileSize
	rows := (outH + TileSize - 1) / TileSize
	totalTiles := cols * rows

	if forceFull || s.tileHashes == nil || s.lastCols != cols || s.lastRows != rows ||
		s.lastW != outW || s.lastH != outH || s.lastMon != monitorID {
		s.tileHashes = make([]uint32, totalTiles)
		s.lastCols, s.lastRows = cols, rows
		s.lastW, s.lastH, s.lastMon = outW, outH, monitorID
		for ty := 0; ty < rows; ty++ {
			for tx := 0; tx < cols; tx++ {
				s.tileHashes[ty*cols+tx] = hashTile(s.scaledImg, tx*TileSize, ty*TileSize, outW, outH)
			}
		}
		return s.encodeFullFrame(outW, outH, quality)
	}

	type dirtyTile struct {
		x, y, w, h int
	}
	var dirty []dirtyTile
	for ty := 0; ty < rows; ty++ {
		y0 := ty * TileSize
		th := TileSize
		if y0+th > outH {
			th = outH - y0
		}
		for tx := 0; tx < cols; tx++ {
			x0 := tx * TileSize
			tw := TileSize
			if x0+tw > outW {
				tw = outW - x0
			}
			idx := ty*cols + tx
			h := hashTile(s.scaledImg, x0, y0, outW, outH)
			if h != s.tileHashes[idx] {
				s.tileHashes[idx] = h
				dirty = append(dirty, dirtyTile{x: x0, y: y0, w: tw, h: th})
			}
		}
	}

	if len(dirty) == 0 {
		return nil, nil
	}

	// If more than 45% of screen changed, a single full JPEG is smaller & faster
	if len(dirty)*100 > totalTiles*45 {
		return s.encodeFullFrame(outW, outH, quality)
	}

	// Encode dirty tiles packet
	s.outBuf.Reset()
	var hdr [7]byte
	hdr[0] = FrameTypeTiles
	binary.BigEndian.PutUint16(hdr[1:3], uint16(outW))
	binary.BigEndian.PutUint16(hdr[3:5], uint16(outH))
	binary.BigEndian.PutUint16(hdr[5:7], uint16(len(dirty)))
	s.outBuf.Write(hdr[:])

	var thdr [12]byte
	opts := &jpeg.Options{Quality: quality}
	for _, t := range dirty {
		sub := s.scaledImg.SubImage(image.Rect(t.x, t.y, t.x+t.w, t.y+t.h))
		s.tileBuf.Reset()
		if err := jpeg.Encode(&s.tileBuf, sub, opts); err != nil {
			continue
		}
		tb := s.tileBuf.Bytes()
		binary.BigEndian.PutUint16(thdr[0:2], uint16(t.x))
		binary.BigEndian.PutUint16(thdr[2:4], uint16(t.y))
		binary.BigEndian.PutUint16(thdr[4:6], uint16(t.w))
		binary.BigEndian.PutUint16(thdr[6:8], uint16(t.h))
		binary.BigEndian.PutUint32(thdr[8:12], uint32(len(tb)))
		s.outBuf.Write(thdr[:])
		s.outBuf.Write(tb)
	}

	out := make([]byte, s.outBuf.Len())
	copy(out, s.outBuf.Bytes())
	return out, nil
}

func (s *ScreenCapturer) encodeFullFrame(w, h, quality int) ([]byte, error) {
	s.outBuf.Reset()
	var hdr [5]byte
	hdr[0] = FrameTypeFull
	binary.BigEndian.PutUint16(hdr[1:3], uint16(w))
	binary.BigEndian.PutUint16(hdr[3:5], uint16(h))
	s.outBuf.Write(hdr[:])

	if err := jpeg.Encode(&s.outBuf, s.scaledImg, &jpeg.Options{Quality: quality}); err != nil {
		return nil, err
	}
	out := make([]byte, s.outBuf.Len())
	copy(out, s.outBuf.Bytes())
	return out, nil
}

func hashTile(img *image.RGBA, x0, y0, maxW, maxH int) uint32 {
	x1 := x0 + TileSize
	if x1 > maxW {
		x1 = maxW
	}
	y1 := y0 + TileSize
	if y1 > maxH {
		y1 = maxH
	}
	h := adler32.New()
	stride := img.Stride
	rowBytes := (x1 - x0) * 4
	for y := y0; y < y1; y += 2 { // Sample every 2nd row for ultra-fast diffing
		off := y*stride + x0*4
		_, _ = h.Write(img.Pix[off : off+rowBytes])
	}
	return h.Sum32()
}

// CaptureCursorPacket returns a 5-byte cursor position packet [0x03][nx_u16][ny_u16] (0..65535)
// if the cursor moved since lastX/lastY, or nil if unchanged.
func CaptureCursorPacket(monitorID int, lastX, lastY *int32) []byte {
	var pt winPoint
	if r, _, _ := procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt))); r == 0 {
		return nil
	}
	if pt.X == *lastX && pt.Y == *lastY {
		return nil
	}
	*lastX = pt.X
	*lastY = pt.Y

	left, top, width, height := GetMonitorRect(monitorID)
	if width <= 1 || height <= 1 {
		return nil
	}
	rx := int(pt.X) - left
	ry := int(pt.Y) - top
	if rx < 0 {
		rx = 0
	} else if rx >= width {
		rx = width - 1
	}
	if ry < 0 {
		ry = 0
	} else if ry >= height {
		ry = height - 1
	}
	ux := uint16((rx * 65535) / (width - 1))
	uy := uint16((ry * 65535) / (height - 1))
	var pkt [5]byte
	pkt[0] = FrameTypeCursor
	binary.BigEndian.PutUint16(pkt[1:3], ux)
	binary.BigEndian.PutUint16(pkt[3:5], uy)
	return pkt[:]
}
