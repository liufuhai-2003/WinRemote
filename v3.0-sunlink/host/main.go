package main

import (
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows/svc"
)

var isServiceAgent bool

var (
	procSetProcessDpiCtx = modUser32.NewProc("SetProcessDpiAwarenessContext")
	procSetProcessDpi    = modUser32.NewProc("SetProcessDPIAware")
)

func enableDPIAwareness() {
	// DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
	r, _, _ := procSetProcessDpiCtx.Call(^uintptr(3))
	if r == 0 {
		procSetProcessDpi.Call()
	}
}

func main() {
	enableDPIAwareness()

	portFlag := flag.Int("port", 0, "HTTP listen port (default 8765)")
	headless := flag.Bool("headless", false, "Run without system tray icon")
	asService := flag.Bool("service", false, "Run as Windows System Service")
	serviceAgent := flag.Bool("service-agent", false, "Run as active-session agent spawned by service")
	noElevate := flag.Bool("no-elevate", false, "Do not auto-prompt for Administrator privileges")
	elevatedTry := flag.Bool("elevated-try", false, "Internal elevation guard")
	flag.Parse()

	if *asService {
		runWindowsService()
		return
	}
	if isSvc, err := svc.IsWindowsService(); err == nil && isSvc {
		runWindowsService()
		return
	}
	isServiceAgent = *serviceAgent

	if !*headless && !*serviceAgent && !*noElevate && !*elevatedTry && !isRunningAsAdmin() {
		if relaunchAsAdminWithArgs("-elevated-try") {
			os.Exit(0)
		}
	}
	go ensureFirewallRule()
	// Hold system+network awake (display still allowed to sleep!) from startup so PC stays 100% connectable after screen-off
	setPersistentPowerState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_AWAYMODE_REQUIRED)

	if !*headless && !*serviceAgent && isServiceInstalled() {
		msgPtr, _ := syscall.UTF16PtrFromString("SunLink 系统服务当前正在后台运行（支持锁屏远程输密码与开机自启）。\n\n• 点击 [是(Y)]：卸载系统服务并切回右下角托盘模式\n• 点击 [否(N)]：保持系统服务后台运行并关闭此窗口")
		titlePtr, _ := syscall.UTF16PtrFromString("Fullsun SunLink 系统服务")
		r, _, _ := procMessageBoxW.Call(0, uintptr(unsafe.Pointer(msgPtr)), uintptr(unsafe.Pointer(titlePtr)), uintptr(0x00000004|0x00000020|0x00040000))
		if r != IDYES {
			return
		}
		_ = uninstallService()
	}

	settings := loadSettings()
	port := settings.Port
	if *portFlag > 0 {
		port = *portFlag
	}

	auth := NewAuthManager()
	addr := fmt.Sprintf("%s:%d", settings.Host, port)
	srv := NewServer(auth, addr)

	go func() {
		if err := srv.Start(); err != nil && err != http.ErrServerClosed {
			showInfoBox("WinRemote 启动失败", fmt.Sprintf("端口 %d 启动失败：%v", port, err))
			os.Exit(1)
		}
	}()

	if *headless {
		sigCh := make(chan os.Signal, 1)
		signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
		<-sigCh
		srv.Shutdown()
		return
	}

	RunTray(port, auth, func() {
		srv.Shutdown()
	})
}
