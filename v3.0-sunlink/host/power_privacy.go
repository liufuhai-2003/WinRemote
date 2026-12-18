package main

import (
	"os/exec"
	"runtime"
	"sync"
	"syscall"
	"time"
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
	ES_SYSTEM_REQUIRED   = 0x00000001
	ES_DISPLAY_REQUIRED  = 0x00000002
	ES_AWAYMODE_REQUIRED = 0x00000040
	ES_CONTINUOUS        = 0x80000000
	WM_CLOSE             = 0x0010
)

var (
	procSetLayeredAttr  = modUser32.NewProc("SetLayeredWindowAttributes")
	procSetDisplayAffin = modUser32.NewProc("SetWindowDisplayAffinity")
	procPostMessageW    = modUser32.NewProc("PostMessageW")
	procSendNotifyMsgW  = modUser32.NewProc("SendNotifyMessageW")
	procLockWorkStation = modUser32.NewProc("LockWorkStation")
	procGetLastInput    = modUser32.NewProc("GetLastInputInfo")
	procGetStockObject  = modGdi32.NewProc("GetStockObject")
	procSetThreadExecSt = modKernel32.NewProc("SetThreadExecutionState")
)

type lastInputInfo struct {
	cbSize uint32
	dwTime uint32
}

func getLastInputTick() uint32 {
	var lii lastInputInfo
	lii.cbSize = uint32(unsafe.Sizeof(lii))
	r, _, _ := procGetLastInput.Call(uintptr(unsafe.Pointer(&lii)))
	if r == 0 {
		return 0
	}
	return lii.dwTime
}

var (
	guardMu           sync.Mutex
	syncGuardActive   bool
	userPrivacyActive bool
	lastRemoteInputAt time.Time

	powerKeeperOnce sync.Once
	powerStateCh    = make(chan uintptr, 4)
)

// startPowerKeeper pins a single OS thread so SetThreadExecutionState(ES_CONTINUOUS | ...)
// NEVER gets lost across Go goroutine thread migrations (prevents Modern Standby Wi-Fi drops!).
func setPersistentPowerState(flags uintptr) {
	powerKeeperOnce.Do(func() {
		go func() {
			runtime.LockOSThread()
			defer runtime.UnlockOSThread()
			var curFlags uintptr = ES_CONTINUOUS
			ticker := time.NewTicker(25 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case f := <-powerStateCh:
					curFlags = f
					procSetThreadExecSt.Call(curFlags)
				case <-ticker.C:
					if curFlags != ES_CONTINUOUS {
						procSetThreadExecSt.Call(curFlags)
					}
				}
			}
		}()
	})
	select {
	case powerStateCh <- flags:
	default:
		select {
		case <-powerStateCh:
		default:
		}
		powerStateCh <- flags
	}
}

func NotifyRemoteInput() {
	guardMu.Lock()
	lastRemoteInputAt = time.Now()
	guardMu.Unlock()
}

func SetUserPrivacyScreen(enable bool) {
	guardMu.Lock()
	userPrivacyActive = enable
	keepOverlay := enable || syncGuardActive
	guardMu.Unlock()
	SetPrivacyScreen(keepOverlay)
}

func ClearSessionPowerState() {
	guardMu.Lock()
	syncGuardActive = false
	userPrivacyActive = false
	guardMu.Unlock()
	SetPrivacyScreen(false)
	// Keep ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED (WITHOUT ES_DISPLAY_REQUIRED) even when 0 clients are connected:
	// the monitor still turns off cleanly, while Windows 11 Modern Standby NEVER kills Wi-Fi / SakuraFrp!
	setPersistentPowerState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED)
}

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

// ExecutePowerAction handles lock / restart / shutdown / monitor_off / sync_off / wake_display.
func ExecutePowerAction(action string) {
	switch action {
	case "lock":
		setPersistentPowerState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED)
		guardMu.Lock()
		syncGuardActive = false
		guardMu.Unlock()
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
		setPersistentPowerState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED)
		SetPrivacyScreen(true)
		procSendNotifyMsgW.Call(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, 2)
		startPhysicalTamperGuard()
	case "sync_off":
		// Keep CPU + Wi-Fi 100% alive on a pinned OS thread, lock Windows immediately (true Win+L security!),
		// and turn off display backlight!
		setPersistentPowerState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED)
		guardMu.Lock()
		syncGuardActive = false
		guardMu.Unlock()
		procLockWorkStation.Call()
		go func() {
			time.Sleep(350 * time.Millisecond)
			procSendNotifyMsgW.Call(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, 2)
		}()
	case "wake_display":
		guardMu.Lock()
		syncGuardActive = false
		keepPriv := userPrivacyActive
		lastRemoteInputAt = time.Now()
		guardMu.Unlock()

		SetPrivacyScreen(keepPriv)
		setPersistentPowerState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED)
		procSendNotifyMsgW.Call(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, ^uintptr(0)) // -1
		NotifyRemoteInput()
		SendKey("shift", "up")
		MoveMouseRel(2, 0)
		MoveMouseRel(-2, 0)
	}
}

// UnlockWithPassword wakes the display, dismisses the Windows Lock Screen curtain, and types the PIN/password.
func UnlockWithPassword(password string) {
	if password == "" {
		return
	}
	go func() {
		ExecutePowerAction("wake_display")
		time.Sleep(380 * time.Millisecond)
		SendKey("space", "press")
		time.Sleep(600 * time.Millisecond)
		SendUnicodeText(password)
		time.Sleep(180 * time.Millisecond)
		SendKey("enter", "press")
	}()
}

func startPhysicalTamperGuard() {
	guardMu.Lock()
	if syncGuardActive {
		guardMu.Unlock()
		return
	}
	syncGuardActive = true
	lastRemoteInputAt = time.Now()
	guardMu.Unlock()

	go func() {
		// Allow 1.1s for monitor_off broadcast & trailing remote packets to settle
		time.Sleep(1100 * time.Millisecond)
		baseline := getLastInputTick()

		ticker := time.NewTicker(150 * time.Millisecond)
		defer ticker.Stop()
		for range ticker.C {
			guardMu.Lock()
			active := syncGuardActive
			remAt := lastRemoteInputAt
			guardMu.Unlock()
			if !active {
				return
			}
			cur := getLastInputTick()
			if cur != 0 && cur != baseline {
				if time.Since(remAt) < 900*time.Millisecond {
					// Input came from the trusted remote device — update baseline
					baseline = cur
					continue
				}
				// Physical keyboard/mouse touched at the PC while tablet is off -> instant Windows Password Lock!
				guardMu.Lock()
				syncGuardActive = false
				keepPriv := userPrivacyActive
				guardMu.Unlock()
				SetPrivacyScreen(keepPriv)
				procLockWorkStation.Call()
				return
			}
		}
	}()
}

func nowMicros() int64 {
	return time.Now().UnixMicro()
}

func clampTenthsMs(deltaMicros int64) uint16 {
	if deltaMicros <= 0 {
		return 0
	}
	t := (deltaMicros + 50) / 100
	if t > 65535 {
		return 65535
	}
	return uint16(t)
}
