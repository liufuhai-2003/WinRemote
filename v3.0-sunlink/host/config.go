package main

import (
	"encoding/json"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows/registry"
)

const (
	DefaultPort = 8765
	AppVersion  = "3.3.0"
	AutoRunKey  = `Software\Microsoft\Windows\CurrentVersion\Run`
	AutoRunName = "FullsunSunLinkHost"
)

type Settings struct {
	Port int    `json:"port"`
	Host string `json:"host"`
}

type TrustedDevice struct {
	DeviceID    string `json:"device_id"`
	DeviceName  string `json:"device_name"`
	DeviceToken string `json:"device_token"`
	LastIP      string `json:"last_ip"`
	TrustedAt   int64  `json:"trusted_at"`
	LastSeen    int64  `json:"last_seen"`
}

func getDataDir() string {
	exe, err := os.Executable()
	if err != nil {
		return "data"
	}
	dir := filepath.Join(filepath.Dir(exe), "data")
	_ = os.MkdirAll(dir, 0755)
	return dir
}

func loadSettings() Settings {
	s := Settings{Port: DefaultPort, Host: "0.0.0.0"}
	p := filepath.Join(getDataDir(), "settings.json")
	b, err := os.ReadFile(p)
	if err == nil {
		_ = json.Unmarshal(b, &s)
	}
	if s.Port <= 0 || s.Port > 65535 {
		s.Port = DefaultPort
	}
	if s.Host == "" {
		s.Host = "0.0.0.0"
	}
	return s
}

func loadTrustedDevices() map[string]*TrustedDevice {
	res := make(map[string]*TrustedDevice)
	p := filepath.Join(getDataDir(), "trusted_devices.json")
	b, err := os.ReadFile(p)
	if err == nil {
		_ = json.Unmarshal(b, &res)
	}
	return res
}

func saveTrustedDevices(devices map[string]*TrustedDevice) {
	p := filepath.Join(getDataDir(), "trusted_devices.json")
	tmp := p + ".tmp"
	b, err := json.MarshalIndent(devices, "", "  ")
	if err != nil {
		return
	}
	if err := os.WriteFile(tmp, b, 0600); err == nil {
		_ = os.Rename(tmp, p)
	}
}

func getLANIPs() []string {
	var ips []string
	seen := make(map[string]bool)

	// Primary outbound IP via UDP dial trick (no packets sent)
	if conn, err := net.Dial("udp", "8.8.8.8:80"); err == nil {
		if addr, ok := conn.LocalAddr().(*net.UDPAddr); ok {
			ip := addr.IP.String()
			if !strings.HasPrefix(ip, "127.") {
				ips = append(ips, ip)
				seen[ip] = true
			}
		}
		_ = conn.Close()
	}

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			low := strings.ToLower(iface.Name)
			if strings.Contains(low, "vmware") || strings.Contains(low, "virtualbox") || strings.Contains(low, "wsl") {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range addrs {
				ipNet, ok := a.(*net.IPNet)
				if !ok || ipNet.IP == nil {
					continue
				}
				v4 := ipNet.IP.To4()
				if v4 == nil || v4.IsLoopback() || strings.HasPrefix(v4.String(), "169.254.") {
					continue
				}
				s := v4.String()
				if !seen[s] {
					ips = append(ips, s)
					seen[s] = true
				}
			}
		}
	}

	if len(ips) == 0 {
		ips = append(ips, "127.0.0.1")
	}
	return ips
}

func isAutoStartEnabled() bool {
	k, err := registry.OpenKey(registry.CURRENT_USER, AutoRunKey, registry.QUERY_VALUE)
	if err != nil {
		return false
	}
	defer k.Close()
	val, _, err := k.GetStringValue(AutoRunName)
	return err == nil && val != ""
}

func setAutoStart(enable bool) error {
	k, _, err := registry.CreateKey(registry.CURRENT_USER, AutoRunKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if !enable {
		err = k.DeleteValue(AutoRunName)
		if err == registry.ErrNotExist {
			return nil
		}
		return err
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	return k.SetStringValue(AutoRunName, `"`+exe+`"`)
}

var (
	modShell32      = syscall.NewLazyDLL("shell32.dll")
	procIsUserAdmin = modShell32.NewProc("IsUserAnAdmin")
	procShellExecW  = modShell32.NewProc("ShellExecuteW")
)

func isRunningAsAdmin() bool {
	r, _, _ := procIsUserAdmin.Call()
	return r != 0
}

func ensureFirewallRule() {
	if !isRunningAsAdmin() {
		return
	}
	exe, err := os.Executable()
	if err != nil || exe == "" {
		return
	}
	// Idempotent: remove old rule if path changed, then allow inbound UDP/TCP for SunLink P2P across Public/Campus/Private profiles
	delCmd := exec.Command("netsh", "advfirewall", "firewall", "delete", "rule", "name=Fullsun SunLink P2P")
	delCmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = delCmd.Run()

	for _, proto := range []string{"UDP", "TCP"} {
		addCmd := exec.Command(
			"netsh", "advfirewall", "firewall", "add", "rule",
			"name=Fullsun SunLink P2P",
			"dir=in", "action=allow",
			"program="+exe,
			"protocol="+proto,
			"profile=any", "enable=yes",
		)
		addCmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		_ = addCmd.Run()
	}
}

func relaunchAsAdmin() bool {
	return relaunchAsAdminWithArgs("")
}

func relaunchAsAdminWithArgs(args string) bool {
	exe, err := os.Executable()
	if err != nil {
		return false
	}
	verb, _ := syscall.UTF16PtrFromString("runas")
	file, _ := syscall.UTF16PtrFromString(exe)
	dir, _ := syscall.UTF16PtrFromString(filepath.Dir(exe))
	var argPtr uintptr
	if args != "" {
		p, _ := syscall.UTF16PtrFromString(args)
		argPtr = uintptr(unsafe.Pointer(p))
	}
	r, _, _ := procShellExecW.Call(
		0,
		uintptr(unsafe.Pointer(verb)),
		uintptr(unsafe.Pointer(file)),
		argPtr,
		uintptr(unsafe.Pointer(dir)),
		1, // SW_SHOWNORMAL
	)
	return r > 32
}
