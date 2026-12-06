package main

import (
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"syscall"
)

type RemoteTerminal struct {
	mu      sync.Mutex
	cmd     *exec.Cmd
	stdin   io.WriteCloser
	sendOut func(string)
	shell   string
	closed  bool
}

func NewRemoteTerminal(shell string, sendOut func(string)) *RemoteTerminal {
	if shell == "" {
		shell = "powershell"
	}
	return &RemoteTerminal{
		shell:   strings.ToLower(shell),
		sendOut: sendOut,
	}
}

func (t *RemoteTerminal) Start() error {
	t.mu.Lock()
	defer t.mu.Unlock()

	var cmd *exec.Cmd
	if t.shell == "cmd" {
		cmd = exec.Command("cmd.exe", "/K", "chcp 65001 >nul")
	} else {
		cmd = exec.Command(
			"powershell.exe",
			"-NoLogo", "-NoProfile", "-NoExit",
			"-Command",
			"[Console]::InputEncoding=[System.Text.Encoding]::UTF8; "+
				"[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; "+
				"$OutputEncoding=[System.Text.Encoding]::UTF8; "+
				"Write-Output 'WinRemote v2 PowerShell Ready.'",
		)
	}
	if home, err := os.UserHomeDir(); err == nil {
		cmd.Dir = home
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: 0x08000000, // CREATE_NO_WINDOW
	}

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return err
	}

	if err := cmd.Start(); err != nil {
		return err
	}
	t.cmd = cmd
	t.stdin = stdin
	t.closed = false

	go t.pump(stdout)
	go t.pump(stderr)
	return nil
}

func (t *RemoteTerminal) pump(r io.Reader) {
	buf := make([]byte, 4096)
	for {
		n, err := r.Read(buf)
		if n > 0 && t.sendOut != nil {
			t.sendOut(string(buf[:n]))
		}
		if err != nil {
			return
		}
	}
}

func (t *RemoteTerminal) WriteCommand(text string) error {
	t.mu.Lock()
	stdin := t.stdin
	t.mu.Unlock()
	if stdin == nil {
		if err := t.Start(); err != nil {
			return err
		}
		t.mu.Lock()
		stdin = t.stdin
		t.mu.Unlock()
	}
	if !strings.HasSuffix(text, "\n") {
		text += "\r\n"
	}
	_, err := stdin.Write([]byte(text))
	return err
}

func (t *RemoteTerminal) Restart(shell string) error {
	t.Close()
	if shell != "" {
		t.mu.Lock()
		t.shell = strings.ToLower(shell)
		t.mu.Unlock()
	}
	return t.Start()
}

func (t *RemoteTerminal) Close() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.closed = true
	if t.stdin != nil {
		_ = t.stdin.Close()
		t.stdin = nil
	}
	if t.cmd != nil && t.cmd.Process != nil {
		_ = t.cmd.Process.Kill()
		_, _ = t.cmd.Process.Wait()
		t.cmd = nil
	}
}
