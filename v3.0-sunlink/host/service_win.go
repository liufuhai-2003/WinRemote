package main

import (
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/svc"
)

const (
	SunLinkServiceName = "FullsunSunLinkService"
	DESKTOP_ALL_ACCESS = 0x000F01FF
)

var (
	modAdvapi32           = syscall.NewLazyDLL("advapi32.dll")
	procOpenInputDesktop  = modUser32.NewProc("OpenInputDesktop")
	procSetThreadDesktop  = modUser32.NewProc("SetThreadDesktop")
	procCloseDesktop      = modUser32.NewProc("CloseDesktop")
	procGetUserObjInfoW   = modUser32.NewProc("GetUserObjectInformationW")
	procWTSGetActiveSess  = modKernel32.NewProc("WTSGetActiveConsoleSessionId")
	procCreateProcAsUserW = modAdvapi32.NewProc("CreateProcessAsUserW")
)

const UOI_NAME = 2

func getDesktopName(hDesk uintptr) string {
	var buf [128]uint16
	var needed uint32
	r, _, _ := procGetUserObjInfoW.Call(hDesk, UOI_NAME, uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)*2), uintptr(unsafe.Pointer(&needed)))
	if r == 0 {
		return ""
	}
	return syscall.UTF16ToString(buf[:])
}

// getActiveInputDesktopName queries the currently active Windows input desktop name
// ("Default", "Winlogon", etc.) WITHOUT calling SetThreadDesktop.
func getActiveInputDesktopName() string {
	hDesk, _, _ := procOpenInputDesktop.Call(0, 0, DESKTOP_ALL_ACCESS)
	if hDesk == 0 {
		return ""
	}
	name := getDesktopName(hDesk)
	procCloseDesktop.Call(hDesk)
	return name
}

// syncThreadToInputDesktop attaches a fresh OS-locked thread to the currently active
// Windows desktop (WinSta0\Default or WinSta0\Winlogon when running under LocalSystem Service).
func syncThreadToInputDesktop() (string, bool) {
	hDesk, _, _ := procOpenInputDesktop.Call(0, 0, DESKTOP_ALL_ACCESS)
	if hDesk == 0 {
		return "", false
	}
	name := getDesktopName(hDesk)
	r, _, _ := procSetThreadDesktop.Call(hDesk)
	procCloseDesktop.Call(hDesk)
	return name, r != 0
}

type inputDesktopJob struct {
	fn   func()
	done chan struct{}
}

var (
	inputDeskOnce sync.Once
	inputDeskCh   chan inputDesktopJob
)

// runOnInputDesktop executes fn on a dedicated OS thread attached to the currently active
// Windows desktop (Default or Winlogon). Whenever the active desktop changes, the previous
// OS thread terminates cleanly (without UnlockOSThread) and a brand-new OS thread attaches
// to the new desktop, guaranteeing SetThreadDesktop NEVER fails with ERROR_BUSY.
func runOnInputDesktop(fn func()) {
	if !isServiceAgent {
		fn()
		return
	}
	inputDeskOnce.Do(func() {
		inputDeskCh = make(chan inputDesktopJob, 64)
		go func() {
			for {
				firstJob, ok := <-inputDeskCh
				if !ok {
					return
				}
				// Spawn a fresh OS thread for the current desktop; when the desktop switches,
				// it exits WITHOUT calling UnlockOSThread so Go destroys the tainted OS thread.
				workerDone := make(chan struct{})
				go func(initial inputDesktopJob) {
					defer close(workerDone)
					runtime.LockOSThread()
					curDesk, _ := syncThreadToInputDesktop()
					initial.fn()
					close(initial.done)

					for {
						job, ok := <-inputDeskCh
						if !ok {
							return
						}
						activeDesk := getActiveInputDesktopName()
						if activeDesk != "" && activeDesk != curDesk {
							// Desktop switched (e.g. Default <-> Winlogon): re-queue job to a brand-new OS thread!
							go func(j inputDesktopJob) {
								runOnInputDesktop(j.fn)
								close(j.done)
							}(job)
							return
						}
						job.fn()
						close(job.done)
					}
				}(firstJob)
				<-workerDone
			}
		}()
	})

	done := make(chan struct{})
	inputDeskCh <- inputDesktopJob{fn: fn, done: done}
	<-done
}

func isServiceInstalled() bool {
	cmd := exec.Command("sc", "query", SunLinkServiceName)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	return cmd.Run() == nil
}

func installAndStartService() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	binPath := fmt.Sprintf(`"%s" -service`, exe)
	// Remove any stale definition first
	rm := exec.Command("sc", "delete", SunLinkServiceName)
	rm.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = rm.Run()
	time.Sleep(300 * time.Millisecond)

	create := exec.Command("sc", "create", SunLinkServiceName, "binPath=", binPath, "start=", "auto", "DisplayName=", "Fullsun SunLink Remote Host")
	create.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if out, err := create.CombinedOutput(); err != nil {
		return fmt.Errorf("create service failed: %s (%v)", strings.TrimSpace(string(out)), err)
	}

	start := exec.Command("sc", "start", SunLinkServiceName)
	start.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if out, err := start.CombinedOutput(); err != nil {
		return fmt.Errorf("start service failed: %s (%v)", strings.TrimSpace(string(out)), err)
	}
	return nil
}

func uninstallService() error {
	stop := exec.Command("sc", "stop", SunLinkServiceName)
	stop.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = stop.Run()
	time.Sleep(400 * time.Millisecond)

	del := exec.Command("sc", "delete", SunLinkServiceName)
	del.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if out, err := del.CombinedOutput(); err != nil {
		return fmt.Errorf("delete service failed: %s (%v)", strings.TrimSpace(string(out)), err)
	}
	return nil
}

// sunlinkService supervises a single active-console session agent process running under
// the service's own LocalSystem token so Lock Screen (Win+L) & UAC remain 100% controllable.
type sunlinkService struct{}

func (m *sunlinkService) Execute(args []string, r <-chan svc.ChangeRequest, s chan<- svc.Status) (bool, uint32) {
	const accepts = svc.AcceptStop | svc.AcceptShutdown
	s <- svc.Status{State: svc.StartPending}
	s <- svc.Status{State: svc.Running, Accepts: accepts}

	stopCh := make(chan struct{})
	go runSessionSupervisor(stopCh)

loop:
	for c := range r {
		switch c.Cmd {
		case svc.Interrogate:
			s <- c.CurrentStatus
		case svc.Stop, svc.Shutdown:
			close(stopCh)
			break loop
		}
	}
	s <- svc.Status{State: svc.StopPending}
	return false, 0
}

func runWindowsService() {
	_ = svc.Run(SunLinkServiceName, &sunlinkService{})
}

func runSessionSupervisor(stopCh <-chan struct{}) {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	var childProc windows.Handle
	var childSess uint32 = 0xFFFFFFFF

	killChild := func() {
		if childProc != 0 {
			_ = windows.TerminateProcess(childProc, 0)
			_ = windows.CloseHandle(childProc)
			childProc = 0
		}
	}
	defer killChild()

	ticker := time.NewTicker(1500 * time.Millisecond)
	defer ticker.Stop()

	for {
		select {
		case <-stopCh:
			return
		case <-ticker.C:
			r, _, _ := procWTSGetActiveSess.Call()
			sessID := uint32(r)
			if sessID == 0xFFFFFFFF {
				continue
			}

			alive := false
			if childProc != 0 {
				var code uint32
				if err := windows.GetExitCodeProcess(childProc, &code); err == nil && code == 259 { // STILL_ACTIVE
					alive = true
				} else {
					_ = windows.CloseHandle(childProc)
					childProc = 0
				}
			}
			if alive && childSess == sessID {
				continue
			}
			killChild()

			hProc, err := spawnSessionAgent(exe, sessID)
			if err == nil {
				childProc = hProc
				childSess = sessID
			}
		}
	}
}

func spawnSessionAgent(exe string, sessionID uint32) (windows.Handle, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	var selfTok windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_DUPLICATE|windows.TOKEN_QUERY|windows.TOKEN_ASSIGN_PRIMARY|windows.TOKEN_ADJUST_SESSIONID, &selfTok); err != nil {
		return 0, err
	}
	defer selfTok.Close()

	var dupTok windows.Token
	if err := windows.DuplicateTokenEx(selfTok, windows.MAXIMUM_ALLOWED, nil, windows.SecurityIdentification, windows.TokenPrimary, &dupTok); err != nil {
		return 0, err
	}
	defer dupTok.Close()

	sid := sessionID
	if err := windows.SetTokenInformation(dupTok, windows.TokenSessionId, (*byte)(unsafe.Pointer(&sid)), uint32(unsafe.Sizeof(sid))); err != nil {
		return 0, err
	}

	cmdLine, _ := syscall.UTF16PtrFromString(fmt.Sprintf(`"%s" -headless -service-agent`, exe))
	deskName, _ := syscall.UTF16PtrFromString(`winsta0\default`)

	var si windows.StartupInfo
	si.Cb = uint32(unsafe.Sizeof(si))
	si.Desktop = deskName
	var pi windows.ProcessInformation

	r, _, err := procCreateProcAsUserW.Call(
		uintptr(dupTok),
		0,
		uintptr(unsafe.Pointer(cmdLine)),
		0, 0, 0,
		windows.CREATE_NO_WINDOW|windows.NORMAL_PRIORITY_CLASS,
		0, 0,
		uintptr(unsafe.Pointer(&si)),
		uintptr(unsafe.Pointer(&pi)),
	)
	if r == 0 {
		return 0, err
	}
	_ = windows.CloseHandle(pi.Thread)
	return pi.Process, nil
}
