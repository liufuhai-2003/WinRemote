import ctypes
import time
from ctypes import wintypes
from typing import Dict, List

import win32api
import win32con

from .screen import get_monitor_rect

user32 = ctypes.windll.user32

# Input type constants
INPUT_MOUSE = 0
INPUT_KEYBOARD = 1

# Mouse event flags
MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000
MOUSEEVENTF_VIRTUALDESK = 0x4000
MOUSEEVENTF_ABSOLUTE = 0x8000

# Keyboard event flags
KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.POINTER(wintypes.ULONG)),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.POINTER(wintypes.ULONG)),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("mi", MOUSEINPUT),
        ("ki", KEYBDINPUT),
        ("hi", HARDWAREINPUT),
    ]


class INPUT(ctypes.Structure):
    _anonymous_ = ("u",)
    _fields_ = [
        ("type", wintypes.DWORD),
        ("u", _INPUT_UNION),
    ]


_last_err_log = 0.0


def _send_inputs(inputs: List[INPUT]) -> int:
    global _last_err_log
    if not inputs:
        return 0
    arr = (INPUT * len(inputs))(*inputs)
    sent = user32.SendInput(len(inputs), ctypes.byref(arr), ctypes.sizeof(INPUT))
    if sent == 0:
        now = time.monotonic()
        if now - _last_err_log > 2.0:
            _last_err_log = now
            err = ctypes.GetLastError()
            print(f"[input] SendInput returned 0 (GetLastError={err})", flush=True)
    return int(sent)


def _norm_to_virtual_desktop(nx: float, ny: float, monitor_id: int = 0) -> tuple[int, int]:
    """Map normalized (0..1, 0..1) on the chosen monitor to Windows absolute virtual coords (0..65535)."""
    left, top, width, height = get_monitor_rect(monitor_id)
    nx = max(0.0, min(1.0, float(nx)))
    ny = max(0.0, min(1.0, float(ny)))
    px = left + nx * (width - 1)
    py = top + ny * (height - 1)

    vx = win32api.GetSystemMetrics(win32con.SM_XVIRTUALSCREEN)
    vy = win32api.GetSystemMetrics(win32con.SM_YVIRTUALSCREEN)
    vw = max(1, win32api.GetSystemMetrics(win32con.SM_CXVIRTUALSCREEN))
    vh = max(1, win32api.GetSystemMetrics(win32con.SM_CYVIRTUALSCREEN))

    abs_x = int(((px - vx) * 65535.0) / max(1, vw - 1))
    abs_y = int(((py - vy) * 65535.0) / max(1, vh - 1))
    return max(0, min(65535, abs_x)), max(0, min(65535, abs_y))


def move_mouse_abs(nx: float, ny: float, monitor_id: int = 0) -> None:
    left, top, width, height = get_monitor_rect(monitor_id)
    nx = max(0.0, min(1.0, float(nx)))
    ny = max(0.0, min(1.0, float(ny)))
    px = int(round(left + nx * max(1, width - 1)))
    py = int(round(top + ny * max(1, height - 1)))

    # SetCursorPos gives exact multi-monitor pixel placement without virtual-desktop drift
    try:
        user32.SetCursorPos(px, py)
    except Exception:
        pass

    abs_x, abs_y = _norm_to_virtual_desktop(nx, ny, monitor_id)
    inp = INPUT(
        type=INPUT_MOUSE,
        mi=MOUSEINPUT(
            dx=abs_x,
            dy=abs_y,
            mouseData=0,
            dwFlags=MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
            time=0,
            dwExtraInfo=None,
        ),
    )
    _send_inputs([inp])


def move_mouse_rel(dx: int, dy: int) -> None:
    inp = INPUT(
        type=INPUT_MOUSE,
        mi=MOUSEINPUT(
            dx=int(dx),
            dy=int(dy),
            mouseData=0,
            dwFlags=MOUSEEVENTF_MOVE,
            time=0,
            dwExtraInfo=None,
        ),
    )
    _send_inputs([inp])


def mouse_button(button: str, action: str) -> None:
    """button: left | right | middle; action: down | up | click | dblclick"""
    flags_map = {
        "left": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
        "right": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        "middle": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
    }
    down_flag, up_flag = flags_map.get(button, flags_map["left"])

    def _make(flag: int) -> INPUT:
        return INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=flag, time=0, dwExtraInfo=None),
        )

    if action == "down":
        _send_inputs([_make(down_flag)])
    elif action == "up":
        _send_inputs([_make(up_flag)])
    elif action == "click":
        _send_inputs([_make(down_flag), _make(up_flag)])
    elif action == "dblclick":
        _send_inputs([_make(down_flag), _make(up_flag)])
        time.sleep(0.05)
        _send_inputs([_make(down_flag), _make(up_flag)])


def mouse_wheel(delta_y: int = 0, delta_x: int = 0) -> None:
    inputs: List[INPUT] = []
    if delta_y:
        inputs.append(
            INPUT(
                type=INPUT_MOUSE,
                mi=MOUSEINPUT(
                    dx=0,
                    dy=0,
                    mouseData=ctypes.c_uint32(int(delta_y)).value,
                    dwFlags=MOUSEEVENTF_WHEEL,
                    time=0,
                    dwExtraInfo=None,
                ),
            )
        )
    if delta_x:
        inputs.append(
            INPUT(
                type=INPUT_MOUSE,
                mi=MOUSEINPUT(
                    dx=0,
                    dy=0,
                    mouseData=ctypes.c_uint32(int(delta_x)).value,
                    dwFlags=MOUSEEVENTF_HWHEEL,
                    time=0,
                    dwExtraInfo=None,
                ),
            )
        )
    _send_inputs(inputs)


# Virtual key map for web KeyboardEvent.key & special hotkey names
VK_MAP: Dict[str, int] = {
    "backspace": 0x08,
    "tab": 0x09,
    "enter": 0x0D,
    "return": 0x0D,
    "shift": 0x10,
    "control": 0x11,
    "ctrl": 0x11,
    "alt": 0x12,
    "pause": 0x13,
    "capslock": 0x14,
    "escape": 0x1B,
    "esc": 0x1B,
    "space": 0x20,
    " ": 0x20,
    "pageup": 0x21,
    "pagedown": 0x22,
    "end": 0x23,
    "home": 0x24,
    "arrowleft": 0x25,
    "left": 0x25,
    "arrowup": 0x26,
    "up": 0x26,
    "arrowright": 0x27,
    "right": 0x27,
    "arrowdown": 0x28,
    "down": 0x28,
    "printscreen": 0x2C,
    "insert": 0x2D,
    "delete": 0x2E,
    "del": 0x2E,
    "meta": 0x5B,
    "win": 0x5B,
    "lwin": 0x5B,
    "contextmenu": 0x5D,
    "f1": 0x70,
    "f2": 0x71,
    "f3": 0x72,
    "f4": 0x73,
    "f5": 0x74,
    "f6": 0x75,
    "f7": 0x76,
    "f8": 0x77,
    "f9": 0x78,
    "f10": 0x79,
    "f11": 0x7A,
    "f12": 0x7B,
}

EXTENDED_VKS = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x5C}


def _resolve_vk(key: str) -> int:
    low = key.lower()
    if low in VK_MAP:
        return VK_MAP[low]
    if len(key) == 1:
        ch = key.upper()
        if "A" <= ch <= "Z" or "0" <= ch <= "9":
            return ord(ch)
        res = user32.VkKeyScanW(ord(key))
        if res != -1:
            return res & 0xFF
    return 0


def _vk_input(vk: int, is_up: bool = False) -> INPUT:
    flags = 0
    if vk in EXTENDED_VKS:
        flags |= KEYEVENTF_EXTENDEDKEY
    if is_up:
        flags |= KEYEVENTF_KEYUP
    scan = user32.MapVirtualKeyW(vk, 0) & 0xFF
    return INPUT(
        type=INPUT_KEYBOARD,
        ki=KEYBDINPUT(wVk=vk, wScan=scan, dwFlags=flags, time=0, dwExtraInfo=None),
    )


def send_key(key: str, action: str = "press") -> None:
    """action: down | up | press"""
    vk = _resolve_vk(key)
    if not vk:
        if len(key) == 1 and action in ("press", "down"):
            send_unicode_text(key)
        return
    if action == "down":
        _send_inputs([_vk_input(vk, False)])
    elif action == "up":
        _send_inputs([_vk_input(vk, True)])
    else:
        _send_inputs([_vk_input(vk, False)])
        time.sleep(0.02)
        _send_inputs([_vk_input(vk, True)])


def send_hotkey(keys: List[str]) -> None:
    """Press a hotkey combo like ['ctrl', 'c'] or ['alt', 'tab']."""
    vks = [_resolve_vk(k) for k in keys]
    vks = [v for v in vks if v]
    if not vks:
        return
    inputs = [_vk_input(v, False) for v in vks] + [_vk_input(v, True) for v in reversed(vks)]
    _send_inputs(inputs)


def release_all_inputs() -> None:
    """Release all common modifier keys and mouse buttons to prevent stuck-key lockups."""
    inputs: List[INPUT] = [
        _vk_input(0x10, True),  # Shift
        _vk_input(0xA0, True),  # LShift
        _vk_input(0xA1, True),  # RShift
        _vk_input(0x11, True),  # Ctrl
        _vk_input(0xA2, True),  # LCtrl
        _vk_input(0xA3, True),  # RCtrl
        _vk_input(0x12, True),  # Alt
        _vk_input(0xA4, True),  # LAlt
        _vk_input(0xA5, True),  # RAlt
        _vk_input(0x5B, True),  # LWin
        _vk_input(0x5C, True),  # RWin
        INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=MOUSEEVENTF_LEFTUP, time=0, dwExtraInfo=None),
        ),
        INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=MOUSEEVENTF_RIGHTUP, time=0, dwExtraInfo=None),
        ),
        INPUT(
            type=INPUT_MOUSE,
            mi=MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=MOUSEEVENTF_MIDDLEUP, time=0, dwExtraInfo=None),
        ),
    ]
    _send_inputs(inputs)


def send_unicode_text(text: str) -> None:
    """Type arbitrary Unicode text (including Chinese/emoji) directly into the active Windows app."""
    if not text:
        return
    inputs: List[INPUT] = []
    for ch in text:
        if ch == "\n":
            inputs.append(_vk_input(0x0D, False))
            inputs.append(_vk_input(0x0D, True))
            continue
        if ch == "\t":
            inputs.append(_vk_input(0x09, False))
            inputs.append(_vk_input(0x09, True))
            continue
        code = ord(ch)
        # UTF-16 surrogate pair handling for non-BMP characters (e.g. emoji)
        if code > 0xFFFF:
            encoded = ch.encode("utf-16-le")
            units = [
                int.from_bytes(encoded[i : i + 2], "little")
                for i in range(0, len(encoded), 2)
            ]
        else:
            units = [code]
        for u in units:
            inputs.append(
                INPUT(
                    type=INPUT_KEYBOARD,
                    ki=KEYBDINPUT(
                        wVk=0,
                        wScan=u,
                        dwFlags=KEYEVENTF_UNICODE,
                        time=0,
                        dwExtraInfo=None,
                    ),
                )
            )
            inputs.append(
                INPUT(
                    type=INPUT_KEYBOARD,
                    ki=KEYBDINPUT(
                        wVk=0,
                        wScan=u,
                        dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                        time=0,
                        dwExtraInfo=None,
                    ),
                )
            )
    _send_inputs(inputs)
