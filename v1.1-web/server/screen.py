import ctypes
import io
import time
import zlib
from ctypes import wintypes
from typing import Any, Dict, List, Optional, Tuple

import win32api
import win32con
import win32gui
from PIL import Image, ImageDraw, ImageGrab

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32

# Explicit 64-bit safe argtypes/restypes for Win32 GDI handles
user32.GetDC.argtypes = [wintypes.HWND]
user32.GetDC.restype = wintypes.HDC
user32.ReleaseDC.argtypes = [wintypes.HWND, wintypes.HDC]
user32.ReleaseDC.restype = ctypes.c_int

gdi32.CreateCompatibleDC.argtypes = [wintypes.HDC]
gdi32.CreateCompatibleDC.restype = wintypes.HDC
gdi32.CreateCompatibleBitmap.argtypes = [wintypes.HDC, ctypes.c_int, ctypes.c_int]
gdi32.CreateCompatibleBitmap.restype = wintypes.HBITMAP
gdi32.SelectObject.argtypes = [wintypes.HDC, wintypes.HGDIOBJ]
gdi32.SelectObject.restype = wintypes.HGDIOBJ
gdi32.BitBlt.argtypes = [
    wintypes.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
    wintypes.HDC, ctypes.c_int, ctypes.c_int, wintypes.DWORD,
]
gdi32.BitBlt.restype = wintypes.BOOL
gdi32.GetDIBits.argtypes = [
    wintypes.HDC, wintypes.HBITMAP, wintypes.UINT, wintypes.UINT,
    ctypes.c_void_p, ctypes.c_void_p, wintypes.UINT,
]
gdi32.GetDIBits.restype = ctypes.c_int
gdi32.DeleteObject.argtypes = [wintypes.HGDIOBJ]
gdi32.DeleteObject.restype = wintypes.BOOL
gdi32.DeleteDC.argtypes = [wintypes.HDC]
gdi32.DeleteDC.restype = wintypes.BOOL

SRCCOPY = 0x00CC0020
DIB_RGB_COLORS = 0


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wintypes.DWORD),
        ("biWidth", wintypes.LONG),
        ("biHeight", wintypes.LONG),
        ("biPlanes", wintypes.WORD),
        ("biBitCount", wintypes.WORD),
        ("biCompression", wintypes.DWORD),
        ("biSizeImage", wintypes.DWORD),
        ("biXPelsPerMeter", wintypes.LONG),
        ("biYPelsPerMeter", wintypes.LONG),
        ("biClrUsed", wintypes.DWORD),
        ("biClrImportant", wintypes.DWORD),
    ]


class BITMAPINFO(ctypes.Structure):
    _fields_ = [
        ("bmiHeader", BITMAPINFOHEADER),
        ("bmiColors", wintypes.DWORD * 3),
    ]


_MONITORS_CACHE: Tuple[float, List[Dict[str, Any]]] = (0.0, [])


def list_monitors(force_refresh: bool = False) -> List[Dict[str, Any]]:
    """Return list of physical monitors plus an 'all' virtual desktop option (cached for 2s)."""
    global _MONITORS_CACHE
    now = time.monotonic()
    if not force_refresh and _MONITORS_CACHE[1] and (now - _MONITORS_CACHE[0] < 2.0):
        return _MONITORS_CACHE[1]

    monitors: List[Dict[str, Any]] = []
    try:
        raw = win32api.EnumDisplayMonitors()
        for idx, (hmon, _hdc, rect) in enumerate(raw):
            left, top, right, bottom = rect
            info = win32api.GetMonitorInfo(hmon)
            is_primary = bool(info.get("Flags", 0) & win32con.MONITORINFOF_PRIMARY)
            monitors.append(
                {
                    "id": idx,
                    "name": f"显示器 {idx + 1}" + (" (主屏)" if is_primary else ""),
                    "left": left,
                    "top": top,
                    "width": right - left,
                    "height": bottom - top,
                    "primary": is_primary,
                }
            )
    except Exception:
        w = win32api.GetSystemMetrics(win32con.SM_CXSCREEN)
        h = win32api.GetSystemMetrics(win32con.SM_CYSCREEN)
        monitors.append(
            {
                "id": 0,
                "name": "主显示器",
                "left": 0,
                "top": 0,
                "width": w,
                "height": h,
                "primary": True,
            }
        )

    if len(monitors) > 1:
        vx = win32api.GetSystemMetrics(win32con.SM_XVIRTUALSCREEN)
        vy = win32api.GetSystemMetrics(win32con.SM_YVIRTUALSCREEN)
        vw = win32api.GetSystemMetrics(win32con.SM_CXVIRTUALSCREEN)
        vh = win32api.GetSystemMetrics(win32con.SM_CYVIRTUALSCREEN)
        monitors.append(
            {
                "id": -1,
                "name": "全部显示器",
                "left": vx,
                "top": vy,
                "width": vw,
                "height": vh,
                "primary": False,
            }
        )

    _MONITORS_CACHE = (now, monitors)
    return monitors


def get_monitor_rect(monitor_id: int = 0) -> Tuple[int, int, int, int]:
    """Return (left, top, width, height) for the requested monitor_id."""
    monitors = list_monitors()
    for m in monitors:
        if m["id"] == monitor_id:
            return m["left"], m["top"], m["width"], m["height"]
    for m in monitors:
        if m["primary"]:
            return m["left"], m["top"], m["width"], m["height"]
    m = monitors[0]
    return m["left"], m["top"], m["width"], m["height"]


class ScreenCapturer:
    """
    Low-memory, thread-safe Win32 GDI screen capturer.
    Reuses pixel & JPEG buffers to minimize GC churn and skips encoding unchanged frames.
    """

    def __init__(self) -> None:
        self._raw_buf: Optional[ctypes.Array] = None
        self._buf_size: int = 0
        self._jpeg_buf = io.BytesIO()
        self._last_sig: Optional[Tuple[int, int, int, int, int, float, int]] = None
        self._last_sent_time: float = 0.0

    def reset(self) -> None:
        self._last_sig = None

    def release(self) -> None:
        """Free buffers immediately when no desktop client is connected."""
        self._raw_buf = None
        self._buf_size = 0
        self._jpeg_buf = io.BytesIO()
        self._last_sig = None

    def capture_jpeg(
        self,
        monitor_id: int = 0,
        scale: float = 0.75,
        quality: int = 65,
        draw_cursor: bool = True,
        force: bool = False,
    ) -> Optional[Tuple[bytes, int, int]]:
        """
        Capture screen as JPEG. Returns None if frame & cursor are unchanged since last send
        (unless `force=True` or keyframe interval elapsed), saving CPU, RAM, and bandwidth.
        """
        left, top, width, height = get_monitor_rect(monitor_id)
        scale = max(0.25, min(1.0, float(scale)))
        quality = max(20, min(95, int(quality)))

        needed = width * height * 4
        if self._raw_buf is None or self._buf_size != needed:
            self._raw_buf = ctypes.create_string_buffer(needed)
            self._buf_size = needed

        img: Optional[Image.Image] = None
        raw_hash = 0

        hdc_screen = user32.GetDC(0)
        hdc_mem = None
        hbm = None
        old_obj = None

        try:
            hdc_mem = gdi32.CreateCompatibleDC(hdc_screen)
            hbm = gdi32.CreateCompatibleBitmap(hdc_screen, width, height)
            old_obj = gdi32.SelectObject(hdc_mem, hbm)

            if gdi32.BitBlt(hdc_mem, 0, 0, width, height, hdc_screen, left, top, SRCCOPY):
                bmi = BITMAPINFO()
                bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
                bmi.bmiHeader.biWidth = width
                bmi.bmiHeader.biHeight = -height  # top-down DIB
                bmi.bmiHeader.biPlanes = 1
                bmi.bmiHeader.biBitCount = 32
                bmi.bmiHeader.biCompression = 0  # BI_RGB

                lines = gdi32.GetDIBits(
                    hdc_mem, hbm, 0, height, self._raw_buf, ctypes.byref(bmi), DIB_RGB_COLORS
                )
                if lines > 0:
                    # Fast C-level checksum on contiguous buffer (detects even 1-pixel changes)
                    raw_hash = zlib.adler32(self._raw_buf)
                    cx, cy = (0, 0)
                    if draw_cursor:
                        try:
                            cx, cy = win32gui.GetCursorPos()
                        except Exception:
                            pass
                    now = time.monotonic()
                    sig = (monitor_id, width, height, raw_hash, (cx << 16) ^ cy, scale, quality)
                    if not force and sig == self._last_sig and (now - self._last_sent_time < 3.0):
                        return None
                    self._last_sig = sig
                    self._last_sent_time = now
                    img = Image.frombuffer("RGB", (width, height), self._raw_buf, "raw", "BGRX", 0, 1)
        finally:
            if hdc_mem and old_obj:
                gdi32.SelectObject(hdc_mem, old_obj)
            if hbm:
                gdi32.DeleteObject(hbm)
            if hdc_mem:
                gdi32.DeleteDC(hdc_mem)
            if hdc_screen:
                user32.ReleaseDC(0, hdc_screen)

        if img is None:
            img = ImageGrab.grab(
                bbox=(left, top, left + width, top + height),
                all_screens=True,
            ).convert("RGB")
            self._last_sent_time = time.monotonic()

        try:
            if draw_cursor:
                try:
                    cx, cy = win32gui.GetCursorPos()
                    rx = cx - left
                    ry = cy - top
                    if 0 <= rx < width and 0 <= ry < height:
                        draw = ImageDraw.Draw(img)
                        arrow = [
                            (rx, ry),
                            (rx, ry + 19),
                            (rx + 5, ry + 15),
                            (rx + 9, ry + 22),
                            (rx + 12, ry + 20),
                            (rx + 8, ry + 13),
                            (rx + 14, ry + 13),
                        ]
                        draw.polygon(arrow, fill=(255, 255, 255), outline=(0, 0, 0))
                except Exception:
                    pass

            out_w, out_h = width, height
            if scale < 0.99:
                out_w = max(1, int(width * scale))
                out_h = max(1, int(height * scale))
                resized = img.resize((out_w, out_h), Image.Resampling.BILINEAR)
                img.close()
                img = resized

            self._jpeg_buf.seek(0)
            self._jpeg_buf.truncate(0)
            img.save(self._jpeg_buf, format="JPEG", quality=quality, optimize=False)
            return self._jpeg_buf.getvalue(), out_w, out_h
        finally:
            try:
                img.close()
            except Exception:
                pass


def capture_screen_jpeg(
    monitor_id: int = 0,
    scale: float = 0.75,
    quality: int = 65,
    draw_cursor: bool = True,
) -> Tuple[bytes, int, int]:
    """One-shot helper kept for compatibility."""
    cap = ScreenCapturer()
    try:
        res = cap.capture_jpeg(monitor_id, scale, quality, draw_cursor, force=True)
        assert res is not None
        return res
    finally:
        cap.release()
