package main

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"fmt"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/gorilla/websocket"
)

const (
	MB_YESNOCANCEL = 0x00000003
	MB_ICONQUEST   = 0x00000020
	MB_SYSTEMMODAL = 0x00001000
	MB_TOPMOST     = 0x00040000
	IDYES          = 6
	IDNO           = 7
	IDCANCEL       = 2
)

var (
	modUser32       = syscall.NewLazyDLL("user32.dll")
	procMessageBoxW = modUser32.NewProc("MessageBoxW")
)

type PendingRequest struct {
	RequestID    string
	DeviceID     string
	DeviceName   string
	IP           string
	UserAgent    string
	CreatedAt    time.Time
	Status       string // pending | approved | denied | expired
	Trusted      bool
	SessionToken string
	DeviceToken  string
	Done         chan struct{}
}

type ActiveSession struct {
	SessionToken string
	DeviceID     string
	DeviceName   string
	IP           string
	Trusted      bool
	ConnectedAt  int64
	LastSeen     int64
	Conns        map[*websocket.Conn]struct{}
}

type AuthManager struct {
	mu       sync.RWMutex
	trusted  map[string]*TrustedDevice
	pending  map[string]*PendingRequest
	sessions map[string]*ActiveSession
}

func NewAuthManager() *AuthManager {
	return &AuthManager{
		trusted:  loadTrustedDevices(),
		pending:  make(map[string]*PendingRequest),
		sessions: make(map[string]*ActiveSession),
	}
}

func randomToken(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func (a *AuthManager) pruneStaleLocked() {
	now := time.Now()
	for id, req := range a.pending {
		if (req.Status != "pending" && now.Sub(req.CreatedAt) > 3*time.Minute) ||
			(req.Status == "pending" && now.Sub(req.CreatedAt) > 5*time.Minute) {
			delete(a.pending, id)
		}
	}
	nowSec := now.Unix()
	for tok, sess := range a.sessions {
		if len(sess.Conns) == 0 && nowSec-sess.LastSeen > 86400 {
			delete(a.sessions, tok)
		}
	}
}

func (a *AuthManager) isTrustedLocked(deviceID, deviceToken string) bool {
	if deviceID == "" || deviceToken == "" {
		return false
	}
	rec, ok := a.trusted[deviceID]
	if !ok || rec.DeviceToken == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(rec.DeviceToken), []byte(deviceToken)) == 1
}

func (a *AuthManager) createSessionLocked(deviceID, deviceName, ip string, trusted bool) *ActiveSession {
	tok := randomToken(32)
	now := time.Now().Unix()
	s := &ActiveSession{
		SessionToken: tok,
		DeviceID:     deviceID,
		DeviceName:   deviceName,
		IP:           ip,
		Trusted:      trusted,
		ConnectedAt:  now,
		LastSeen:     now,
		Conns:        make(map[*websocket.Conn]struct{}),
	}
	a.sessions[tok] = s
	return s
}

func (a *AuthManager) RequestConnect(deviceID, deviceName, ip, userAgent, deviceToken string) map[string]any {
	a.mu.Lock()
	a.pruneStaleLocked()

	if deviceName == "" {
		deviceName = "移动设备"
	}

	// 1. Instant approval for trusted device
	if a.isTrustedLocked(deviceID, deviceToken) {
		rec := a.trusted[deviceID]
		rec.LastSeen = time.Now().Unix()
		rec.LastIP = ip
		rec.DeviceName = deviceName
		saveTrustedDevices(a.trusted)

		sess := a.createSessionLocked(deviceID, deviceName, ip, true)
		a.mu.Unlock()
		return map[string]any{
			"status":        "approved",
			"trusted":       true,
			"session_token": sess.SessionToken,
			"device_token":  rec.DeviceToken,
		}
	}

	// 2. Reuse active pending request for same device
	for _, req := range a.pending {
		if req.DeviceID == deviceID && req.Status == "pending" && time.Since(req.CreatedAt) < 2*time.Minute {
			rid := req.RequestID
			a.mu.Unlock()
			return map[string]any{"status": "pending", "request_id": rid}
		}
	}

	// 3. Create new pending request and show native Windows topmost approval dialog
	req := &PendingRequest{
		RequestID:  randomToken(16),
		DeviceID:   deviceID,
		DeviceName: deviceName,
		IP:         ip,
		UserAgent:  userAgent,
		CreatedAt:  time.Now(),
		Status:     "pending",
		Done:       make(chan struct{}),
	}
	a.pending[req.RequestID] = req
	a.mu.Unlock()

	go a.promptHostApproval(req)

	return map[string]any{
		"status":     "pending",
		"request_id": req.RequestID,
	}
}

func (a *AuthManager) promptHostApproval(req *PendingRequest) {
	msg := fmt.Sprintf(
		"有设备请求远程控制这台电脑：\n\n设备名称：%s\n来源地址：%s\n\n• 点击 [是(Y)]：允许并永久信任此设备（以后免确认直连）\n• 点击 [否(N)]：仅本次允许连接\n• 点击 [取消]：拒绝连接",
		req.DeviceName, req.IP,
	)
	title := "SunLink · Fullsun 远程连接授权"
	msgPtr, _ := syscall.UTF16PtrFromString(msg)
	titlePtr, _ := syscall.UTF16PtrFromString(title)

	r, _, _ := procMessageBoxW.Call(
		0,
		uintptr(unsafe.Pointer(msgPtr)),
		uintptr(unsafe.Pointer(titlePtr)),
		uintptr(MB_YESNOCANCEL|MB_ICONQUEST|MB_SYSTEMMODAL|MB_TOPMOST),
	)

	allow := r == IDYES || r == IDNO
	trust := r == IDYES
	a.resolveRequest(req.RequestID, allow, trust)
}

func (a *AuthManager) resolveRequest(requestID string, allow, trust bool) {
	a.mu.Lock()
	defer a.mu.Unlock()

	req, ok := a.pending[requestID]
	if !ok || req.Status != "pending" {
		return
	}
	if !allow {
		req.Status = "denied"
		close(req.Done)
		return
	}

	var devTok string
	if trust {
		devTok = randomToken(32)
		now := time.Now().Unix()
		a.trusted[req.DeviceID] = &TrustedDevice{
			DeviceID:    req.DeviceID,
			DeviceName:  req.DeviceName,
			DeviceToken: devTok,
			LastIP:      req.IP,
			TrustedAt:   now,
			LastSeen:    now,
		}
		saveTrustedDevices(a.trusted)
	}

	sess := a.createSessionLocked(req.DeviceID, req.DeviceName, req.IP, trust)
	req.Status = "approved"
	req.Trusted = trust
	req.SessionToken = sess.SessionToken
	req.DeviceToken = devTok
	close(req.Done)
}

func (a *AuthManager) WaitForRequest(requestID string, timeout time.Duration) map[string]any {
	a.mu.RLock()
	req, ok := a.pending[requestID]
	a.mu.RUnlock()
	if !ok {
		return map[string]any{"status": "not_found"}
	}

	select {
	case <-req.Done:
	case <-time.After(timeout):
		return map[string]any{"status": "pending", "request_id": requestID}
	}

	a.mu.RLock()
	defer a.mu.RUnlock()
	res := map[string]any{
		"status":  req.Status,
		"trusted": req.Trusted,
	}
	if req.Status == "approved" {
		res["session_token"] = req.SessionToken
		if req.DeviceToken != "" {
			res["device_token"] = req.DeviceToken
		}
	}
	return res
}

func (a *AuthManager) ValidateSession(token string) *ActiveSession {
	if token == "" {
		return nil
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	s, ok := a.sessions[token]
	if ok {
		s.LastSeen = time.Now().Unix()
	}
	return s
}

func (a *AuthManager) RegisterConn(token string, c *websocket.Conn) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if s, ok := a.sessions[token]; ok {
		s.Conns[c] = struct{}{}
	}
}

func (a *AuthManager) UnregisterConn(token string, c *websocket.Conn) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if s, ok := a.sessions[token]; ok {
		delete(s.Conns, c)
	}
}

func (a *AuthManager) ListTrusted() []*TrustedDevice {
	a.mu.RLock()
	defer a.mu.RUnlock()
	out := make([]*TrustedDevice, 0, len(a.trusted))
	for _, d := range a.trusted {
		cp := *d
		out = append(out, &cp)
	}
	return out
}

func (a *AuthManager) RevokeAllTrusted() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.trusted = make(map[string]*TrustedDevice)
	saveTrustedDevices(a.trusted)
	for tok, s := range a.sessions {
		for c := range s.Conns {
			_ = c.WriteControl(
				websocket.CloseMessage,
				websocket.FormatCloseMessage(4001, "Revoked by host"),
				time.Now().Add(time.Second),
			)
			_ = c.Close()
		}
		delete(a.sessions, tok)
	}
}

func (a *AuthManager) CloseAll() {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, s := range a.sessions {
		for c := range s.Conns {
			_ = c.Close()
		}
	}
	a.sessions = make(map[string]*ActiveSession)
}
