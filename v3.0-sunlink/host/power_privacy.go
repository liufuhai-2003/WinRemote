package main

import (
	"os/exec"
	"runtime"
	"sync"
	"syscall"
	"unsafe"
)

const (
	WS_POPUP            = 0x80000000
	WS_VISIBLE          = 0x10000000
	WS_EX_TOPMOST       = 0x00000008
	WS_EX_TRANSPARENT   = 0x00000020
	WS_EX_TOOLWINDOW    = 0x00000080
	WS_EX_LAYERED       = 0x00080000
	WS_EX_NOACTIVATE    = 0x08000000
	LWA_ALPHA           = 0x00000002
	WDA_EXCLUDECAPTURE  = 0x00000011
	BLACK_BRUSH         = 4
	HWND_BROADCAST      = 0xFFFF
	WM_SYSCOMMAND       = 0x0112
	SC_MONITORPOWER     = 0xF170
	ES_SYSTEM_REQUIRED  = 0x00000001
	ES_DISPLAY_REQUIRED = 0x00000002
	WM_CLOSE            = 0x0010
)

var (
	procSetLayeredAttr    = modUser32.NewProc("SetLayeredWindowAttributes")
	procSetDisplayAffin   = modUser32.NewProc("SetWindowDisplayAffinity")
	procPostMessageW      = modUser32.NewProc("PostMessageW")
	procSendNotifyMsgW    = modUser32.NewProc("SendNotifyMessageW")
	procLockWorkStation   = modUser32.NewProc("LockWorkStation")
	procGetStockObject    = modGdi32.NewProc("GetStockObject")
	procSetThreadExecSt   = modKernel32.NewProc("SetThreadExecutionState")
)

var (
	privacyMu   sync.Mutex
	privacyHwnd uintptr
	privacyReg  bool
)

// SetPrivacyScreen toggles a pure-black click-through overlay over all physical monitors
// using WDA_EXCLUDEFROMCAPTURE so people looking at the PC see black while remote capture sees the real desktop.
func SetPrivacyScreen(enable bool) {
	privacyMu.Lock()
	if !enable {
		hwnd := privacyHwnd
		privacyHwnd = 0
		privacyMu.Unlock()
		if hwnd != 0 {
			procPostMessageW.Call(hwnd, WM_CLOSE, 0, 0)
		}
		return
	}
	if privacyHwnd != 0 {
		privacyMu.Unlock()
		return
	}
	ready := make(chan struct{})
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()

		hInst, _, _ := procGetModuleHandleW.Call(0)
		clsName, _ := syscall.UTF16PtrFromString("SunLinkPrivacyOverlayClass")
		if !privacyReg {
			blackBrush, _, _ := procGetStockObject.Call(BLACK_BRUSH)
			wc := wndClassExW{
				cbSize:        uint32(unsafe.Sizeof(wndClassExW{})),
				lpfnWndProc:   syscall.NewCallback(privacyWndProc),
				hInstance:     hInst,
				hbrBackground: blackBrush,
				lpszClassName: clsName,
			}
			procRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))
			privacyReg = true
		}

		vx := getSystemMetric(SM_XVIRTUALSCREEN)
		vy := getSystemMetric(SM_YVIRTUALSCREEN)
		vw := getSystemMetric(SM_CXVIRTUALSCREEN)
		vh := getSystemMetric(SM_CYVIRTUALSCREEN)
		if vw <= 0 || vh <= 0 {
			vx, vy = 0, 0
			vw, vh = getSystemMetric(SM_CXSCREEN), getSystemMetric(SM_CYSCREEN)
		}

		title, _ := syscall.UTF16PtrFromString("SunLink Privacy")
		exStyle := uintptr(WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_TRANSPARENT | WS_EX_LAYERED | WS_EX_NOACTIVATE)
		style := uintptr(WS_POPUP | WS_VISIBLE)

		hwnd, _, _ := procCreateWindowExW.Call(
			exStyle,
			uintptr(unsafe.Pointer(clsName)),
			uintptr(unsafe.Pointer(title)),
			style,
			uintptr(int32(vx)),
			uintptr(int32(vy)),
			uintptr(int32(vw)),
			uintptr(int32(vh)),
			0, 0, hInst, 0,
		)
		if hwnd != 0 {
			procSetLayeredAttr.Call(hwnd, 0, 255, LWA_ALPHA)
			// Exclude this black overlay from screen capture (Windows 10 2004+ / Windows 11)
			procSetDisplayAffin.Call(hwnd, WDA_EXCLUDECAPTURE)
		}
		privacyHwnd = hwnd
		privacyMu.Unlock()
		close(ready)

		if hwnd == 0 {
			return
		}
		var m winMsg
		for {
			ret, _, _ := procGetMessageW.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0)
			if int32(ret) <= 0 {
				break
			}
			procTranslateMessage.Call(uintptr(unsafe.Pointer(&m)))
			procDispatchMessageW.Call(uintptr(unsafe.Pointer(&m)))
		}
		privacyMu.Lock()
		if privacyHwnd == hwnd {
			privacyHwnd = 0
		}
		privacyMu.Unlock()
	}()
	<-ready
}

func privacyWndProc(hwnd uintptr, msg uint32, wParam, lParam uintptr) uintptr {
	if msg == WM_DESTROY {
		procPostQuitMessage.Call(0)
		return 0
	}
	r, _, _ := procDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
	return r
}

// ExecutePowerAction handles lock / restart / shutdown / monitor_off / wake_display.
func ExecutePowerAction(action string) {
	switch action {
	case "lock":
		procLockWorkStation.Call()
	case "restart":
		cmd := exec.Command("shutdown", "/r", "/t", "3")
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		_ = cmd.Start()
	case "shutdown":
		cmd := exec.Command("shutdown", "/s", "/t", "3")
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		_ = cmd.Start()
	case "monitor_off":
		// Turn off display backlight without sleeping the OS
		procSendNotifyMsgW.Call(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, 2)
	case "wake_display":
		// Wake display backlight reliably via execution state + monitor power on + harmless Shift key-up + mouse nudge
		procSetThreadExecSt.Call(ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED)
		procSendNotifyMsgW.Call(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, ^uintptr(0)) // -1
		SendKey("shift", "up")
		MoveMouseRel(1, 0)
		MoveMouseRel(-1, 0)
	}
}
