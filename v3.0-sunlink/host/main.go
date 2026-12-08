package main

import (
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"syscall"
)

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
	noElevate := flag.Bool("no-elevate", false, "Do not auto-prompt for Administrator privileges")
	elevatedTry := flag.Bool("elevated-try", false, "Internal elevation guard")
	flag.Parse()

	if !*headless && !*noElevate && !*elevatedTry && !isRunningAsAdmin() {
		if relaunchAsAdminWithArgs("-elevated-try") {
			os.Exit(0)
		}
	}
	go ensureFirewallRule()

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
