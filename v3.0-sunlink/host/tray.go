package main

import (
	_ "embed"
	"fmt"
	"runtime"
	"strings"
	"syscall"
	"unsafe"
)

//go:embed tray32.dib
var embeddedTrayDIB []byte

const (
	WM_DESTROY     = 0x0002
	WM_COMMAND     = 0x0111
	WM_USER        = 0x0400
	WM_TRAYICON    = WM_USER + 1
	WM_RBUTTONUP   = 0x0205
	WM_LBUTTONDBL  = 0x0203
	NIM_ADD        = 0x00000000
	NIM_DELETE     = 0x00000002
	NIF_MESSAGE    = 0x00000001
	NIF_ICON       = 0x00000002
	NIF_TIP        = 0x00000004
	IDI_APP        = 32512
	MF_STRING      = 0x00000000
	MF_SEPARATOR   = 0x00000800
	MF_CHECKED     = 0x00000008
	TPM_RIGHTALIGN = 0x0008
	TPM_BOTTOMALIGN = 0x0020

	IDM_INFO      = 1001
	IDM_AUTOSTART = 1002
	IDM_ADMIN     = 1003
	IDM_REVOKE    = 1004
	IDM_EXIT      = 1005
	IDM_REMOTE_PC = 1006
	IDM_SERVICE   = 1007
)

var (
	procRegisterClassExW = modUser32.NewProc("RegisterClassExW")
	procCreateWindowExW  = modUser32.NewProc("CreateWindowExW")
	procDefWindowProcW   = modUser32.NewProc("DefWindowProcW")
	procGetMessageW      = modUser32.NewProc("GetMessageW")
	procTranslateMessage = modUser32.NewProc("TranslateMessage")
	procDispatchMessageW = modUser32.NewProc("DispatchMessageW")
	procPostQuitMessage  = modUser32.NewProc("PostQuitMessage")
	procLoadIconW        = modUser32.NewProc("LoadIconW")
	procCreateIconResEx  = modUser32.NewProc("CreateIconFromResourceEx")
	procCreatePopupMenu  = modUser32.NewProc("CreatePopupMenu")
	procAppendMenuW      = modUser32.NewProc("AppendMenuW")
	procTrackPopupMenu   = modUser32.NewProc("TrackPopupMenu")
	procDestroyMenu      = modUser32.NewProc("DestroyMenu")
	procSetForegroundWin = modUser32.NewProc("SetForegroundWindow")
	procGetModuleHandleW = modKernel32.NewProc("GetModuleHandleW")
	procShellNotifyIconW = modShell32.NewProc("Shell_NotifyIconW")
)

type wndClassExW struct {
	cbSize        uint32
	style         uint32
	lpfnWndProc   uintptr
	cbClsExtra    int32
	cbWndExtra    int32
	hInstance     uintptr
	hIcon         uintptr
	hCursor       uintptr
	hbrBackground uintptr
	lpszMenuName  *uint16
	lpszClassName *uint16
	hIconSm       uintptr
}

type winMsg struct {
	hwnd    uintptr
	message uint32
	wParam  uintptr
	lParam  uintptr
	time    uint32
	pt      winPoint
}

type notifyIconDataW struct {
	cbSize           uint32
	hWnd             uintptr
	uID              uint32
	uFlags           uint32
	uCallbackMessage uint32
	hIcon            uintptr
	szTip            [128]uint16
}

type TrayApp struct {
	port    int
	auth    *AuthManager
	onExit  func()
	hwnd    uintptr
	nid     notifyIconDataW
}

func RunTray(port int, auth *AuthManager, onExit func()) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	t := &TrayApp{port: port, auth: auth, onExit: onExit}
	hInst, _, _ := procGetModuleHandleW.Call(0)
	clsName, _ := syscall.UTF16PtrFromString("FullsunSunLinkTrayClass")

	var icon uintptr
	if len(embeddedTrayDIB) > 0 {
		icon, _, _ = procCreateIconResEx.Call(
			uintptr(unsafe.Pointer(&embeddedTrayDIB[0])),
			uintptr(len(embeddedTrayDIB)),
			1,
			0x00030000,
			32,
			32,
			0,
		)
	}
	if icon == 0 {
		icon, _, _ = procLoadIconW.Call(hInst, 1)
	}
	if icon == 0 {
		icon, _, _ = procLoadIconW.Call(0, uintptr(IDI_APP))
	}

	wc := wndClassExW{
		cbSize:        uint32(unsafe.Sizeof(wndClassExW{})),
		lpfnWndProc:   syscall.NewCallback(t.wndProc),
		hInstance:     hInst,
		hIcon:         icon,
		lpszClassName: clsName,
	}
	procRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))

	winTitle, _ := syscall.UTF16PtrFromString("Fullsun SunLink Host")
	hwnd, _, _ := procCreateWindowExW.Call(
		0,
		uintptr(unsafe.Pointer(clsName)),
		uintptr(unsafe.Pointer(winTitle)),
		0, 0, 0, 0, 0, 0, 0, hInst, 0,
	)
	t.hwnd = hwnd

	t.nid = notifyIconDataW{
		cbSize:           uint32(unsafe.Sizeof(notifyIconDataW{})),
		hWnd:             hwnd,
		uID:              1,
		uFlags:           NIF_MESSAGE | NIF_ICON | NIF_TIP,
		uCallbackMessage: WM_TRAYICON,
		hIcon:            icon,
	}
	tip := fmt.Sprintf("SunLink v%s · Fullsun (端口 %d)", AppVersion, port)
	if isRunningAsAdmin() {
		tip += " [管理员]"
	}
	copy(t.nid.szTip[:], syscall.StringToUTF16(tip))
	procShellNotifyIconW.Call(NIM_ADD, uintptr(unsafe.Pointer(&t.nid)))
	defer procShellNotifyIconW.Call(NIM_DELETE, uintptr(unsafe.Pointer(&t.nid)))

	var m winMsg
	for {
		ret, _, _ := procGetMessageW.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0)
		if int32(ret) <= 0 {
			break
		}
		procTranslateMessage.Call(uintptr(unsafe.Pointer(&m)))
		procDispatchMessageW.Call(uintptr(unsafe.Pointer(&m)))
	}
}

func (t *TrayApp) wndProc(hwnd uintptr, msg uint32, wParam, lParam uintptr) uintptr {
	switch msg {
	case WM_TRAYICON:
		switch uint32(lParam) {
		case WM_RBUTTONUP:
			t.showMenu()
		case WM_LBUTTONDBL:
			go t.showStatusDialog()
		}
		return 0
	case WM_COMMAND:
		switch uint32(wParam & 0xFFFF) {
		case IDM_INFO:
			go t.showStatusDialog()
		case IDM_REMOTE_PC:
			go openURLInBrowser(fmt.Sprintf("http://127.0.0.1:%d/", t.port))
		case IDM_AUTOSTART:
			_ = setAutoStart(!isAutoStartEnabled())
		case IDM_ADMIN:
			if relaunchAsAdmin() {
				if t.onExit != nil {
					t.onExit()
				}
				procPostQuitMessage.Call(0)
			}
		case IDM_SERVICE:
			if isServiceInstalled() {
				if err := uninstallService(); err != nil {
					go showInfoBox("SunLink 系统服务", "卸载系统服务失败："+err.Error())
				} else {
					go showInfoBox("SunLink 系统服务", "已卸载系统服务，恢复为普通托盘模式。")
				}
			} else {
				if !isRunningAsAdmin() {
					go showInfoBox("SunLink 系统服务", "请先点击「以管理员身份重启」，再安装系统服务。")
					return 0
				}
				if t.onExit != nil {
					t.onExit()
				}
				if err := installAndStartService(); err != nil {
					showInfoBox("SunLink 系统服务", "安装系统服务失败："+err.Error())
				} else {
					showInfoBox("SunLink 系统服务", "系统服务已安装并启动！\n\n现在即使电脑锁屏（Win+L）或重启到登录界面，平板依然可以远程看到画面并通过指纹一键自动输密码解锁。")
				}
				procPostQuitMessage.Call(0)
			}
		case IDM_REVOKE:
			t.auth.RevokeAllTrusted()
			go showInfoBox("WinRemote", "已清除所有已信任设备并断开现有连接。")
		case IDM_EXIT:
			if t.onExit != nil {
				t.onExit()
			}
			procPostQuitMessage.Call(0)
		}
		return 0
	case WM_DESTROY:
		procPostQuitMessage.Call(0)
		return 0
	}
	r, _, _ := procDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
	return r
}

func (t *TrayApp) showMenu() {
	hMenu, _, _ := procCreatePopupMenu.Call()
	defer procDestroyMenu.Call(hMenu)

	appendMenuItem(hMenu, MF_STRING, IDM_REMOTE_PC, "🌐 远程控制其他电脑（浏览器控制台）")
	appendMenuItem(hMenu, MF_STRING, IDM_INFO, "查看连接地址与内存占用")
	autoFlags := uint32(MF_STRING)
	if isAutoStartEnabled() {
		autoFlags |= MF_CHECKED
	}
	appendMenuItem(hMenu, autoFlags, IDM_AUTOSTART, "开机自动启动")
	if !isRunningAsAdmin() {
		appendMenuItem(hMenu, MF_STRING, IDM_ADMIN, "以管理员身份重启（支持截图/系统窗口）")
	}
	if isServiceInstalled() {
		appendMenuItem(hMenu, MF_STRING|MF_CHECKED, IDM_SERVICE, "🛡️ 卸载系统服务（当前支持锁屏解锁）")
	} else {
		appendMenuItem(hMenu, MF_STRING, IDM_SERVICE, "🛡️ 安装为系统服务（支持锁屏远程输密码）")
	}
	appendMenuItem(hMenu, MF_SEPARATOR, 0, "")
	appendMenuItem(hMenu, MF_STRING, IDM_REVOKE, "清除所有已信任设备")
	appendMenuItem(hMenu, MF_SEPARATOR, 0, "")
	appendMenuItem(hMenu, MF_STRING, IDM_EXIT, "退出 SunLink")

	var pt winPoint
	procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	procSetForegroundWin.Call(t.hwnd)
	procTrackPopupMenu.Call(hMenu, TPM_RIGHTALIGN|TPM_BOTTOMALIGN, uintptr(pt.X), uintptr(pt.Y), 0, t.hwnd, 0)
}

func openURLInBrowser(u string) {
	verb, _ := syscall.UTF16PtrFromString("open")
	urlPtr, _ := syscall.UTF16PtrFromString(u)
	procShellExecW.Call(0, uintptr(unsafe.Pointer(verb)), uintptr(unsafe.Pointer(urlPtr)), 0, 0, 1)
}

func appendMenuItem(hMenu uintptr, flags, id uint32, label string) {
	p, _ := syscall.UTF16PtrFromString(label)
	procAppendMenuW.Call(hMenu, uintptr(flags), uintptr(id), uintptr(unsafe.Pointer(p)))
}

func (t *TrayApp) showStatusDialog() {
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	memMB := float64(ms.Sys) / (1024 * 1024)

	ips := getLANIPs()
	var lines []string
	for _, ip := range ips {
		lines = append(lines, fmt.Sprintf("  http://%s:%d", ip, t.port))
	}
	mode := "普通模式（建议右键托盘选择以管理员重启）"
	if isRunningAsAdmin() {
		mode = "管理员模式（支持截图与系统窗口）"
	}
	trustedCount := len(t.auth.ListTrusted())

	msg := fmt.Sprintf(
		"Fullsun SunLink v%s 正在后台运行\n\n运行模式：%s\n当前内存占用：约 %.1f MB\n已信任设备：%d 台\n\n局域网访问地址：\n%s\n\n配合 SakuraFrp 时，在隧道中映射本地 127.0.0.1:%d 即可。",
		AppVersion, mode, memMB, trustedCount, strings.Join(lines, "\n"), t.port,
	)
	showInfoBox("SunLink · Fullsun 状态信息", msg)
}
